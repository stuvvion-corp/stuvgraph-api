package org.stuvvion.stuvgraph.importer.adapter.output.persistence

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Row
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.stuvvion.stuvgraph.importer.application.ExistingAsset
import org.stuvvion.stuvgraph.importer.application.ExistingRows
import org.stuvvion.stuvgraph.importer.application.ImportSink
import org.stuvvion.stuvgraph.importer.application.ImportedAsset
import org.stuvvion.stuvgraph.importer.domain.EntryDraft
import org.stuvvion.stuvgraph.importer.domain.LegacyApiKey
import org.stuvvion.stuvgraph.importer.domain.LegacyMapping
import org.stuvvion.stuvgraph.importer.domain.LegacyTeam
import org.stuvvion.stuvgraph.importer.domain.LegacyWebhook
import org.stuvvion.stuvgraph.importer.domain.TypeDraft
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec

private const val ACTOR = "import:laravel"

class R2dbcImportSink(private val db: DatabaseClient) : ImportSink {

    private fun DatabaseClient.GenericExecuteSpec.bindN(name: String, value: Any?, type: Class<*>) =
        if (value == null) bindNull(name, type) else bind(name, value)

    private suspend fun DatabaseClient.GenericExecuteSpec.id(): UUID? = map { r, _ -> r.get("id", UUID::class.java)!! }.one().awaitSingleOrNull()

    override suspend fun existing(team: LegacyTeam): ExistingRows? {
        val project = db.sql("SELECT id FROM projects WHERE legacy_team_id = :t").bind("t", team.id).id() ?: return null
        suspend fun <T : Any> rows(sql: String, map: (Row) -> T): List<T> = db.sql(sql).bind("p", project).map { r, _ -> map(r) }.all().collectList().awaitSingle()
        return ExistingRows(
            project,
            rows("SELECT api_id, id FROM content_types WHERE project_id = :p") { it.get("api_id", String::class.java)!! to it.get("id", UUID::class.java)!! }.toMap(),
            // Incluye las borradas en el panel nuevo: borrar allí también es una decisión del editor.
            rows("SELECT legacy_ref, id FROM entries WHERE project_id = :p AND legacy_ref IS NOT NULL") { it.get("legacy_ref", String::class.java)!! to it.get("id", UUID::class.java)!! }.toMap(),
            rows("SELECT token_hash FROM api_keys WHERE project_id = :p") { it.get("token_hash", String::class.java)!! }.toSet(),
            rows("SELECT legacy_id FROM webhooks WHERE project_id = :p AND legacy_id IS NOT NULL") { (it.get("legacy_id") as Number).toLong() }.toSet(),
        )
    }

    override suspend fun fillTypeMeta(projectId: UUID, type: TypeDraft) {
        db.sql(
            """UPDATE content_types t SET legacy = coalesce(t.legacy, :lg), meta = (CAST(:m AS jsonb) || t.meta) || CASE WHEN CAST(:m AS jsonb)->'fields' IS NOT NULL THEN jsonb_build_object('fields', (
                 SELECT coalesce(jsonb_object_agg(k, coalesce(CAST(:m AS jsonb)->'fields'->k, '{}') || jsonb_strip_nulls(coalesce(t.meta->'fields'->k, '{}'))), '{}')
                 FROM (SELECT jsonb_object_keys(CAST(:m AS jsonb)->'fields') UNION SELECT jsonb_object_keys(coalesce(t.meta->'fields', '{}'))) AS keys(k)
               )) ELSE '{}'::jsonb END
               WHERE project_id = :p AND api_id = :a""",
        ).bind("p", projectId).bind("a", type.apiId).bind("m", JsonCodec.write(type.meta))
            .bindN("lg", type.legacy?.let(JsonCodec::write), Json::class.java).fetch().rowsUpdated().awaitSingle()
    }

    override suspend fun fillSettings(projectId: UUID, section: String, values: Map<String, Any?>) {
        db.sql(
            """INSERT INTO project_settings (project_id, section, data, updated_by) VALUES (:p, :s, :d, :a)
               ON CONFLICT (project_id, section) DO UPDATE SET data = EXCLUDED.data || project_settings.data, updated_at = now()""",
        ).bind("p", projectId).bind("s", section).bind("d", JsonCodec.write(values)).bind("a", ACTOR).fetch().rowsUpdated().awaitSingle()
    }

