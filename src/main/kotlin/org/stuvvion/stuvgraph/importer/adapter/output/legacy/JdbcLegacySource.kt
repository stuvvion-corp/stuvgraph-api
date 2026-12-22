package org.stuvvion.stuvgraph.importer.adapter.output.legacy

import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stuvvion.stuvgraph.importer.application.LegacySource
import org.stuvvion.stuvgraph.importer.domain.LegacyApiKey
import org.stuvvion.stuvgraph.importer.domain.LegacyCategory
import org.stuvvion.stuvgraph.importer.domain.LegacyCptEntry
import org.stuvvion.stuvgraph.importer.domain.LegacyDocument
import org.stuvvion.stuvgraph.importer.domain.LegacyField
import org.stuvvion.stuvgraph.importer.domain.LegacyGroup
import org.stuvvion.stuvgraph.importer.domain.LegacyJson
import org.stuvvion.stuvgraph.importer.domain.LegacyLegal
import org.stuvvion.stuvgraph.importer.domain.LegacyMedia
import org.stuvvion.stuvgraph.importer.domain.LegacySection
import org.stuvvion.stuvgraph.importer.domain.LegacySetting
import org.stuvvion.stuvgraph.importer.domain.LegacySnapshot
import org.stuvvion.stuvgraph.importer.domain.LegacyTeam
import org.stuvvion.stuvgraph.importer.domain.LegacyValue
import org.stuvvion.stuvgraph.importer.domain.LegacyWebhook

/**
 * Lee la base Laravel con JDBC en una transacción de solo lectura (instantánea coherente, `REPEATABLE READ`).
 * Tolera tablas o columnas ausentes (versiones antiguas del esquema). Las marcas de tiempo Laravel no tienen zona: se leen como UTC.
 */
class JdbcLegacySource(private val url: String, private val user: String, private val password: String) : LegacySource {

    override suspend fun snapshot(): LegacySnapshot = withContext(Dispatchers.IO) {
        DriverManager.getConnection(url, user, password).use { c ->
            c.isReadOnly = true
            c.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            c.autoCommit = false
            try { read(c) } finally { c.rollback() }
        }
    }

