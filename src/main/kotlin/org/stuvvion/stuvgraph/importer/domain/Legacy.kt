package org.stuvvion.stuvgraph.importer.domain

import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.studio.domain.SettingsPolicy

// ---- Filas del CMS Laravel (base `stuvgraph`), ya leídas y decodificadas -----------------------------------------

data class LegacyTeam(val id: Long, val name: String, val slug: String, val organizationId: UUID?, val defaultLocale: String, val locales: List<String>)

/** `cpts`: grupo de campos. Si es standalone (o tiene entradas) también es una colección. */
data class LegacyGroup(
    val id: Long, val teamId: Long, val title: String, val slug: String, val description: String?, val active: Boolean, val order: Int, val standalone: Boolean,
    val contentType: String = "any", val standaloneLabel: String? = null, val standaloneIcon: String? = null,
)

/** `cpt_definitions`. `parentId` != null → subcampo de un repetidor. */
data class LegacyField(
    val id: Long, val groupId: Long, val label: String, val name: String, val type: String,
    val required: Boolean, val translatable: Boolean, val order: Int, val parentId: Long?, val instructions: String?,
    val options: Any? = null, val settings: Any? = null, val defaultValue: String? = null,
)

/** `content_sections` (polimórfica: `ownerRef` = "posts:1", "pages:2", "cpt_entries:3"). */
data class LegacySection(val id: Long, val groupId: Long, val ownerRef: String, val order: Int, val linkedEntryId: Long?)

/** `content_section_values`. `locale` null = valor compartido (campo no traducible). */
data class LegacyValue(val sectionId: Long, val fieldId: Long, val rowIndex: Int, val locale: String?, val value: String?)

/** `posts` y `pages` (título y contenido traducibles con spatie/translatable). */
data class LegacyDocument(
    val table: String, val id: Long, val teamId: Long, val title: Map<String, String>, val content: Map<String, String>,
    val slug: String?, val status: String, val publishedAt: Instant?, val seo: Map<String, Any?>?, val createdAt: Instant?, val updatedAt: Instant?,
)

data class LegacyCptEntry(val id: Long, val teamId: Long, val groupId: Long, val title: String, val slug: String?, val status: String, val createdAt: Instant?, val updatedAt: Instant?)

data class LegacyLegal(val id: Long, val teamId: Long, val title: String, val slug: String?, val content: String?, val enabled: Boolean, val createdAt: Instant?, val updatedAt: Instant?)

data class LegacyCategory(
    val id: Long, val teamId: Long, val name: String, val slug: String?, val description: String?, val position: Int,
    val enabled: Boolean, val parentId: Long?, val metadata: Map<String, Any?>?, val createdAt: Instant?, val updatedAt: Instant?,
)

data class LegacyApiKey(val id: Long, val teamId: Long, val name: String, val environment: String, val prefix: String, val tokenHash: String, val abilities: List<String>, val expiresAt: Instant?, val lastUsedAt: Instant?)

data class LegacyWebhook(val id: Long, val teamId: Long, val name: String, val environment: String, val url: String, val events: List<String>, val secret: String?, val active: Boolean)

data class LegacyMedia(val id: Long, val teamId: Long, val fileName: String, val name: String?, val mimeType: String?, val size: Long, val disk: String, val folder: String, val alt: String?, val createdAt: Instant?)

/** Fila de `settings` ya decodificada (grupo, clave, valor). */
data class LegacySetting(val teamId: Long, val group: String, val key: String, val value: Any?)

data class LegacySnapshot(
    val teams: List<LegacyTeam>,
    val groups: List<LegacyGroup>,
    val fields: List<LegacyField>,
    val sections: List<LegacySection>,
    val values: List<LegacyValue>,
    val documents: List<LegacyDocument>,
    val cptEntries: List<LegacyCptEntry>,
    val legals: List<LegacyLegal>,
    val categories: List<LegacyCategory>,
    val apiKeys: List<LegacyApiKey>,
    val webhooks: List<LegacyWebhook>,
    val media: List<LegacyMedia>,
    val settings: List<LegacySetting> = emptyList(),
)

// ---- Resultado del mapeo -------------------------------------------------------------------------------------------

/** `legacy`: origen en el PHP (grupo, nombres y tipos originales) para la capa de compatibilidad. */
data class TypeDraft(
    val apiId: String, val name: String, val description: String?, val kind: ContentKind, val fields: List<FieldDefinition>,
    val active: Boolean = true, val order: Int = 0, val legacy: Map<String, Any?>? = null,
    /** Metadatos del editor del panel (grupo de campos, widget de cada campo). */
    val meta: Map<String, Any?> = emptyMap(),
)