    override suspend fun upsertProject(team: LegacyTeam, organizationId: UUID): UUID {
        val locales = team.locales.toTypedArray()
        db.sql("UPDATE projects SET name = :n, default_locale = :d, locales = :l, updated_at = now() WHERE legacy_team_id = :t RETURNING id")
            .bind("n", team.name).bind("d", team.defaultLocale).bind("l", locales).bind("t", team.id).id()?.let { return it }
        val slug = LegacyMapping.slug(team.slug) ?: "team-${team.id}"
        // Proyecto ya creado desde el panel para esa organización con el mismo slug: se vincula en lugar de duplicarlo.
        db.sql("UPDATE projects SET legacy_team_id = :t, default_locale = :d, locales = :l, updated_at = now() WHERE organization_id = :o AND slug = :s AND legacy_team_id IS NULL RETURNING id")
            .bind("t", team.id).bind("d", team.defaultLocale).bind("l", locales).bind("o", organizationId).bind("s", slug).id()?.let { return it }
        return db.sql("INSERT INTO projects (organization_id, name, slug, default_locale, locales, legacy_team_id) VALUES (:o, :n, :s, :d, :l, :t) RETURNING id")
            .bind("o", organizationId).bind("n", team.name).bind("s", slug).bind("d", team.defaultLocale).bind("l", locales).bind("t", team.id).id()!!
    }

    override suspend fun upsertType(projectId: UUID, type: TypeDraft): UUID =
        db.sql(
            """INSERT INTO content_types (project_id, api_id, name, description, kind, fields, is_active, sort_order, legacy, meta)
               VALUES (:p, :a, :n, :d, :k, :f, :ac, :o, :lg, :m)
               ON CONFLICT (project_id, api_id) DO UPDATE SET name = EXCLUDED.name, description = EXCLUDED.description, kind = EXCLUDED.kind,
                 fields = EXCLUDED.fields, is_active = EXCLUDED.is_active, sort_order = EXCLUDED.sort_order, legacy = EXCLUDED.legacy,
                 meta = EXCLUDED.meta, updated_at = now()
               RETURNING id""",
        ).bind("p", projectId).bind("a", type.apiId).bind("n", type.name).bindN("d", type.description, String::class.java)
            .bind("k", type.kind.name).bind("f", JsonCodec.write(type.fields)).bind("ac", type.active).bind("o", type.order)
            .bindN("lg", type.legacy?.let(JsonCodec::write), Json::class.java).bind("m", JsonCodec.write(type.meta)).id()!!

    override suspend fun upsertEntry(projectId: UUID, typeId: UUID, entry: EntryDraft): UUID =
        db.sql(
            """INSERT INTO entries (project_id, content_type_id, slug, status, data, seo, publish_at, published_at, created_by, updated_by, created_at, updated_at, legacy_ref)
               VALUES (:p, :t, :s, :st, :d, :seo, :pa, :pu, :a, :a, coalesce(:c, now()), coalesce(:u, now()), :ref)
               ON CONFLICT (project_id, legacy_ref) WHERE legacy_ref IS NOT NULL DO UPDATE SET content_type_id = EXCLUDED.content_type_id,
                 slug = EXCLUDED.slug, status = EXCLUDED.status, data = EXCLUDED.data, seo = EXCLUDED.seo, publish_at = EXCLUDED.publish_at,
                 published_at = EXCLUDED.published_at, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at,
                 version = entries.version + 1, deleted_at = NULL
               RETURNING id""",
        ).bind("p", projectId).bind("t", typeId).bindN("s", entry.slug, String::class.java).bind("st", entry.status.name)
            .bind("d", JsonCodec.write(entry.data)).bindN("seo", entry.seo?.let(JsonCodec::write), Json::class.java)
            .bindN("pa", entry.publishAt, Instant::class.java).bindN("pu", entry.publishedAt, Instant::class.java).bind("a", ACTOR)
            .bindN("c", entry.createdAt, Instant::class.java).bindN("u", entry.updatedAt, Instant::class.java).bind("ref", entry.legacyRef).id()!!

    override suspend fun setReference(projectId: UUID, entryId: UUID, locale: String, field: String, targetId: UUID) {
        db.sql("UPDATE entries SET data = jsonb_set(data, CAST(ARRAY[:l, :f] AS text[]), to_jsonb(CAST(:v AS text)), true) WHERE project_id = :p AND id = :id AND data ? :l")
            .bind("l", locale).bind("f", field).bind("v", targetId.toString()).bind("p", projectId).bind("id", entryId).fetch().rowsUpdated().awaitSingle()
        db.sql("DELETE FROM entry_references WHERE from_entry_id = :id AND field = :f").bind("id", entryId).bind("f", field).fetch().rowsUpdated().awaitSingle()
        db.sql("INSERT INTO entry_references (project_id, from_entry_id, field, to_entry_id, position) VALUES (:p, :id, :f, :to, 0)")
            .bind("p", projectId).bind("id", entryId).bind("f", field).bind("to", targetId).fetch().rowsUpdated().awaitSingle()
    }