    private fun read(c: Connection): LegacySnapshot {
        val tables = c.metaData.getTables(null, null, "%", arrayOf("TABLE")).use { rs -> buildSet { while (rs.next()) add(rs.getString("TABLE_NAME")) } }
        fun rows(table: String, where: String = ""): List<Map<String, Any?>> {
            if (table !in tables) return emptyList()
            return c.createStatement().use { st ->
                st.executeQuery("SELECT * FROM \"$table\" $where").use { rs ->
                    val md = rs.metaData
                    buildList { while (rs.next()) add((1..md.columnCount).associate { md.getColumnName(it) to rs.getObject(it) }) }
                }
            }
        }
        fun softDeleted(table: String) = if (hasColumn(c, table, "deleted_at")) "WHERE deleted_at IS NULL" else ""

        val teamRows = rows("teams", softDeleted("teams")).sortedBy { long(it["id"]) }
        val fallbackTeam = teamRows.firstOrNull()?.let { long(it["id"]) } ?: 0L
        fun team(r: Map<String, Any?>) = (r["team_id"] as? Number)?.toLong() ?: fallbackTeam

        val settingRows = rows("settings")
        val settings = settingRows.filter { it["group"] == "localization" }.groupBy { team(it) }
        val teams = teamRows.map { r ->
            val id = long(r["id"])
            val s = settings[id].orEmpty().associate { (it["key"] as String) to json(it["value"]) }
            val default = (s["default_locale"] as? String)?.takeIf { it.isNotBlank() } ?: "en"
            val locales = ((s["locales"] ?: s["active_locales"]) as? List<*>)?.filterIsInstance<String>()?.filter { it.isNotBlank() }.orEmpty()
            LegacyTeam(id, str(r["name"]), str(r["slug"]), (r["management_organization_id"] as? Any)?.let { UUID.fromString(it.toString()) }, default, (listOf(default) + locales).distinct())
        }

        val groups = rows("cpts", softDeleted("cpts")).map { r ->
            LegacyGroup(long(r["id"]), team(r), str(r["title"]), str(r["slug"]), r["description"] as String?, bool(r["is_active"], true), int(r["order"]), bool(r["is_standalone"], false),
                (r["content_type"] as? String)?.takeIf { it in setOf("post", "page", "any") } ?: "any", r["standalone_label"] as String?, r["standalone_icon"] as String?)
        }
        val fields = rows("cpt_definitions").map { r ->
            LegacyField(long(r["id"]), long(r["cpt_id"]), str(r["label"]), str(r["name"]), str(r["type"]), bool(r["required"], false),
                bool(r["translatable"], false), int(r["order"]), (r["parent_id"] as? Number)?.toLong(), r["instructions"] as String?,
                json(r["options"]), json(r["settings"]), r["default_value"]?.toString())
        }
        val sections = rows("content_sections").map { r ->
            LegacySection(long(r["id"]), long(r["cpt_id"]), owner(str(r["sectionable_type"]), long(r["sectionable_id"])), int(r["order"]), (r["cpt_entry_id"] as? Number)?.toLong())
        }
        val values = rows("content_section_values").map { r ->
            LegacyValue(long(r["content_section_id"]), long(r["cpt_definition_id"]), int(r["row_index"]), r["locale"] as String?, r["value"]?.toString())
        }
        val documents = listOf("posts", "pages").flatMap { t ->
            rows(t, softDeleted(t)).map { r ->
                LegacyDocument(t, long(r["id"]), team(r), translations(r["title"]), translations(r["content"]), r["slug"] as String?, (r["status"] as String?) ?: "draft",
                    time(r["published_at"]), json(r["seo"]) as? Map<String, Any?>, time(r["created_at"]), time(r["updated_at"]))
            }
        }
        val cptEntries = rows("cpt_entries", softDeleted("cpt_entries")).map { r ->
            LegacyCptEntry(long(r["id"]), team(r), long(r["cpt_id"]), str(r["title"]), r["slug"] as String?, (r["status"] as String?) ?: "draft", time(r["created_at"]), time(r["updated_at"]))
        }
        val legals = rows("legals").map { r ->
            LegacyLegal(long(r["id"]), team(r), str(r["title"]), r["slug"] as String?, r["content"] as String?, bool(r["is_enabled"], false), time(r["created_at"]), time(r["updated_at"]))
        }
        val categories = rows("categories").map { r ->
            @Suppress("UNCHECKED_CAST")
            LegacyCategory(long(r["id"]), team(r), str(r["name"]), r["slug"] as String?, r["description"] as String?, int(r["position"]), bool(r["is_enabled"], false),
                (r["parent_id"] as? Number)?.toLong(), json(r["metadata"]) as? Map<String, Any?>, time(r["created_at"]), time(r["updated_at"]))
        }
        val apiKeys = rows("api_keys").filter { it["team_id"] != null || teamRows.size == 1 }.map { r ->
            LegacyApiKey(long(r["id"]), team(r), str(r["name"]), (r["environment"] as String?) ?: "live", str(r["key_prefix"]), str(r["token"]),
                (json(r["abilities"]) as? List<*>)?.filterIsInstance<String>() ?: listOf("*"), time(r["expires_at"]), time(r["last_used_at"]))
        }
        val webhooks = rows("webhooks").map { r ->
            LegacyWebhook(long(r["id"]), team(r), str(r["name"]), (r["environment"] as String?) ?: "live", str(r["url"]),
                (json(r["events"]) as? List<*>)?.filterIsInstance<String>().orEmpty(), r["secret"] as String?, bool(r["is_active"], true))
        }
        val folders = rows("media_folders", softDeleted("media_folders")).associateBy { long(it["id"]) }
        fun folderPath(id: Long?): String {
            val parts = mutableListOf<String>(); var cur = id; var guard = 0
            while (cur != null && guard++ < 16) { val f = folders[cur] ?: break; parts += ((f["slug"] ?: f["name"]) as String); cur = (f["parent_id"] as? Number)?.toLong() }
            return "/" + parts.reversed().joinToString("/")
        }
        val media = rows("media").map { r ->
            val props = json(r["custom_properties"]) as? Map<*, *>
            LegacyMedia(long(r["id"]), team(r), str(r["file_name"]), r["name"] as String?, r["mime_type"] as String?, long(r["size"]), str(r["disk"]),
                folderPath((r["folder_id"] as? Number)?.toLong()), (props?.get("alt") ?: props?.get("alt_text"))?.toString(), time(r["created_at"]))
        }
        val allSettings = settingRows.map { LegacySetting(team(it), str(it["group"]), str(it["key"]), json(it["value"])) }
        return LegacySnapshot(teams, groups, fields, sections, values, documents, cptEntries, legals, categories, apiKeys, webhooks, media, allSettings)
    }

    private fun hasColumn(c: Connection, table: String, column: String) =
        c.metaData.getColumns(null, null, table, column).use { it.next() }

    private fun owner(type: String, id: Long): String = when (type.substringAfterLast('\\')) {
        "Post" -> "posts:$id"; "Page" -> "pages:$id"; "CptEntry" -> "cpt_entries:$id"
        else -> "${type.lowercase()}:$id"
    }

    private fun long(v: Any?): Long = (v as? Number)?.toLong() ?: v?.toString()?.toLongOrNull() ?: 0L
    private fun int(v: Any?): Int = (v as? Number)?.toInt() ?: v?.toString()?.toIntOrNull() ?: 0
    private fun str(v: Any?): String = v?.toString().orEmpty()
    private fun bool(v: Any?, default: Boolean): Boolean = when (v) {
        null -> default; is Boolean -> v; is Number -> v.toInt() != 0
        else -> v.toString().let { it == "1" || it.equals("true", true) || it == "t" }
    }
    private fun time(v: Any?): Instant? = when (v) {
        null -> null
        is Timestamp -> v.toLocalDateTime().toInstant(java.time.ZoneOffset.UTC)
        is java.time.OffsetDateTime -> v.toInstant()
        is java.time.LocalDateTime -> v.toInstant(java.time.ZoneOffset.UTC)
        else -> runCatching { Instant.parse(v.toString()) }.getOrNull()
    }
    /** Columnas json/jsonb llegan como PGobject o texto. */
    private fun json(v: Any?): Any? {
        val text = v?.toString()?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { LegacyJson.parse(text) }.getOrElse { text }
    }
    /** spatie/translatable: `{"es": "...", "en": "..."}`; texto plano = idioma por defecto (clave vacía). */
    private fun translations(v: Any?): Map<String, String> = when (val j = json(v)) {
        null -> emptyMap()
        is Map<*, *> -> j.entries.mapNotNull { (k, x) -> (x as? String)?.let { k.toString() to it } }.toMap()
        else -> mapOf("" to j.toString())
    }
}
