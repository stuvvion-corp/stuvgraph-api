package org.stuvvion.stuvgraph.studio.adapter.output.persistence

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Row
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.time.OffsetDateTime
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import org.stuvvion.stuvgraph.studio.application.BackupInfo
import org.stuvvion.stuvgraph.studio.application.BackupRepository
import org.stuvvion.stuvgraph.studio.application.Insight
import org.stuvvion.stuvgraph.studio.application.InsightRepository
import org.stuvvion.stuvgraph.studio.application.NewInsight
import org.stuvvion.stuvgraph.studio.application.SeoCheck
import org.stuvvion.stuvgraph.studio.application.SeoCheckRepository
import org.stuvvion.stuvgraph.studio.application.SettingsRepository
import org.stuvvion.stuvgraph.studio.application.StoredSettings
import org.stuvvion.stuvgraph.studio.application.StudioCodec
import tools.jackson.core.type.TypeReference

private val MAP = object : TypeReference<Map<String, Any?>>() {}
private val STRINGS = object : TypeReference<Map<String, String>>() {}
private fun Row.instant(c: String) = get(c, OffsetDateTime::class.java)!!.toInstant()

private fun DatabaseClient.GenericExecuteSpec.bindN(name: String, value: Any?, type: Class<*>) =
    if (value == null) bindNull(name, type) else bind(name, value)

class R2dbcSettingsRepository(private val db: DatabaseClient) : SettingsRepository {
    private fun map(r: Row) = r.get("section", String::class.java)!! to StoredSettings(
        JsonCodec.read(r.get("data", Json::class.java), MAP).orEmpty(), r.get("secrets_enc", String::class.java), r.instant("updated_at"),
    )

    override suspend fun all(projectId: UUID) =
        db.sql("SELECT section, data, secrets_enc, updated_at FROM project_settings WHERE project_id = :p").bind("p", projectId)
            .map { r, _ -> map(r) }.all().collectList().awaitSingle().toMap()

    override suspend fun find(projectId: UUID, section: String) =
        db.sql("SELECT section, data, secrets_enc, updated_at FROM project_settings WHERE project_id = :p AND section = :s")
            .bind("p", projectId).bind("s", section).map { r, _ -> map(r).second }.one().awaitSingleOrNull()

    override suspend fun save(projectId: UUID, section: String, data: Map<String, Any?>, secretsEnc: String?, actor: String) {
        db.sql(
            """INSERT INTO project_settings (project_id, section, data, secrets_enc, updated_by) VALUES (:p, :s, :d, :e, :a)
               ON CONFLICT (project_id, section) DO UPDATE SET data = :d, secrets_enc = :e, updated_by = :a, updated_at = now()""",
        ).bind("p", projectId).bind("s", section).bind("d", JsonCodec.write(data)).bindN("e", secretsEnc, String::class.java).bind("a", actor)
            .fetch().awaitRowsUpdated()
    }
}

class R2dbcSeoCheckRepository(private val db: DatabaseClient) : SeoCheckRepository {
    private val cols = "id, url, status, score, result, error, created_by, created_at"
    private fun map(r: Row) = SeoCheck(
        r.get("id", UUID::class.java)!!, r.get("url", String::class.java)!!, r.get("status", String::class.java)!!,
        r.get("score", Integer::class.java)?.toInt(), JsonCodec.read(r.get("result", Json::class.java), MAP).orEmpty(),
        r.get("error", String::class.java), r.get("created_by", String::class.java), r.instant("created_at"),
    )

    override suspend fun insert(projectId: UUID, url: String, status: String, score: Int?, result: Map<String, Any?>, error: String?, actor: String) =
        db.sql("INSERT INTO seo_checks (project_id, url, status, score, result, error, created_by) VALUES (:p, :u, :s, :sc, :r, :e, :a) RETURNING $cols")
            .bind("p", projectId).bind("u", url).bind("s", status).bindN("sc", score, Integer::class.java).bind("r", JsonCodec.write(result))
            .bindN("e", error, String::class.java).bind("a", actor).map { r, _ -> map(r) }.one().awaitSingle()

    override suspend fun list(projectId: UUID, limit: Int) =
        db.sql("SELECT $cols FROM seo_checks WHERE project_id = :p ORDER BY created_at DESC LIMIT :l").bind("p", projectId).bind("l", limit)
            .map { r, _ -> map(r) }.all().collectList().awaitSingle()

    override suspend fun countToday(projectId: UUID): Int =
        db.sql("SELECT count(*) AS n FROM seo_checks WHERE project_id = :p AND created_at >= date_trunc('day', now())").bind("p", projectId)
            .map { r, _ -> r.get("n", java.lang.Long::class.java)!!.toInt() }.one().awaitSingle()