data class EntryDraft(
    val legacyRef: String, val typeApiId: String, val slug: String?, val status: EntryStatus, val data: Map<String, Map<String, Any?>>,
    val seo: Map<String, Any?>?, val publishAt: Instant?, val publishedAt: Instant?, val createdAt: Instant?, val updatedAt: Instant?,
    /** Referencias a resolver tras crear todas las entradas: campo → legacyRef destino. */
    val pendingReferences: Map<String, String> = emptyMap(),
)

/**
 * Traducción del modelo Laravel al de StuvGraph 2. Puro y determinista: la misma entrada produce siempre lo mismo,
 * lo que hace la importación idempotente (se puede repetir hasta el corte).
 */
object LegacyMapping {
    /** `settings` del PHP → secciones del panel. Devuelve también lo que se omite (solo nombres, nunca valores). */
    fun settings(rows: List<LegacySetting>): Pair<Map<String, Map<String, Any?>>, List<String>> {
        val out = linkedMapOf<String, LinkedHashMap<String, Any?>>()
        val skipped = mutableListOf<String>()
        for (s in rows) {
            val section = if (s.group == "site") "general" else s.group
            if (section !in SettingsPolicy.SECTIONS || SettingsPolicy.isSecret(s.key)) { skipped += "${s.group}.${s.key}"; continue }
            val clean = withoutSecrets(s.value) ?: continue
            out.getOrPut(section) { linkedMapOf() }[s.key] = clean
        }
        return out to skipped
    }

    private fun withoutSecrets(v: Any?): Any? = when (v) {
        is Map<*, *> -> v.filterKeys { !SettingsPolicy.isSecret(it.toString()) }.mapValues { withoutSecrets(it.value) }
        is List<*> -> v.map(::withoutSecrets)
        else -> v
    }

    val RESERVED = setOf("post", "page", "legal", "category")
    private val API_ID = Regex("^[a-z][a-zA-Z0-9]{0,63}$")
    private val FIELD = Regex("^[a-z][a-zA-Z0-9_]{0,63}$")
    private val SLUG = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")

    /** "hero-banner" → "heroBanner"; siempre válido para `content_types.api_id`. */
    fun apiId(raw: String, suffix: String = ""): String {
        val words = raw.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
        var id = words.mapIndexed { i, w -> if (i == 0) w.lowercase() else w.lowercase().replaceFirstChar(Char::uppercaseChar) }.joinToString("")
        if (id.isEmpty() || !id[0].isLetter()) id = "t$id"
        id = (id + suffix).take(64)
        check(API_ID.matches(id)) { "invalid api id $id" }
        return id
    }

    fun pascal(raw: String) = apiId(raw).replaceFirstChar(Char::uppercaseChar)

    /** Nombre de campo válido (`^[a-z][a-zA-Z0-9_]*`), conservando el original cuando ya lo es. */
    fun fieldName(raw: String): String {
        if (FIELD.matches(raw)) return raw
        var n = raw.replace(Regex("[^A-Za-z0-9_]"), "_").trim('_')
        if (n.isEmpty() || !n[0].isLetter()) n = "f_$n"
        n = n.replaceFirstChar(Char::lowercaseChar).take(64)
        return n
    }

