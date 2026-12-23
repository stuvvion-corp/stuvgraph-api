package org.stuvvion.stuvgraph.content.adapter.output.persistence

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
import org.stuvvion.stuvgraph.content.application.port.ContentTypeRepository
import org.stuvvion.stuvgraph.content.application.port.EntryQuery
import org.stuvvion.stuvgraph.content.application.port.EntryRepository
import org.stuvvion.stuvgraph.content.application.port.NewEntry
import org.stuvvion.stuvgraph.content.application.port.Page
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.EntryVersion
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.LocalizedData
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import tools.jackson.core.type.TypeReference

private val FIELDS = object : TypeReference<List<FieldDefinition>>() {}
private val DATA = object : TypeReference<Map<String, Map<String, Any?>>>() {}
private val MAP = object : TypeReference<Map<String, Any?>>() {}

private fun ts(i: Instant?): OffsetDateTime? = i?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) }
private fun Row.instant(c: String): Instant? = get(c, OffsetDateTime::class.java)?.toInstant()

/** Bind que admite null con su tipo (R2DBC exige el tipo de un null). */
private fun DatabaseClient.GenericExecuteSpec.bindN(name: String, value: Any?, type: Class<*>) =
    if (value == null) bindNull(name, type) else bind(name, value)

class R2dbcContentTypeRepository(private val db: DatabaseClient) : ContentTypeRepository {
    private val select = "SELECT id, project_id, api_id, name, description, kind, fields, is_active, created_at, updated_at, meta, sort_order, public_read FROM content_types"

    private fun map(r: Row) = ContentType(
        id = r.get("id", UUID::class.java)!!,
        projectId = r.get("project_id", UUID::class.java)!!,
        apiId = r.get("api_id", String::class.java)!!,
        name = r.get("name", String::class.java)!!,
        description = r.get("description", String::class.java),
        kind = ContentKind.valueOf(r.get("kind", String::class.java)!!),
        fields = JsonCodec.read(r.get("fields", Json::class.java), FIELDS).orEmpty(),
        active = r.get("is_active", java.lang.Boolean::class.java)?.booleanValue() ?: true,
        createdAt = r.instant("created_at")!!,
        updatedAt = r.instant("updated_at")!!,
        meta = JsonCodec.read(r.get("meta", Json::class.java), MAP).orEmpty(),
        sortOrder = r.get("sort_order", Integer::class.java)?.toInt() ?: 0,
        publicRead = r.get("public_read", java.lang.Boolean::class.java)?.booleanValue() ?: false,
    )

    override suspend fun list(projectId: UUID) =
        db.sql("$select WHERE project_id = :p ORDER BY sort_order, name").bind("p", projectId).map { r, _ -> map(r) }.all().collectList().awaitSingle()

