package org.stuvvion.stuvgraph.experiments.adapter.output.persistence

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Row
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.dao.DuplicateKeyException
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.stuvvion.stuvgraph.experiments.application.ExperimentRepository
import org.stuvvion.stuvgraph.experiments.domain.Experiment
import org.stuvvion.stuvgraph.experiments.domain.ExperimentDraft
import org.stuvvion.stuvgraph.experiments.domain.ExperimentStatus
import org.stuvvion.stuvgraph.experiments.domain.Goal
import org.stuvvion.stuvgraph.experiments.domain.GoalType
import org.stuvvion.stuvgraph.experiments.domain.Variant
import org.stuvvion.stuvgraph.experiments.domain.VariantCount
import org.stuvvion.stuvgraph.experiments.domain.VariantEvent
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import tools.jackson.core.type.TypeReference

class R2dbcExperimentRepository(private val db: DatabaseClient) : ExperimentRepository {
    private val variants = object : TypeReference<List<Variant>>() {}

    private fun map(r: Row) = Experiment(
        r.get("id", UUID::class.java)!!, r.get("project_id", UUID::class.java)!!, r.get("entry_id", UUID::class.java)!!, r.get("name", String::class.java)!!,
        ExperimentStatus.valueOf(r.get("status", String::class.java)!!), JsonCodec.read(r.get("variants", Json::class.java), variants).orEmpty(),
        Goal(GoalType.valueOf(r.get("goal_type", String::class.java)!!), r.get("goal_value", String::class.java)!!), r.get("winner", String::class.java),
        r.get("created_at", OffsetDateTime::class.java)!!.toInstant(), r.get("started_at", OffsetDateTime::class.java)?.toInstant(), r.get("stopped_at", OffsetDateTime::class.java)?.toInstant(),
    )

    override suspend fun list(projectId: UUID): List<Experiment> =
        db.sql("SELECT x.* FROM experiments x JOIN entries e ON e.id = x.entry_id AND e.deleted_at IS NULL WHERE x.project_id = :p ORDER BY x.created_at DESC LIMIT 200")
            .bind("p", projectId).map { r, _ -> map(r) }.all().collectList().awaitSingle()

    override suspend fun find(projectId: UUID, id: UUID): Experiment? =
        db.sql("SELECT * FROM experiments WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun running(projectId: UUID, entryId: UUID): Experiment? =
        db.sql("SELECT * FROM experiments WHERE entry_id = :e AND status = 'RUNNING' AND project_id = :p").bind("p", projectId).bind("e", entryId)
            .map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun insert(projectId: UUID, entryId: UUID, draft: ExperimentDraft, actor: String): Experiment =
        db.sql("INSERT INTO experiments (project_id, entry_id, name, variants, goal_type, goal_value, created_by) VALUES (:p, :e, :n, :v, :gt, :gv, :a) RETURNING *")
            .bind("p", projectId).bind("e", entryId).bind("n", draft.name).bind("v", JsonCodec.write(draft.variants)).bind("gt", draft.goal.type.name).bind("gv", draft.goal.value).bind("a", actor)
            .map { r, _ -> map(r) }.one().awaitSingle()

    override suspend fun update(projectId: UUID, id: UUID, draft: ExperimentDraft): Experiment? =
        db.sql("UPDATE experiments SET name = :n, variants = :v, goal_type = :gt, goal_value = :gv WHERE project_id = :p AND id = :id AND status = 'DRAFT' RETURNING *")
            .bind("n", draft.name).bind("v", JsonCodec.write(draft.variants)).bind("gt", draft.goal.type.name).bind("gv", draft.goal.value).bind("p", projectId).bind("id", id)
            .map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun transition(projectId: UUID, id: UUID, from: ExperimentStatus, to: ExperimentStatus, winner: String?): Boolean {
        val moment = if (to == ExperimentStatus.RUNNING) "started_at" else "stopped_at"
        val q = db.sql("UPDATE experiments SET status = :to, winner = :w, $moment = now() WHERE project_id = :p AND id = :id AND status = :from")
            .bind("to", to.name).bind("from", from.name).bind("p", projectId).bind("id", id)
        return try {
            (if (winner == null) q.bindNull("w", String::class.java) else q.bind("w", winner)).fetch().awaitRowsUpdated() == 1L
        } catch (e: DuplicateKeyException) { false } // experiments_running_uq: la entrada ya tiene otra en marcha
    }

    override suspend fun delete(projectId: UUID, id: UUID): Boolean =
        db.sql("DELETE FROM experiments WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() == 1L

    override suspend fun counts(id: UUID): Map<String, VariantCount> =
        db.sql("SELECT variant, exposures, conversions FROM experiment_results WHERE experiment_id = :id").bind("id", id)
            .map { r, _ -> r.get("variant", String::class.java)!! to VariantCount((r.get("exposures") as Number).toLong(), (r.get("conversions") as Number).toLong()) }
            .all().collectList().awaitSingle().toMap()

    override suspend fun count(events: List<VariantEvent>) {
        val rows = events.groupBy { Triple(it.projectId, it.experimentId, it.variant) }.map { (k, list) ->
            mapOf("p" to k.first.toString(), "x" to k.second.toString(), "v" to k.third, "e" to list.count { !it.conversion }, "c" to list.count { it.conversion })
        }
        db.sql(
            """INSERT INTO experiment_results (experiment_id, variant, exposures, conversions)
               SELECT x.id, r.v, r.e, r.c FROM jsonb_to_recordset(:rows) AS r(p uuid, x uuid, v text, e bigint, c bigint)
               JOIN experiments x ON x.id = r.x AND x.project_id = r.p AND x.status = 'RUNNING'
                    AND EXISTS (SELECT 1 FROM jsonb_array_elements(x.variants) AS k WHERE k ->> 'key' = r.v)
               ORDER BY x.id, r.v
               ON CONFLICT (experiment_id, variant) DO UPDATE SET exposures = experiment_results.exposures + excluded.exposures,
                   conversions = experiment_results.conversions + excluded.conversions""",
        ).bind("rows", JsonCodec.write(rows)).fetch().awaitRowsUpdated()
    }
}
