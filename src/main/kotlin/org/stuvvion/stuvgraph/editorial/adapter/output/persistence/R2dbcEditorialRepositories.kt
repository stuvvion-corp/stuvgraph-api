package org.stuvvion.stuvgraph.editorial.adapter.output.persistence

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Row
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.transaction.reactive.executeAndAwait
import org.stuvvion.stuvgraph.editorial.application.port.CommentRepository
import org.stuvvion.stuvgraph.editorial.application.port.ReleaseRepository
import org.stuvvion.stuvgraph.editorial.application.port.UnitOfWork
import org.stuvvion.stuvgraph.editorial.application.port.WorkflowRepository
import org.stuvvion.stuvgraph.editorial.domain.Approval
import org.stuvvion.stuvgraph.editorial.domain.Comment
import org.stuvvion.stuvgraph.editorial.domain.Decision
import org.stuvvion.stuvgraph.editorial.domain.Release
import org.stuvvion.stuvgraph.editorial.domain.ReleaseAction
import org.stuvvion.stuvgraph.editorial.domain.ReleaseItem
import org.stuvvion.stuvgraph.editorial.domain.ReleaseStatus
import org.stuvvion.stuvgraph.editorial.domain.Workflow
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import tools.jackson.core.type.TypeReference

private val WORKFLOW = object : TypeReference<Workflow>() {}

private fun ts(i: Instant?): OffsetDateTime? = i?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) }
private fun Row.text(c: String): String? = get(c, String::class.java)
private fun Row.uuid(c: String): UUID? = get(c, UUID::class.java)
private fun Row.int(c: String): Int = get(c, Number::class.java)!!.toInt()
private fun Row.instant(c: String): Instant? = get(c, OffsetDateTime::class.java)?.toInstant()
private fun DatabaseClient.GenericExecuteSpec.bindN(name: String, value: Any?, type: Class<*>) = if (value == null) bindNull(name, type) else bind(name, value)

class ReactiveUnitOfWork(private val tx: TransactionalOperator) : UnitOfWork {
    override suspend fun <T : Any> run(block: suspend () -> T): T = tx.executeAndAwait { block() }
}

class R2dbcWorkflowRepository(private val db: DatabaseClient) : WorkflowRepository {
    override suspend fun find(projectId: UUID): Workflow =
        db.sql("SELECT definition FROM editorial_workflows WHERE project_id = :p").bind("p", projectId)
            .map { r, _ -> JsonCodec.read(r.get("definition", Json::class.java), WORKFLOW)!! }.one().awaitSingleOrNull() ?: Workflow()

    override suspend fun save(projectId: UUID, workflow: Workflow, actor: String) {
        db.sql(
            """INSERT INTO editorial_workflows (project_id, definition, updated_by) VALUES (:p, :s, :a)
               ON CONFLICT (project_id) DO UPDATE SET definition = excluded.definition, updated_by = excluded.updated_by, updated_at = now()""",
        ).bind("p", projectId).bind("s", JsonCodec.write(mapOf("stages" to workflow.stages, "selfApproval" to workflow.selfApproval))).bind("a", actor).fetch().awaitRowsUpdated()
    }

    override suspend fun decisions(projectId: UUID, entryId: UUID): List<Approval> =
        db.sql("SELECT version, stage, decision, note, actor, actor_name, created_at FROM entry_approvals WHERE project_id = :p AND entry_id = :e ORDER BY created_at DESC LIMIT 100")
            .bind("p", projectId).bind("e", entryId)
            .map { r, _ -> Approval(r.int("version"), r.text("stage")!!, Decision.valueOf(r.text("decision")!!), r.text("note"), r.text("actor")!!, r.text("actor_name"), r.instant("created_at")!!) }
            .all().collectList().awaitSingle()

    override suspend fun record(projectId: UUID, entryId: UUID, version: Int, stage: String, decision: Decision, note: String?, actor: String, actorName: String?) {
        db.sql("INSERT INTO entry_approvals (project_id, entry_id, version, stage, decision, note, actor, actor_name) VALUES (:p, :e, :v, :s, :d, :n, :a, :an)")
            .bind("p", projectId).bind("e", entryId).bind("v", version).bind("s", stage).bind("d", decision.name)
            .bindN("n", note, String::class.java).bind("a", actor).bindN("an", actorName, String::class.java).fetch().awaitRowsUpdated()
    }
}

class R2dbcReleaseRepository(private val db: DatabaseClient) : ReleaseRepository {
    private val select = """SELECT r.*, (SELECT count(*) FROM release_items i JOIN entries e ON e.id = i.entry_id AND e.deleted_at IS NULL WHERE i.release_id = r.id) AS items FROM releases r"""

    private fun map(r: Row) = Release(
        r.uuid("id")!!, r.uuid("project_id")!!, r.text("name")!!, r.text("description"), ReleaseStatus.valueOf(r.text("status")!!),
        r.instant("publish_at"), r.instant("published_at"), r.text("error"), r.text("created_by"), r.instant("created_at")!!, r.instant("updated_at")!!, r.int("items"),
    )

    override suspend fun list(projectId: UUID): List<Release> =
        db.sql("$select WHERE r.project_id = :p ORDER BY r.created_at DESC LIMIT 200").bind("p", projectId).map { r, _ -> map(r) }.all().collectList().awaitSingle()