    override suspend fun findByApiId(projectId: UUID, apiId: String) =
        db.sql("$select WHERE project_id = :p AND api_id = :a").bind("p", projectId).bind("a", apiId).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun findById(projectId: UUID, id: UUID) =
        db.sql("$select WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun insert(projectId: UUID, apiId: String, name: String, description: String?, kind: ContentKind, fields: List<FieldDefinition>, meta: Map<String, Any?>, sortOrder: Int): ContentType =
        db.sql("INSERT INTO content_types (project_id, api_id, name, description, kind, fields, meta, sort_order) VALUES (:p, :a, :n, :d, :k, :f, :m, :o) RETURNING *")
            .bind("p", projectId).bind("a", apiId).bind("n", name).bindN("d", description, String::class.java)
            .bind("k", kind.name).bind("f", JsonCodec.write(fields)).bind("m", JsonCodec.write(meta)).bind("o", sortOrder)
            .map { r, _ -> map(r) }.one().awaitSingle()

    override suspend fun updateSettings(projectId: UUID, id: UUID, meta: Map<String, Any?>, active: Boolean, sortOrder: Int, publicRead: Boolean): ContentType =
        db.sql("UPDATE content_types SET meta = :m, is_active = :a, sort_order = :o, public_read = :pr, updated_at = now() WHERE project_id = :p AND id = :id RETURNING *")
            .bind("m", JsonCodec.write(meta)).bind("a", active).bind("o", sortOrder).bind("pr", publicRead).bind("p", projectId).bind("id", id)
            .map { r, _ -> map(r) }.one().awaitSingle()

    override suspend fun delete(projectId: UUID, id: UUID): Boolean =
        db.sql("DELETE FROM content_types WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id)
            .fetch().awaitRowsUpdated() > 0

    override suspend fun countEntries(projectId: UUID, id: UUID): Long =
        db.sql("SELECT count(*) AS n FROM entries WHERE project_id = :p AND content_type_id = :id AND deleted_at IS NULL")
            .bind("p", projectId).bind("id", id).map { r, _ -> r.get("n", java.lang.Long::class.java)!!.toLong() }.one().awaitSingle()

    override suspend fun updateFields(projectId: UUID, id: UUID, name: String, description: String?, fields: List<FieldDefinition>): ContentType =
        db.sql("UPDATE content_types SET name = :n, description = :d, fields = :f, updated_at = now() WHERE project_id = :p AND id = :id RETURNING *")
            .bind("n", name).bindN("d", description, String::class.java).bind("f", JsonCodec.write(fields))
            .bind("p", projectId).bind("id", id)
            .map { r, _ -> map(r) }.one().awaitSingle()
}

class R2dbcEntryRepository(private val db: DatabaseClient) : EntryRepository {
    private val columns = "e.id, e.project_id, e.content_type_id, t.api_id, e.slug, e.status, e.data, e.seo, e.version, e.publish_at, e.published_at, e.created_by, e.updated_by, e.created_at, e.updated_at, e.live_version"
    private val from = "FROM entries e JOIN content_types t ON t.id = e.content_type_id"

    private fun map(r: Row) = Entry(
        id = r.get("id", UUID::class.java)!!,
        projectId = r.get("project_id", UUID::class.java)!!,
        contentTypeId = r.get("content_type_id", UUID::class.java)!!,
        contentTypeApiId = r.get("api_id", String::class.java)!!,
        slug = r.get("slug", String::class.java),
        status = EntryStatus.valueOf(r.get("status", String::class.java)!!),
        data = JsonCodec.read(r.get("data", Json::class.java), DATA).orEmpty(),
        seo = JsonCodec.read(r.get("seo", Json::class.java), MAP),
        version = r.get("version", Integer::class.java)!!.toInt(),
        publishAt = r.instant("publish_at"),
        publishedAt = r.instant("published_at"),
        createdBy = r.get("created_by", String::class.java),
        updatedBy = r.get("updated_by", String::class.java),
        createdAt = r.instant("created_at")!!,
        updatedAt = r.instant("updated_at")!!,
        liveVersion = r.get("live_version", Integer::class.java)?.toInt(),
    )

    override suspend fun find(projectId: UUID, id: UUID) =
        db.sql("SELECT $columns $from WHERE e.project_id = :p AND e.id = :id AND e.deleted_at IS NULL")
            .bind("p", projectId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun findBySlug(projectId: UUID, contentTypeId: UUID, slug: String) =
        db.sql("SELECT $columns $from WHERE e.project_id = :p AND e.content_type_id = :t AND e.slug = :s AND e.deleted_at IS NULL")
            .bind("p", projectId).bind("t", contentTypeId).bind("s", slug).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun findMany(projectId: UUID, ids: Collection<UUID>): List<Entry> {
        if (ids.isEmpty()) return emptyList()
        return db.sql("SELECT $columns $from WHERE e.project_id = :p AND e.id = ANY(:ids) AND e.deleted_at IS NULL")
            .bind("p", projectId).bind("ids", ids.toTypedArray()).map { r, _ -> map(r) }.all().collectList().awaitSingle()
    }

    override suspend fun search(projectId: UUID, query: EntryQuery): Page<Entry> {
        val where = StringBuilder("e.project_id = :p AND e.content_type_id = :t AND e.deleted_at IS NULL")
        if (query.statuses != null) where.append(if (query.alsoEntryId == null) " AND e.status = ANY(:st)" else " AND (e.status = ANY(:st) OR e.id = :also)")
        if (query.slug != null) where.append(" AND e.slug = :slug")
        if (query.search != null) where.append(
            if (!query.liveOnly) " AND to_tsvector('simple', e.data::text) @@ plainto_tsquery('simple', :q)"
            else """ AND ((e.live_version IS NULL AND to_tsvector('simple', e.data::text) @@ plainto_tsquery('simple', :q))
                 OR (e.live_version IS NOT NULL AND EXISTS (SELECT 1 FROM entry_versions v WHERE v.entry_id = e.id AND v.version = e.live_version
                     AND to_tsvector('simple', v.data::text) @@ plainto_tsquery('simple', :q))))""",
        )
        val order = when (query.sort) {
            "updatedAt" -> "e.updated_at ASC"; "createdAt" -> "e.created_at ASC"; "-createdAt" -> "e.created_at DESC"
            "publishedAt" -> "e.published_at ASC NULLS LAST"; "-publishedAt" -> "e.published_at DESC NULLS LAST"
            "slug" -> "e.slug ASC"; "-slug" -> "e.slug DESC"
            else -> "e.updated_at DESC"
        }
        fun DatabaseClient.GenericExecuteSpec.binds(): DatabaseClient.GenericExecuteSpec {
            var s = bind("p", projectId).bind("t", query.contentTypeId)
            if (query.statuses != null) s = s.bind("st", query.statuses.map { it.name }.toTypedArray())
            if (query.statuses != null && query.alsoEntryId != null) s = s.bind("also", query.alsoEntryId)
            if (query.slug != null) s = s.bind("slug", query.slug)
            if (query.search != null) s = s.bind("q", query.search)
            return s
        }
        val total = db.sql("SELECT count(*) AS c $from WHERE $where").binds().map { r, _ -> r.get("c", java.lang.Long::class.java)!!.toLong() }.one().awaitSingle()
        val items = db.sql("SELECT $columns $from WHERE $where ORDER BY $order, e.id LIMIT :lim OFFSET :off").binds()
            .bind("lim", query.size).bind("off", (query.page - 1).toLong() * query.size)
            .map { r, _ -> map(r) }.all().collectList().awaitSingle()
        return Page(items, total, query.page, query.size)
    }

    override suspend fun insert(projectId: UUID, entry: NewEntry): Entry {
        val id = db.sql(
            """INSERT INTO entries (project_id, content_type_id, slug, status, data, seo, created_by, updated_by)
               VALUES (:p, :t, :s, :st, :d, :seo, :a, :a) RETURNING id""",
        ).bind("p", projectId).bind("t", entry.contentTypeId).bindN("s", entry.slug, String::class.java)
            .bind("st", entry.status.name).bind("d", JsonCodec.write(entry.data)).bindN("seo", entry.seo?.let(JsonCodec::write), Json::class.java)
            .bind("a", entry.actor).map { r, _ -> r.get("id", UUID::class.java)!! }.one().awaitSingle()
        return find(projectId, id)!!
    }

    override suspend fun update(
        projectId: UUID, id: UUID, expectedVersion: Int, slug: String?, status: EntryStatus, data: LocalizedData,
        seo: Map<String, Any?>?, publishAt: Instant?, publishedAt: Instant?, actor: String, liveVersion: Int?,
    ): Entry? {
        val n = db.sql(
            """UPDATE entries SET slug = :s, status = :st, data = :d, seo = :seo, publish_at = :pa, published_at = :pub, live_version = :lv,
                      updated_by = :a, updated_at = now(), version = version + 1
               WHERE project_id = :p AND id = :id AND version = :v AND deleted_at IS NULL""",
        ).bindN("s", slug, String::class.java).bind("st", status.name).bind("d", JsonCodec.write(data))
            .bindN("seo", seo?.let(JsonCodec::write), Json::class.java)
            .bindN("pa", ts(publishAt), OffsetDateTime::class.java).bindN("pub", ts(publishedAt), OffsetDateTime::class.java)
            .bindN("lv", liveVersion, Integer::class.java)
            .bind("a", actor).bind("p", projectId).bind("id", id).bind("v", expectedVersion)
            .fetch().awaitRowsUpdated()
        return if (n == 1L) find(projectId, id) else null
    }

    override suspend fun softDelete(projectId: UUID, id: UUID): Boolean =
        db.sql("UPDATE entries SET deleted_at = now(), slug = NULL WHERE project_id = :p AND id = :id AND deleted_at IS NULL")
            .bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() == 1L

    override suspend fun snapshot(entry: Entry) {
        db.sql(
            """INSERT INTO entry_versions (entry_id, project_id, version, status, data, seo, author)
               VALUES (:e, :p, :v, :st, :d, :seo, :a) ON CONFLICT (entry_id, version) DO NOTHING""",
        ).bind("e", entry.id).bind("p", entry.projectId).bind("v", entry.version).bind("st", entry.status.name)
            .bind("d", JsonCodec.write(entry.data)).bindN("seo", entry.seo?.let(JsonCodec::write), Json::class.java)
            .bindN("a", entry.updatedBy, String::class.java).fetch().awaitRowsUpdated()
    }

    private fun mapVersion(r: Row) = EntryVersion(
        version = r.get("version", Integer::class.java)!!.toInt(),
        status = EntryStatus.valueOf(r.get("status", String::class.java)!!),
        data = JsonCodec.read(r.get("data", Json::class.java), DATA).orEmpty(),
        seo = JsonCodec.read(r.get("seo", Json::class.java), MAP),
        author = r.get("author", String::class.java),
        createdAt = r.instant("created_at")!!,
    )

    override suspend fun versions(projectId: UUID, id: UUID): List<EntryVersion> =
        db.sql("SELECT version, status, data, seo, author, created_at FROM entry_versions WHERE project_id = :p AND entry_id = :e ORDER BY version DESC LIMIT 100")
            .bind("p", projectId).bind("e", id).map { r, _ -> mapVersion(r) }.all().collectList().awaitSingle()

    override suspend fun version(projectId: UUID, id: UUID, version: Int): EntryVersion? =
        db.sql("SELECT version, status, data, seo, author, created_at FROM entry_versions WHERE project_id = :p AND entry_id = :e AND version = :v")
            .bind("p", projectId).bind("e", id).bind("v", version).map { r, _ -> mapVersion(r) }.one().awaitSingleOrNull()

    override suspend fun versionsOf(projectId: UUID, wanted: Map<UUID, Int>): Map<UUID, EntryVersion> {
        if (wanted.isEmpty()) return emptyMap()
        val (ids, versions) = wanted.entries.toList().let { w -> w.map { it.key }.toTypedArray() to w.map { it.value }.toTypedArray() }
        return db.sql(
            """SELECT v.entry_id, v.version, v.status, v.data, v.seo, v.author, v.created_at FROM entry_versions v
               JOIN unnest(:ids::uuid[], :vs::int[]) AS w(id, version) ON w.id = v.entry_id AND w.version = v.version WHERE v.project_id = :p""",
        ).bind("ids", ids).bind("vs", versions).bind("p", projectId)
            .map { r, _ -> r.get("entry_id", UUID::class.java)!! to mapVersion(r) }.all().collectList().awaitSingle().toMap()
    }

    override suspend fun replaceReferences(projectId: UUID, entryId: UUID, refs: Map<String, List<UUID>>) {
        db.sql("DELETE FROM entry_references WHERE project_id = :p AND from_entry_id = :e").bind("p", projectId).bind("e", entryId).fetch().awaitRowsUpdated()
        for ((field, ids) in refs) ids.distinct().forEachIndexed { i, to ->
            db.sql("INSERT INTO entry_references (project_id, from_entry_id, field, to_entry_id, position) VALUES (:p, :e, :f, :t, :i) ON CONFLICT DO NOTHING")
                .bind("p", projectId).bind("e", entryId).bind("f", field).bind("t", to).bind("i", i).fetch().awaitRowsUpdated()
        }
    }

    override suspend fun countExisting(projectId: UUID, ids: Collection<UUID>, contentTypeIds: Collection<UUID>): Int {
        if (ids.isEmpty() || contentTypeIds.isEmpty()) return 0
        return db.sql("SELECT count(*) AS c FROM entries WHERE project_id = :p AND id = ANY(:ids) AND content_type_id = ANY(:t) AND deleted_at IS NULL")
            .bind("p", projectId).bind("ids", ids.toTypedArray()).bind("t", contentTypeIds.toTypedArray())
            .map { r, _ -> r.get("c", java.lang.Long::class.java)!!.toInt() }.one().awaitSingle()
    }

    override suspend fun dueScheduled(now: Instant, limit: Int): List<Entry> =
        db.sql("SELECT $columns $from WHERE (e.status = 'SCHEDULED' OR (e.status = 'PUBLISHED' AND e.live_version IS NOT NULL)) AND e.publish_at <= :now AND e.deleted_at IS NULL ORDER BY e.publish_at LIMIT :l")
            .bind("now", ts(now)!!).bind("l", limit).map { r, _ -> map(r) }.all().collectList().awaitSingle()
}
