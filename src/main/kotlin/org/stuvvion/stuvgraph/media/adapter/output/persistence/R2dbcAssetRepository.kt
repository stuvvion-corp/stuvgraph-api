package org.stuvvion.stuvgraph.media.adapter.output.persistence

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
import org.stuvvion.stuvgraph.content.application.port.Page
import org.stuvvion.stuvgraph.media.application.AssetRepository
import org.stuvvion.stuvgraph.media.application.NewAsset
import org.stuvvion.stuvgraph.media.domain.Asset
import org.stuvvion.stuvgraph.media.domain.AssetStatus
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import tools.jackson.core.type.TypeReference

class R2dbcAssetRepository(private val db: DatabaseClient) : AssetRepository {
    private val altType = object : TypeReference<Map<String, String>>() {}
    private val cols = "id, project_id, status, file_name, mime_type, size_bytes, storage_key, folder, title, alt, created_by, created_at, updated_at"

    private fun map(r: Row) = Asset(
        id = r.get("id", UUID::class.java)!!,
        projectId = r.get("project_id", UUID::class.java)!!,
        status = AssetStatus.valueOf(r.get("status", String::class.java)!!),
        fileName = r.get("file_name", String::class.java)!!,
        mimeType = r.get("mime_type", String::class.java)!!,
        size = r.get("size_bytes", java.lang.Long::class.java)!!.toLong(),
        storageKey = r.get("storage_key", String::class.java)!!,
        folder = r.get("folder", String::class.java)!!,
        title = r.get("title", String::class.java),
        alt = JsonCodec.read(r.get("alt", Json::class.java), altType).orEmpty(),
        createdBy = r.get("created_by", String::class.java)!!,
        createdAt = r.get("created_at", OffsetDateTime::class.java)!!.toInstant(),
        updatedAt = r.get("updated_at", OffsetDateTime::class.java)!!.toInstant(),
    )

    override suspend fun insert(projectId: UUID, asset: NewAsset): Asset {
        val spec = db.sql(
            """INSERT INTO assets (id, project_id, file_name, mime_type, size_bytes, storage_key, folder, title, created_by)
               VALUES (:id, :p, :n, :m, :s, :k, :f, :t, :c) RETURNING $cols""",
        ).bind("id", asset.id).bind("p", projectId).bind("n", asset.fileName).bind("m", asset.mimeType).bind("s", asset.size)
            .bind("k", asset.storageKey).bind("f", asset.folder).bind("c", asset.createdBy)
        return (if (asset.title == null) spec.bindNull("t", String::class.java) else spec.bind("t", asset.title)).map { r, _ -> map(r) }.one().awaitSingle()
    }

    override suspend fun find(projectId: UUID, id: UUID): Asset? =
        db.sql("SELECT $cols FROM assets WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun findReady(id: UUID): Asset? =
        db.sql("SELECT $cols FROM assets WHERE id = :id AND status = 'READY'").bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun findReadyByLegacyId(legacyId: Long): Asset? =
        db.sql("SELECT $cols FROM assets WHERE legacy_id = :l AND status = 'READY' LIMIT 2").bind("l", legacyId).map { r, _ -> map(r) }.all().collectList().awaitSingle().singleOrNull()

    override suspend fun markReady(projectId: UUID, id: UUID, size: Long): Asset? =
        db.sql("UPDATE assets SET status = 'READY', size_bytes = :s, updated_at = now() WHERE project_id = :p AND id = :id RETURNING $cols")
            .bind("s", size).bind("p", projectId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun update(projectId: UUID, id: UUID, folder: String, title: String?, alt: Map<String, String>): Asset? {
        val spec = db.sql("UPDATE assets SET folder = :f, title = :t, alt = :a, updated_at = now() WHERE project_id = :p AND id = :id RETURNING $cols")
            .bind("f", folder).bind("a", JsonCodec.write(alt)).bind("p", projectId).bind("id", id)
        return (if (title == null) spec.bindNull("t", String::class.java) else spec.bind("t", title)).map { r, _ -> map(r) }.one().awaitSingleOrNull()
    }

    override suspend fun delete(projectId: UUID, id: UUID): Boolean =
        db.sql("DELETE FROM assets WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() > 0

    override suspend fun list(projectId: UUID, folder: String?, search: String?, page: Int, size: Int): Page<Asset> {
        val where = buildString {
            append("project_id = :p AND status = 'READY'")
            if (folder != null) append(" AND folder = :f")
            if (search != null) append(" AND (file_name ILIKE :q OR title ILIKE :q)")
        }
        fun <T : DatabaseClient.GenericExecuteSpec> T.args(): DatabaseClient.GenericExecuteSpec {
            var s: DatabaseClient.GenericExecuteSpec = bind("p", projectId)
            if (folder != null) s = s.bind("f", folder)
            if (search != null) s = s.bind("q", "%" + search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
            return s
        }
        val total = db.sql("SELECT count(*) AS c FROM assets WHERE $where").args().map { r, _ -> r.get("c", java.lang.Long::class.java)!!.toLong() }.one().awaitSingle()
        val items = db.sql("SELECT $cols FROM assets WHERE $where ORDER BY created_at DESC LIMIT :l OFFSET :o").args()
            .bind("l", size).bind("o", (page - 1) * size).map { r, _ -> map(r) }.all().collectList().awaitSingle()
        return Page(items, total, page, size)
    }

    override suspend fun folders(projectId: UUID): List<String> =
        db.sql("SELECT DISTINCT folder FROM assets WHERE project_id = :p AND status = 'READY' ORDER BY folder").bind("p", projectId)
            .map { r, _ -> r.get("folder", String::class.java)!! }.all().collectList().awaitSingle()

    override suspend fun stalePending(olderThan: Instant, limit: Int): List<Asset> =
        db.sql("SELECT $cols FROM assets WHERE status = 'PENDING' AND created_at < :t ORDER BY created_at LIMIT :l")
            .bind("t", OffsetDateTime.ofInstant(olderThan, ZoneOffset.UTC)).bind("l", limit).map { r, _ -> map(r) }.all().collectList().awaitSingle()
}