    override suspend fun find(projectId: UUID, id: UUID) =
        db.sql("SELECT $cols FROM seo_checks WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id)
            .map { r, _ -> map(r) }.one().awaitSingleOrNull()
}

class R2dbcInsightRepository(private val db: DatabaseClient) : InsightRepository {
    override suspend fun replaceAll(projectId: UUID, items: List<NewInsight>) {
        db.sql("DELETE FROM content_insights WHERE project_id = :p").bind("p", projectId).fetch().awaitRowsUpdated()
        for (i in items) {
            db.sql(
                """INSERT INTO content_insights (project_id, kind, severity, title, description, entry_id, content_type, data)
                   VALUES (:p, :k, :s, :t, :d, :e, :c, :x)""",
            ).bind("p", projectId).bind("k", i.kind).bind("s", i.severity).bind("t", i.title).bind("d", i.description)
                .bindN("e", i.entryId, UUID::class.java).bindN("c", i.contentType, String::class.java).bind("x", JsonCodec.write(i.data))
                .fetch().awaitRowsUpdated()
        }
    }

    override suspend fun list(projectId: UUID) =
        db.sql("SELECT id, kind, severity, title, description, entry_id, content_type, data, created_at FROM content_insights WHERE project_id = :p ORDER BY CASE severity WHEN 'critical' THEN 0 WHEN 'warning' THEN 1 ELSE 2 END, created_at DESC")
            .bind("p", projectId).map { r, _ ->
                Insight(r.get("id", UUID::class.java)!!, r.get("kind", String::class.java)!!, r.get("severity", String::class.java)!!,
                    r.get("title", String::class.java)!!, r.get("description", String::class.java)!!, r.get("entry_id", UUID::class.java),
                    r.get("content_type", String::class.java), JsonCodec.read(r.get("data", Json::class.java), MAP).orEmpty(), r.instant("created_at"))
            }.all().collectList().awaitSingle()
}

class R2dbcBackupRepository(private val db: DatabaseClient) : BackupRepository {
    private val cols = "id, file_name, size_bytes, entries, types, created_by, created_at"
    private fun map(r: Row) = BackupInfo(
        r.get("id", UUID::class.java)!!, r.get("file_name", String::class.java)!!, r.get("size_bytes", java.lang.Long::class.java)!!.toLong(),
        r.get("entries", Integer::class.java)!!.toInt(), r.get("types", Integer::class.java)!!.toInt(), r.get("created_by", String::class.java), r.instant("created_at"),
    )

    override suspend fun insert(projectId: UUID, fileName: String, payload: ByteArray, entries: Int, types: Int, actor: String) =
        db.sql("INSERT INTO content_backups (project_id, file_name, size_bytes, entries, types, payload, created_by) VALUES (:p, :f, :s, :e, :t, :b, :a) RETURNING $cols")
            .bind("p", projectId).bind("f", fileName).bind("s", payload.size.toLong()).bind("e", entries).bind("t", types)
            .bind("b", ByteBuffer.wrap(payload)).bind("a", actor).map { r, _ -> map(r) }.one().awaitSingle()

    override suspend fun list(projectId: UUID) =
        db.sql("SELECT $cols FROM content_backups WHERE project_id = :p ORDER BY created_at DESC").bind("p", projectId)
            .map { r, _ -> map(r) }.all().collectList().awaitSingle()

    override suspend fun payload(projectId: UUID, id: UUID) =
        db.sql("SELECT $cols, payload FROM content_backups WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id)
            .map { r, _ ->
                val buf = r.get("payload", ByteBuffer::class.java)!!
                map(r) to ByteArray(buf.remaining()).also { buf.get(it) }
            }.one().awaitSingleOrNull()

    override suspend fun delete(projectId: UUID, id: UUID) =
        db.sql("DELETE FROM content_backups WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() > 0

    override suspend fun prune(projectId: UUID, keep: Int) {
        db.sql("DELETE FROM content_backups WHERE project_id = :p AND id NOT IN (SELECT id FROM content_backups WHERE project_id = :p ORDER BY created_at DESC LIMIT :k)")
            .bind("p", projectId).bind("k", keep).fetch().awaitRowsUpdated()
    }
}

/** JSON con el mismo mapper que la BD; las copias se comprimen con gzip. */
class JacksonStudioCodec : StudioCodec {
    override fun pack(value: Any?): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { JsonCodec.mapper.writeValue(it, value) }
        return out.toByteArray()
    }
    override fun writeJson(value: Map<String, String>): String = JsonCodec.mapper.writeValueAsString(value)
    override fun readJson(text: String): Map<String, String> = JsonCodec.read(text, STRINGS)
}