    fun slug(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val s = java.text.Normalizer.normalize(raw.trim().lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), "-").trim('-').take(200).trim('-')
        return s.takeIf { SLUG.matches(it) }
    }

    /** Tipos de campo del CMS PHP. Lo que no tiene equivalente exacto se guarda como JSON para no perder datos. */
    fun fieldType(legacy: String): FieldType = when (legacy.lowercase()) {
        "text", "textarea", "email", "url", "colorpicker", "datepicker", "password" -> FieldType.TEXT
        "richtext", "wysiwyg", "editor" -> FieldType.RICH_TEXT
        "number" -> FieldType.NUMBER
        "repeater" -> FieldType.COMPONENT
        else -> FieldType.JSON
    }

    /** Igual que `ContentSection::castValue` del PHP, convertido a los tipos de StuvGraph 2. */
    fun value(raw: String?, legacyType: String): Any? {
        if (raw == null) return null
        return when (fieldType(legacyType)) {
            FieldType.TEXT, FieldType.RICH_TEXT -> raw
            FieldType.NUMBER -> raw.trim().toDoubleOrNull()
            else -> runCatching { LegacyJson.parse(raw) }.getOrElse { raw }
        }
    }

    fun status(raw: String, publishedAt: Instant?, now: Instant): Triple<EntryStatus, Instant?, Instant?> = when (raw.lowercase()) {
        "published", "publish", "active" ->
            if (publishedAt != null && publishedAt.isAfter(now)) Triple(EntryStatus.SCHEDULED, publishedAt, null)
            else Triple(EntryStatus.PUBLISHED, null, publishedAt ?: now)
        "scheduled" -> if (publishedAt != null && publishedAt.isAfter(now)) Triple(EntryStatus.SCHEDULED, publishedAt, null) else Triple(EntryStatus.DRAFT, null, null)
        "archived" -> Triple(EntryStatus.ARCHIVED, null, null)
        "review", "pending", "in_review" -> Triple(EntryStatus.IN_REVIEW, null, null)
        else -> Triple(EntryStatus.DRAFT, null, null)
    }

    /**
     * Claves del PHP (solo lectura de contenido) → habilidades de StuvGraph 2.
     * `users`/`teams` (datos restringidos) no tienen equivalente y se descartan.
     */
    fun abilities(legacy: List<String>): Pair<List<String>, List<String>> {
        if ("*" in legacy) return listOf("*") to emptyList()
        val content = setOf("posts", "pages", "legals", "cpts", "cpt-definitions", "cpt-entries", "settings", "categories", "media", "media-folders", "media-libraries")
        val out = linkedSetOf<String>(); val dropped = mutableListOf<String>()
        for (a in legacy) {
            val (res, action) = a.split(":", limit = 2).let { it[0] to it.getOrElse(1) { "read" } }
            when {
                a == "drafts:read" -> out += "drafts:read"
                (res == "*" || res in content) && action == "read" -> {
                    out += "entries:read"; out += "content-types:read"
                    if (res == "*" || res.startsWith("media")) out += "media:read"
                }
                else -> dropped += a
            }
        }
        return out.toList() to dropped
    }

    /** Eventos del PHP → catálogo de StuvGraph 2 (`post.*` y `page.*` pasan a ser `entry.*`). */
    fun webhookEvents(legacy: List<String>, catalog: Set<String>): Pair<Set<String>, List<String>> {
        val out = linkedSetOf<String>(); val dropped = mutableListOf<String>()
        for (e in legacy) {
            val mapped = when {
                e == "*" -> "*"
                e.startsWith("post.") || e.startsWith("page.") -> "entry." + e.substringAfter('.')
                else -> e
            }
            if (mapped == "*" || mapped in catalog || (mapped.endsWith(".*") && catalog.any { it.startsWith(mapped.dropLast(1)) })) out += mapped else dropped += e
        }
        return out to dropped
    }

    fun legacyRef(table: String, id: Long) = "$table:$id"
}

/** Lector JSON mínimo sin dependencias (el dominio no usa Jackson). Devuelve Map/List/String/Double/Long/Boolean/null. */
object LegacyJson {
    fun parse(text: String): Any? = Parser(text).run { val v = value(); ws(); require(i == s.length) { "trailing data" }; v }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws(); require(i < s.length) { "unexpected end" }
            return when (val c = s[i]) {
                '{' -> obj(); '[' -> arr(); '"' -> str()
                't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else throw IllegalArgumentException("unexpected $c")
            }
        }
        fun lit(w: String, v: Any?): Any? { require(s.startsWith(w, i)) { "bad literal" }; i += w.length; return v }
        fun num(): Any {
            val st = i; if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val t = s.substring(st, i)
            return t.toLongOrNull() ?: t.toDouble()
        }
        fun str(): String {
            val sb = StringBuilder(); i++
            while (true) {
                require(i < s.length) { "unterminated string" }
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> when (val e = s[i++]) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                        'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> sb.append(e)
                    }
                    else -> sb.append(c)
                }
            }
        }
        fun arr(): List<Any?> {
            i++; val out = mutableListOf<Any?>(); ws()
            if (s[i] == ']') { i++; return out }
            while (true) { out += value(); ws(); if (s[i++] == ']') return out }
        }
        fun obj(): Map<String, Any?> {
            i++; val out = linkedMapOf<String, Any?>(); ws()
            if (s[i] == '}') { i++; return out }
            while (true) {
                ws(); val k = str(); ws(); require(s[i++] == ':') { "expected :" }
                out[k] = value(); ws()
                if (s[i++] == '}') return out
            }
        }
    }
}