    override suspend fun find(projectId: UUID, id: UUID): Release? =
        db.sql("$select WHERE r.project_id = :p AND r.id = :id").bind("p", projectId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun insert(projectId: UUID, name: String, description: String?, actor: String): Release {
        val id = db.sql("INSERT INTO releases (project_id, name, description, created_by) VALUES (:p, :n, :d, :a) RETURNING id")
            .bind("p", projectId).bind("n", name).bindN("d", description, String::class.java).bind("a", actor).map { r, _ -> r.uuid("id")!! }.one().awaitSingle()
        return find(projectId, id)!!
    }

    override suspend fun update(projectId: UUID, id: UUID, name: String, description: String?): Release? {
        db.sql("UPDATE releases SET name = :n, description = :d, updated_at = now() WHERE project_id = :p AND id = :id")
            .bind("n", name).bindN("d", description, String::class.java).bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated()
        return find(projectId, id)
    }

    override suspend fun delete(projectId: UUID, id: UUID): Boolean =
        db.sql("DELETE FROM releases WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() == 1L

    override suspend fun transition(projectId: UUID, id: UUID, from: Set<ReleaseStatus>, to: ReleaseStatus, publishAt: Instant?, publishedAt: Instant?, error: String?): Boolean =
        db.sql("UPDATE releases SET status = :to, publish_at = :pa, published_at = :pub, error = :e, updated_at = now() WHERE project_id = :p AND id = :id AND status = ANY(:from)")
            .bind("to", to.name).bindN("pa", ts(publishAt), OffsetDateTime::class.java).bindN("pub", ts(publishedAt), OffsetDateTime::class.java)
            .bindN("e", error, String::class.java).bind("p", projectId).bind("id", id).bind("from", from.map { it.name }.toTypedArray()).fetch().awaitRowsUpdated() == 1L

    override suspend fun items(projectId: UUID, id: UUID): List<ReleaseItem> =
        db.sql("""SELECT i.entry_id, i.action FROM release_items i JOIN entries e ON e.id = i.entry_id
                  WHERE i.release_id = :id AND e.project_id = :p AND e.deleted_at IS NULL ORDER BY i.added_at, i.entry_id""")
            .bind("id", id).bind("p", projectId).map { r, _ -> ReleaseItem(r.uuid("entry_id")!!, ReleaseAction.valueOf(r.text("action")!!)) }.all().collectList().awaitSingle()

    override suspend fun putItem(id: UUID, item: ReleaseItem) {
        db.sql("INSERT INTO release_items (release_id, entry_id, action) VALUES (:r, :e, :a) ON CONFLICT (release_id, entry_id) DO UPDATE SET action = excluded.action")
            .bind("r", id).bind("e", item.entryId).bind("a", item.action.name).fetch().awaitRowsUpdated()
    }

    override suspend fun removeItem(id: UUID, entryId: UUID): Boolean =
        db.sql("DELETE FROM release_items WHERE release_id = :r AND entry_id = :e").bind("r", id).bind("e", entryId).fetch().awaitRowsUpdated() == 1L

    override suspend fun due(now: Instant, limit: Int): List<Release> =
        db.sql("$select WHERE r.status = 'SCHEDULED' AND r.publish_at <= :now ORDER BY r.publish_at LIMIT :l").bind("now", ts(now)!!).bind("l", limit)
            .map { r, _ -> map(r) }.all().collectList().awaitSingle()
}

class R2dbcCommentRepository(private val db: DatabaseClient) : CommentRepository {
    private fun map(r: Row) = Comment(
        r.uuid("id")!!, r.uuid("entry_id")!!, r.uuid("parent_id"), r.text("field"), r.text("author")!!, r.text("author_name"),
        r.text("body")!!, r.instant("resolved_at"), r.instant("created_at")!!, r.instant("updated_at")!!,
    )

    override suspend fun list(projectId: UUID, entryId: UUID): List<Comment> =
        db.sql("SELECT * FROM entry_comments WHERE project_id = :p AND entry_id = :e ORDER BY created_at LIMIT 500").bind("p", projectId).bind("e", entryId)
            .map { r, _ -> map(r) }.all().collectList().awaitSingle()

    override suspend fun find(projectId: UUID, id: UUID): Comment? =
        db.sql("SELECT * FROM entry_comments WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun insert(projectId: UUID, entryId: UUID, parentId: UUID?, field: String?, author: String, authorName: String?, body: String): Comment =
        db.sql("INSERT INTO entry_comments (project_id, entry_id, parent_id, field, author, author_name, body) VALUES (:p, :e, :pa, :f, :a, :an, :b) RETURNING *")
            .bind("p", projectId).bind("e", entryId).bindN("pa", parentId, UUID::class.java).bindN("f", field, String::class.java)
            .bind("a", author).bindN("an", authorName, String::class.java).bind("b", body).map { r, _ -> map(r) }.one().awaitSingle()

    override suspend fun updateBody(projectId: UUID, id: UUID, body: String): Comment? =
        db.sql("UPDATE entry_comments SET body = :b, updated_at = now() WHERE project_id = :p AND id = :id RETURNING *")
            .bind("b", body).bind("p", projectId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun resolve(projectId: UUID, id: UUID, resolved: Boolean, actor: String): Comment? =
        db.sql("UPDATE entry_comments SET resolved_at = CASE WHEN :r THEN now() END, resolved_by = CASE WHEN :r THEN :a END WHERE project_id = :p AND id = :id RETURNING *")
            .bind("r", resolved).bind("a", actor).bind("p", projectId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun delete(projectId: UUID, id: UUID): Boolean =
        db.sql("DELETE FROM entry_comments WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() == 1L
}