    override suspend fun upsertApiKey(projectId: UUID, key: LegacyApiKey, abilities: List<String>): Boolean =
        db.sql(
            """INSERT INTO api_keys (project_id, name, environment, key_prefix, token_hash, abilities, expires_at, last_used_at)
               VALUES (:p, :n, :e, :pre, :h, :a, :x, :lu)
               ON CONFLICT (token_hash) DO UPDATE SET name = EXCLUDED.name, environment = EXCLUDED.environment, abilities = EXCLUDED.abilities,
                 expires_at = EXCLUDED.expires_at WHERE api_keys.project_id = EXCLUDED.project_id
               RETURNING id""",
        ).bind("p", projectId).bind("n", key.name.ifBlank { "API key ${key.id}" }).bind("e", if (key.environment == "test") "test" else "live")
            .bind("pre", key.prefix.take(16)).bind("h", key.tokenHash.lowercase()).bind("a", abilities.toTypedArray())
            .bindN("x", key.expiresAt, Instant::class.java).bindN("lu", key.lastUsedAt, Instant::class.java).id() != null

    override suspend fun upsertWebhook(projectId: UUID, hook: LegacyWebhook, events: Set<String>, active: Boolean, secretEnc: String, replaceSecret: Boolean) {
        db.sql(
            """INSERT INTO webhooks (project_id, name, url, events, environment, secret_enc, active, legacy_id)
               VALUES (:p, :n, :u, :ev, :e, :s, :a, :l)
               ON CONFLICT (project_id, legacy_id) WHERE legacy_id IS NOT NULL DO UPDATE SET name = EXCLUDED.name, url = EXCLUDED.url,
                 events = EXCLUDED.events, environment = EXCLUDED.environment, active = EXCLUDED.active, updated_at = now(),
                 secret_enc = CASE WHEN :r THEN EXCLUDED.secret_enc ELSE webhooks.secret_enc END""",
        ).bind("p", projectId).bind("n", hook.name.ifBlank { "Webhook ${hook.id}" }).bind("u", hook.url.trim()).bind("ev", events.toTypedArray())
            .bind("e", if (hook.environment == "test") "test" else "live").bind("s", secretEnc).bind("a", active).bind("l", hook.id).bind("r", replaceSecret)
            .fetch().rowsUpdated().awaitSingle()
    }

    override suspend fun findAsset(projectId: UUID, legacyId: Long): ExistingAsset? =
        db.sql("SELECT id, size_bytes, status FROM assets WHERE project_id = :p AND legacy_id = :l").bind("p", projectId).bind("l", legacyId)
            .map { r, _ -> ExistingAsset(r.get("id", UUID::class.java)!!, (r.get("size_bytes") as Number).toLong(), r.get("status", String::class.java) == "READY") }
            .one().awaitSingleOrNull()

    override suspend fun upsertAsset(projectId: UUID, asset: ImportedAsset) {
        db.sql(
            """INSERT INTO assets (id, project_id, status, file_name, mime_type, size_bytes, storage_key, folder, title, alt, legacy_id, created_by)
               VALUES (:id, :p, 'READY', :fn, :m, :sz, :k, :f, :t, :alt, :l, :a)
               ON CONFLICT (project_id, legacy_id) WHERE legacy_id IS NOT NULL DO UPDATE SET status = 'READY', file_name = EXCLUDED.file_name,
                 mime_type = EXCLUDED.mime_type, size_bytes = EXCLUDED.size_bytes, storage_key = EXCLUDED.storage_key, folder = EXCLUDED.folder,
                 title = EXCLUDED.title, alt = EXCLUDED.alt, updated_at = now()""",
        ).bind("id", asset.id).bind("p", projectId).bind("fn", asset.fileName).bind("m", asset.mimeType).bind("sz", asset.size)
            .bind("k", asset.storageKey).bind("f", asset.folder).bindN("t", asset.title, String::class.java).bind("alt", JsonCodec.write(asset.alt))
            .bind("l", asset.legacyId).bind("a", ACTOR).fetch().rowsUpdated().awaitSingle()
    }

    override suspend fun requestIndex(projectId: UUID, entryId: UUID) {
        db.sql("INSERT INTO outbox_events (project_id, event_type, payload) VALUES (:p, 'index.entry', :d)")
            .bind("p", projectId).bind("d", JsonCodec.write(mapOf("entryId" to entryId.toString()))).fetch().rowsUpdated().awaitSingle()
    }

    override suspend fun counts(projectId: UUID): Map<String, Long> {
        val sql = """SELECT
            (SELECT count(*) FROM content_types WHERE project_id = :p) AS content_types,
            (SELECT count(*) FROM entries WHERE project_id = :p AND legacy_ref IS NOT NULL AND deleted_at IS NULL) AS entries,
            (SELECT count(*) FROM api_keys WHERE project_id = :p) AS api_keys,
            (SELECT count(*) FROM webhooks WHERE project_id = :p AND legacy_id IS NOT NULL) AS webhooks,
            (SELECT count(*) FROM assets WHERE project_id = :p AND legacy_id IS NOT NULL AND status = 'READY') AS media"""
        return db.sql(sql).bind("p", projectId).map { r, _ ->
            linkedMapOf("contentTypes" to "content_types", "entries" to "entries", "apiKeys" to "api_keys", "webhooks" to "webhooks", "media" to "media")
                .mapValues { (_, c) -> (r.get(c) as Number).toLong() }
        }.one().awaitSingle()
    }
}
