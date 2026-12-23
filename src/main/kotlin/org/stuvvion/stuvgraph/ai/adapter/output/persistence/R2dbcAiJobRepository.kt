package org.stuvvion.stuvgraph.ai.adapter.output.persistence

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Row
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.stuvvion.stuvgraph.ai.application.port.AiJobRepository
import org.stuvvion.stuvgraph.ai.domain.AiJob
import org.stuvvion.stuvgraph.ai.domain.AiJobItem
import org.stuvvion.stuvgraph.ai.domain.ItemStatus
import org.stuvvion.stuvgraph.ai.domain.JobKind
import org.stuvvion.stuvgraph.ai.domain.Proposal
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import tools.jackson.core.type.TypeReference

private val PROPOSAL = object : TypeReference<Proposal>() {}

class R2dbcAiJobRepository(private val db: DatabaseClient) : AiJobRepository {
    private val counts = ItemStatus.entries.joinToString(", ") { "(SELECT count(*) FROM ai_job_items i WHERE i.job_id = j.id AND i.status = '$it') AS c_${it.name.lowercase()}" }

    private fun job(r: Row) = AiJob(
        r.get("id", UUID::class.java)!!, r.get("project_id", UUID::class.java)!!, JobKind.valueOf(r.get("kind", String::class.java)!!), r.get("content_type", String::class.java)!!,
        r.get("locale", String::class.java)!!, r.get("paused", String::class.java), r.get("created_by", String::class.java)!!, r.get("created_at", OffsetDateTime::class.java)!!.toInstant(),
        ItemStatus.entries.associateWith { r.get("c_${it.name.lowercase()}", Number::class.java)!!.toInt() },
    )

    private fun item(r: Row) = AiJobItem(
        r.get("job_id", UUID::class.java)!!, r.get("entry_id", UUID::class.java)!!, ItemStatus.valueOf(r.get("status", String::class.java)!!),
        r.get("version", Integer::class.java)?.toInt(), JsonCodec.read(r.get("proposal", Json::class.java), PROPOSAL), r.get("error", String::class.java), r.get("attempts", Integer::class.java)!!.toInt(),
    )

    /** En una sola sentencia: el planificador nunca ve un trabajo a medio crear. */
    override suspend fun create(projectId: UUID, kind: JobKind, contentType: String, locale: String, actor: String, entryIds: List<UUID>): UUID =
        db.sql(
            """WITH j AS (INSERT INTO ai_jobs (project_id, kind, content_type, locale, created_by) VALUES (:p, :k, :t, :l, :a) RETURNING id),
                    i AS (INSERT INTO ai_job_items (job_id, entry_id) SELECT j.id, e FROM j, unnest(:e::uuid[]) AS e)
               SELECT id FROM j""",
        ).bind("p", projectId).bind("k", kind.name).bind("t", contentType).bind("l", locale).bind("a", actor).bind("e", entryIds.toTypedArray())
            .map { r, _ -> r.get("id", UUID::class.java)!! }.one().awaitSingle()

    override suspend fun list(projectId: UUID): List<AiJob> =
        db.sql("SELECT j.*, $counts FROM ai_jobs j WHERE j.project_id = :p ORDER BY j.created_at DESC LIMIT 50").bind("p", projectId).map { r, _ -> job(r) }.all().collectList().awaitSingle()

    override suspend fun find(projectId: UUID, id: UUID): AiJob? =
        db.sql("SELECT j.*, $counts FROM ai_jobs j WHERE j.project_id = :p AND j.id = :id").bind("p", projectId).bind("id", id).map { r, _ -> job(r) }.one().awaitSingleOrNull()

    override suspend fun delete(projectId: UUID, id: UUID): Boolean =
        db.sql("DELETE FROM ai_jobs WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() == 1L

    override suspend fun items(jobId: UUID): List<AiJobItem> =
        db.sql("SELECT i.* FROM ai_job_items i JOIN entries e ON e.id = i.entry_id WHERE i.job_id = :j AND e.deleted_at IS NULL ORDER BY e.created_at, e.id")
            .bind("j", jobId).map { r, _ -> item(r) }.all().collectList().awaitSingle()

    override suspend fun claim(limit: Int, lease: Duration): List<Pair<AiJob, AiJobItem>> {
        val items = db.sql(
            """UPDATE ai_job_items SET locked_until = now() + make_interval(secs => :lease), attempts = attempts + 1
               WHERE (job_id, entry_id) IN (
                   SELECT i.job_id, i.entry_id FROM ai_job_items i JOIN ai_jobs j ON j.id = i.job_id
                   WHERE i.status = 'PENDING' AND j.paused IS NULL AND (i.locked_until IS NULL OR i.locked_until < now())
                   ORDER BY i.updated_at LIMIT :l FOR UPDATE OF i SKIP LOCKED)
               RETURNING *""",
        ).bind("lease", lease.seconds.toDouble()).bind("l", limit).map { r, _ -> item(r) }.all().collectList().awaitSingle()
        if (items.isEmpty()) return emptyList()
        val byId = db.sql("SELECT j.*, $counts FROM ai_jobs j WHERE j.id = ANY(:ids)").bind("ids", items.map { it.jobId }.distinct().toTypedArray())
            .map { r, _ -> job(r) }.all().collectList().awaitSingle().associateBy { it.id }
        return items.mapNotNull { i -> byId[i.jobId]?.let { it to i } }
    }

    override suspend fun setItem(jobId: UUID, entryId: UUID, status: ItemStatus, version: Int?, proposal: Proposal?, error: String?) {
        var q = db.sql(
            """UPDATE ai_job_items SET status = :s, error = :err, version = coalesce(:v, version), proposal = coalesce(:pr, proposal), locked_until = NULL, updated_at = now()
               WHERE job_id = :j AND entry_id = :e""",
        ).bind("s", status.name).bind("j", jobId).bind("e", entryId)
        q = if (error == null) q.bindNull("err", String::class.java) else q.bind("err", error.take(500))
        q = if (version == null) q.bindNull("v", Integer::class.java) else q.bind("v", version)
        q = if (proposal == null) q.bindNull("pr", Json::class.java) else q.bind("pr", JsonCodec.write(proposal))
        q.fetch().awaitRowsUpdated()
    }

    override suspend fun postpone(jobId: UUID, entryId: UUID, delay: Duration, error: String?) {
        val q = db.sql("UPDATE ai_job_items SET locked_until = now() + make_interval(secs => :d), error = :err WHERE job_id = :j AND entry_id = :e")
            .bind("d", delay.seconds.toDouble()).bind("j", jobId).bind("e", entryId)
        (if (error == null) q.bindNull("err", String::class.java) else q.bind("err", error.take(500))).fetch().awaitRowsUpdated()
    }

    override suspend fun pause(jobId: UUID, reason: String?) {
        val q = db.sql("UPDATE ai_jobs SET paused = :r WHERE id = :j").bind("j", jobId)
        (if (reason == null) q.bindNull("r", String::class.java) else q.bind("r", reason.take(500))).fetch().awaitRowsUpdated()
    }

    override suspend fun requeueFailed(jobId: UUID): Int =
        db.sql("UPDATE ai_job_items SET status = 'PENDING', attempts = 0, error = NULL, locked_until = NULL, updated_at = now() WHERE job_id = :j AND status = 'FAILED'")
            .bind("j", jobId).fetch().awaitRowsUpdated().toInt()
}
