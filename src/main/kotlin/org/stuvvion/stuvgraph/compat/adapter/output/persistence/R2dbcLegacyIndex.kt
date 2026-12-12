package org.stuvvion.stuvgraph.compat.adapter.output.persistence

import io.r2dbc.postgresql.codec.Json
import java.util.UUID
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.stuvvion.stuvgraph.compat.application.LegacyAsset
import org.stuvvion.stuvgraph.compat.application.LegacyFieldInfo
import org.stuvvion.stuvgraph.compat.application.LegacyIndex
import org.stuvvion.stuvgraph.compat.application.LegacyTypeInfo
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import tools.jackson.core.type.TypeReference

class R2dbcLegacyIndex(private val db: DatabaseClient) : LegacyIndex {
    private val map = object : TypeReference<Map<String, Any?>>() {}

    override suspend fun types(projectId: UUID): Map<String, LegacyTypeInfo> =
        db.sql("SELECT api_id, legacy FROM content_types WHERE project_id = :p AND legacy IS NOT NULL").bind("p", projectId)
            .map { r, _ -> r.get("api_id", String::class.java)!! to JsonCodec.read(r.get("legacy", Json::class.java), map).orEmpty() }
            .all().asFlow().toList().associate { (api, l) ->
                val fields = (l["fields"] as? Map<*, *>).orEmpty().entries.associate { (k, v) ->
                    val f = v as? Map<*, *> ?: emptyMap<String, Any?>()
                    k.toString() to LegacyFieldInfo(f["name"]?.toString() ?: k.toString(), f["type"]?.toString() ?: "text", f["item"]?.toString())
                }
                api to LegacyTypeInfo(api, (l["cptId"] as? Number)?.toLong(), l["slug"] as? String, l["title"] as? String, l["entries"] == true, fields)
            }

    override suspend fun idsByRefs(projectId: UUID, refs: Collection<String>): Map<String, UUID> {
        if (refs.isEmpty()) return emptyMap()
        return db.sql("SELECT legacy_ref, id FROM entries WHERE project_id = :p AND legacy_ref = ANY(:r) AND deleted_at IS NULL")
            .bind("p", projectId).bind("r", refs.toTypedArray())
            .map { r, _ -> r.get("legacy_ref", String::class.java)!! to r.get("id", UUID::class.java)!! }.all().asFlow().toList().toMap()
    }

    override suspend fun refsByIds(projectId: UUID, ids: Collection<UUID>): Map<UUID, String> {
        if (ids.isEmpty()) return emptyMap()
        return db.sql("SELECT id, legacy_ref FROM entries WHERE project_id = :p AND id = ANY(:i) AND legacy_ref IS NOT NULL")
            .bind("p", projectId).bind("i", ids.toTypedArray())
            .map { r, _ -> r.get("id", UUID::class.java)!! to r.get("legacy_ref", String::class.java)!! }.all().asFlow().toList().toMap()
    }

    override suspend fun assetsByLegacyIds(projectId: UUID, ids: Collection<Long>): Map<Long, LegacyAsset> {
        if (ids.isEmpty()) return emptyMap()
        return db.sql("SELECT legacy_id, id, file_name FROM assets WHERE project_id = :p AND legacy_id = ANY(:l) AND status = 'READY'")
            .bind("p", projectId).bind("l", ids.toTypedArray())
            .map { r, _ -> (r.get("legacy_id") as Number).toLong() to LegacyAsset(r.get("id", UUID::class.java)!!, r.get("file_name", String::class.java)!!) }
            .all().asFlow().toList().toMap()
    }
}
