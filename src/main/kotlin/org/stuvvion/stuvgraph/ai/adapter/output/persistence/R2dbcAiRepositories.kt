package org.stuvvion.stuvgraph.ai.adapter.output.persistence

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.stuvvion.stuvgraph.ai.application.port.AiLedger
import org.stuvvion.stuvgraph.ai.application.port.EmbeddingStore
import org.stuvvion.stuvgraph.ai.application.port.LedgerItem
import org.stuvvion.stuvgraph.ai.application.port.Neighbor
import org.stuvvion.stuvgraph.ai.domain.AiOperation
import org.stuvvion.stuvgraph.ai.domain.Usage

class R2dbcAiLedger(private val db: DatabaseClient) : AiLedger {
    override suspend fun tokensUsedSince(organizationId: UUID, since: Instant): Long =
        db.sql("SELECT coalesce(sum(input_tokens + output_tokens), 0) AS t FROM ai_generations WHERE organization_id = :o AND created_at >= :s AND status = 'SUCCEEDED'")
            .bind("o", organizationId).bind("s", OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
            .map { r, _ -> (r.get("t", Number::class.java) ?: 0).toLong() }.one().awaitSingle()

    override suspend fun record(projectId: UUID, organizationId: UUID, actor: String, op: AiOperation, model: String, usage: Usage, status: String): UUID =
        db.sql(
            """INSERT INTO ai_generations (project_id, organization_id, actor, operation, model, input_tokens, output_tokens, status)
               VALUES (:p, :o, :a, :op, :m, :i, :out, :st) RETURNING id""",
        ).bind("p", projectId).bind("o", organizationId).bind("a", actor.take(200)).bind("op", op.name).bind("m", model.take(200))
            .bind("i", usage.inputTokens).bind("out", usage.outputTokens).bind("st", status)
            .map { r, _ -> r.get("id", UUID::class.java)!! }.one().awaitSingle()

    override suspend fun unreported(limit: Int): List<LedgerItem> =
        db.sql("SELECT id, organization_id, input_tokens + output_tokens AS t FROM ai_generations WHERE reported_at IS NULL AND status = 'SUCCEEDED' ORDER BY created_at LIMIT :l")
            .bind("l", limit).map { r, _ -> LedgerItem(r.get("id", UUID::class.java)!!, r.get("organization_id", UUID::class.java)!!, (r.get("t", Number::class.java) ?: 0).toLong()) }
            .all().collectList().awaitSingle()

    override suspend fun markReported(id: UUID) {
        db.sql("UPDATE ai_generations SET reported_at = now() WHERE id = :id").bind("id", id).fetch().awaitRowsUpdated()
    }

    override suspend fun callsSince(organizationId: UUID, op: AiOperation, since: Instant): Long =
        db.sql("SELECT count(*) AS c FROM ai_generations WHERE organization_id = :o AND operation = :op AND created_at >= :s AND status = 'SUCCEEDED'")
            .bind("o", organizationId).bind("op", op.name).bind("s", OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
            .map { r, _ -> (r.get("c", Number::class.java) ?: 0).toLong() }.one().awaitSingle()

    override suspend fun creditBalance(organizationId: UUID): Long =
        db.sql("SELECT coalesce(sum(delta), 0) AS b FROM ai_credit_ledger WHERE organization_id = :o").bind("o", organizationId)
            .map { r, _ -> (r.get("b", Number::class.java) ?: 0).toLong() }.one().awaitSingle()

    override suspend fun addCredit(organizationId: UUID, tokens: Long, kind: String, note: String?, actor: String) {
        db.sql("INSERT INTO ai_credit_ledger (organization_id, delta, kind, note, actor) VALUES (:o, :d, :k, :n, :a)")
            .bind("o", organizationId).bind("d", tokens).bind("k", kind).bind("a", actor.take(200))
            .let { if (note == null) it.bindNull("n", String::class.java) else it.bind("n", note.take(500)) }
            .fetch().awaitRowsUpdated()
    }

    override suspend fun overageMode(organizationId: UUID): String =
        db.sql("SELECT overage_mode FROM ai_credit_settings WHERE organization_id = :o").bind("o", organizationId)
            .map { r, _ -> r.get("overage_mode", String::class.java)!! }.one().awaitSingleOrNull() ?: "BLOCK"

    override suspend fun setOverageMode(organizationId: UUID, mode: String) {
        db.sql("INSERT INTO ai_credit_settings (organization_id, overage_mode) VALUES (:o, :m) ON CONFLICT (organization_id) DO UPDATE SET overage_mode = :m, updated_at = now()")
            .bind("o", organizationId).bind("m", mode).fetch().awaitRowsUpdated()
    }
}

/** pgvector por R2DBC: el vector viaja como literal de texto `[x,y,…]` con cast `::vector` (sin códec binario). */
class R2dbcEmbeddingStore(private val db: DatabaseClient) : EmbeddingStore {

    private fun literal(v: FloatArray) = v.joinToString(",", "[", "]")
    private fun parse(s: String) = s.trim('[', ']').split(',').map { it.trim().toFloat() }.toFloatArray()

    override suspend fun currentHash(entryId: UUID, locale: String): String? =
        db.sql("SELECT content_hash FROM entry_embeddings WHERE entry_id = :e AND locale = :l").bind("e", entryId).bind("l", locale)
            .map { r, _ -> r.get("content_hash", String::class.java)!! }.one().awaitSingleOrNull()

    override suspend fun upsert(entryId: UUID, locale: String, projectId: UUID, model: String, contentHash: String, vector: FloatArray) {
        db.sql(
            """INSERT INTO entry_embeddings (entry_id, locale, project_id, model, content_hash, embedding)
               VALUES (:e, :l, :p, :m, :h, CAST(:v AS vector))
               ON CONFLICT (entry_id, locale) DO UPDATE SET model = excluded.model, content_hash = excluded.content_hash,
                   embedding = excluded.embedding, updated_at = now()""",
        ).bind("e", entryId).bind("l", locale).bind("p", projectId).bind("m", model).bind("h", contentHash).bind("v", literal(vector))
            .fetch().awaitRowsUpdated()
    }

    override suspend fun delete(entryId: UUID) {
        db.sql("DELETE FROM entry_embeddings WHERE entry_id = :e").bind("e", entryId).fetch().awaitRowsUpdated()
    }

    override suspend fun nearest(projectId: UUID, vector: FloatArray, locale: String, contentTypeId: UUID?, limit: Int, excludeEntry: UUID?): List<Neighbor> {
        val sql = StringBuilder(
            """SELECT x.entry_id, 1 - (x.embedding <=> CAST(:v AS vector)) AS score
               FROM entry_embeddings x JOIN entries e ON e.id = x.entry_id
               WHERE x.project_id = :p AND x.locale = :l AND e.status = 'PUBLISHED' AND e.deleted_at IS NULL""",
        )
        if (contentTypeId != null) sql.append(" AND e.content_type_id = :t")
        if (excludeEntry != null) sql.append(" AND x.entry_id <> :ex")
        sql.append(" ORDER BY x.embedding <=> CAST(:v AS vector) LIMIT :lim")
        var spec = db.sql(sql.toString()).bind("v", literal(vector)).bind("p", projectId).bind("l", locale).bind("lim", limit)
        if (contentTypeId != null) spec = spec.bind("t", contentTypeId)
        if (excludeEntry != null) spec = spec.bind("ex", excludeEntry)
        return spec.map { r, _ -> Neighbor(r.get("entry_id", UUID::class.java)!!, (r.get("score", Number::class.java) ?: 0).toDouble()) }
            .all().collectList().awaitSingle()
    }

    override suspend fun vectorOf(entryId: UUID, locale: String): FloatArray? =
        db.sql("SELECT embedding::text AS v FROM entry_embeddings WHERE entry_id = :e AND locale = :l").bind("e", entryId).bind("l", locale)
            .map { r, _ -> r.get("v", String::class.java)!! }.one().awaitSingleOrNull()?.let(::parse)
}
