package org.stuvvion.stuvgraph.compat.application

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

/** Origen PHP de un tipo: grupo (`cpts`) y nombres/tipos originales de sus campos. */
data class LegacyTypeInfo(val apiId: String, val cptId: Long?, val slug: String?, val title: String?, val hasEntries: Boolean, val fields: Map<String, LegacyFieldInfo>)
data class LegacyFieldInfo(val name: String, val type: String, val item: String?)
data class LegacyAsset(val id: UUID, val fileName: String)

interface LegacyIndex {
    suspend fun types(projectId: UUID): Map<String, LegacyTypeInfo>
    suspend fun idsByRefs(projectId: UUID, refs: Collection<String>): Map<String, UUID>
    suspend fun refsByIds(projectId: UUID, ids: Collection<UUID>): Map<UUID, String>
    suspend fun assetsByLegacyIds(projectId: UUID, ids: Collection<Long>): Map<Long, LegacyAsset>
}

data class CompatQuery(
    val locale: String?, val ids: List<String> = emptyList(), val slug: String? = null, val status: String? = null,
    val cptId: Long? = null, val sort: String? = null, val page: Int? = null, val size: Int? = null,
)

/** Documento JSON:API listo para serializar (misma forma que laravel-json-api). */
data class CompatDocument(val body: Map<String, Any?>)

/**
 * Capa de compatibilidad de solo lectura con la API JSON:API del CMS Laravel (`/api/v1/posts`, `pages`, `legals`,
 * `categories`, `cpt-entries`). Lee con las mismas reglas que la API nueva (`ContentService`: permisos, visibilidad,
 * aislamiento por proyecto) y responde con los nombres, ids numéricos y estructura de `sections` del PHP,
 * para que los sitios existentes no cambien nada en el corte.
 */
class LegacyCompatService(
    private val content: ContentService,
    private val projects: ProjectRepository,
    private val index: LegacyIndex,
    private val publicBaseUrl: String,
) {
    enum class Resource(val path: String, val table: String, val typeApiId: String?, val defaultSize: Int) {
        POSTS("posts", "posts", "post", 25), PAGES("pages", "pages", "page", 25), LEGALS("legals", "legals", "legal", 25),
        CATEGORIES("categories", "categories", "category", 50), CPT_ENTRIES("cpt-entries", "cpt_entries", null, 25);
        companion object { fun of(path: String) = entries.firstOrNull { it.path == path } ?: throw NotFoundException("resource $path") }
    }

    private data class Ctx(val ctx: ProjectContext, val locale: String, val defaultLocale: String, val types: Map<String, LegacyTypeInfo>)

    suspend fun list(ctx: ProjectContext, resource: Resource, q: CompatQuery): CompatDocument {
        val c = context(ctx, q.locale)
        val typeIds = typesFor(c, resource, q.cptId)
        var items: List<Entry>
        var total: Long
        val paged = q.page != null || q.size != null
        val size = (q.size ?: resource.defaultSize).coerceIn(1, 100)
        val page = (q.page ?: 1).coerceAtLeast(1)
        val status = q.status?.let { s -> EntryStatus.entries.firstOrNull { it.name.equals(s, true) } ?: return empty(resource, paged, page, size) }
        if (q.ids.isNotEmpty()) {
            items = byIds(c, resource, q.ids).filter { e -> e.contentTypeApiId in typeIds && (status == null || e.status == status) && (q.slug == null || e.slug == q.slug) }
            total = items.size.toLong()
            if (paged) items = items.drop((page - 1) * size).take(size)
        } else if (typeIds.size == 1 && paged) {
            val p = content.listEntries(ctx, typeIds.single(), ListEntriesCommand(status, q.slug, null, sort(q.sort), page, size))
            items = p.items; total = p.total
        } else {
            // Sin paginar (como el PHP sin `page`) o varios tipos (`cpt-entries` sin `filter[cptId]`): se reúne y ordena aquí.
            val all = typeIds.flatMap { t -> collect(ctx, t, status, q.slug, sort(q.sort)) }
            items = sortLocal(all, sort(q.sort)); total = items.size.toLong()
            if (paged) items = items.drop((page - 1) * size).take(size)
        }
        val refs = index.refsByIds(ctx.projectId, items.map { it.id })
        val data = render(c, resource, items, refs)
        val body = linkedMapOf<String, Any?>("jsonapi" to mapOf("version" to "1.0"))
        if (paged) {
            val last = if (total == 0L) 1 else ((total + size - 1) / size).toInt()
            val from = if (items.isEmpty()) null else (page - 1) * size + 1
            body["meta"] = mapOf("page" to mapOf("currentPage" to page, "from" to from, "lastPage" to last, "perPage" to size, "to" to from?.let { it + items.size - 1 }, "total" to total))
            fun link(n: Int) = "${base()}/api/v1/${resource.path}?page[number]=$n&page[size]=$size"
            body["links"] = linkedMapOf("first" to link(1), "last" to link(last), "prev" to (if (page > 1) link(page - 1) else null), "next" to (if (page < last) link(page + 1) else null)).filterValues { it != null }
        }
        body["data"] = data
        return CompatDocument(body)
    }

    suspend fun get(ctx: ProjectContext, resource: Resource, id: String, locale: String?): CompatDocument {
        val c = context(ctx, locale)
        val typeIds = typesFor(c, resource, null)
        val e = byIds(c, resource, listOf(id)).firstOrNull { it.contentTypeApiId in typeIds } ?: throw NotFoundException("${resource.path} $id")
        val refs = index.refsByIds(ctx.projectId, listOf(e.id))
        return CompatDocument(linkedMapOf("jsonapi" to mapOf("version" to "1.0"), "links" to mapOf("self" to self(resource, e, refs)), "data" to render(c, resource, listOf(e), refs).single()))
    }

    private suspend fun context(ctx: ProjectContext, requested: String?): Ctx {
        val project = projects.find(ctx.projectId) ?: throw NotFoundException("project")
        // Igual que SetApiLocale del PHP: "es-ES,en;q=0.8" → "es"; si no está activo, el idioma por defecto.
        val wanted = requested?.substringBefore(',')?.substringBefore(';')?.substringBefore('-')?.trim()?.lowercase()
        val locale = wanted?.takeIf { it in project.locales || it == project.defaultLocale } ?: project.defaultLocale
        return Ctx(ctx, locale, project.defaultLocale, index.types(ctx.projectId))
    }

    private fun typesFor(c: Ctx, resource: Resource, cptId: Long?): List<String> = when (resource) {
        Resource.CPT_ENTRIES -> c.types.values.filter { it.hasEntries && (cptId == null || it.cptId == cptId) }.map { it.apiId }
        else -> listOf(resource.typeApiId!!)
    }

    /** Ids numéricos del PHP (`legacy_ref`) o UUID de entradas creadas después del corte. */
    private suspend fun byIds(c: Ctx, resource: Resource, ids: List<String>): List<Entry> {
        val legacy = ids.filter { it.toLongOrNull() != null }.map { "${resource.table}:$it" }
        val resolved = index.idsByRefs(c.ctx.projectId, legacy)
        val uuids = ids.mapNotNull { id -> id.toLongOrNull()?.let { resolved["${resource.table}:$it"] } ?: runCatching { UUID.fromString(id) }.getOrNull() }
        return uuids.mapNotNull { runCatching { content.getEntryById(c.ctx, it) }.getOrNull() }
    }

    private suspend fun collect(ctx: ProjectContext, type: String, status: EntryStatus?, slug: String?, sort: String): List<Entry> {
        val out = mutableListOf<Entry>(); var page = 1
        while (out.size < MAX_UNPAGED) {
            val p = content.listEntries(ctx, type, ListEntriesCommand(status, slug, null, sort, page, 100))
            out += p.items
            if (p.items.size < 100) break
            page++
        }
        return out.take(MAX_UNPAGED)
    }

    private fun sort(raw: String?): String = when (raw?.trim()) {
        null, "" -> "createdAt"
        "createdAt", "-createdAt", "updatedAt", "-updatedAt", "publishedAt", "-publishedAt", "slug", "-slug" -> raw.trim()
        "id" -> "createdAt"; "-id" -> "-createdAt"
        else -> throw InvalidInputException("sort parameter $raw is not supported", mapOf("sort" to "not supported"))
    }

    private fun sortLocal(items: List<Entry>, sort: String): List<Entry> {
        val desc = sort.startsWith("-")
        val cmp: Comparator<Entry> = when (sort.removePrefix("-")) {
            "updatedAt" -> compareBy { it.updatedAt }
            "publishedAt" -> compareBy(nullsLast()) { it.publishedAt }
            "slug" -> compareBy(nullsLast()) { it.slug }
            else -> compareBy { it.createdAt }
        }
        return items.sortedWith(if (desc) cmp.reversed() else cmp)
    }

    private fun empty(resource: Resource, paged: Boolean, page: Int, size: Int) = CompatDocument(linkedMapOf(
        "jsonapi" to mapOf("version" to "1.0"),
        "meta" to (if (paged) mapOf("page" to mapOf("currentPage" to page, "from" to null, "lastPage" to 1, "perPage" to size, "to" to null, "total" to 0)) else null),
        "data" to emptyList<Any>(),
    ).filterValues { it != null })

    private fun base() = publicBaseUrl.trimEnd('/')
    private fun idOf(e: Entry, refs: Map<UUID, String>) = refs[e.id]?.substringAfter(':') ?: e.id.toString()
    private fun self(resource: Resource, e: Entry, refs: Map<UUID, String>) = "${base()}/api/v1/${resource.path}/${idOf(e, refs)}"

    private suspend fun render(c: Ctx, resource: Resource, items: List<Entry>, refs: Map<UUID, String>): List<Map<String, Any?>> {
        val values = items.associate { it.id to it.valuesFor(c.locale, c.defaultLocale) }
        val mediaIds = values.values.flatMap { v -> mediaRefs(v["sections"]) }.toSet()
        val assets = if (mediaIds.isEmpty()) emptyMap() else index.assetsByLegacyIds(c.ctx.projectId, mediaIds)
        val parents = if (resource != Resource.CATEGORIES) emptyMap() else
            index.refsByIds(c.ctx.projectId, values.values.mapNotNull { v -> (v["parent"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() } }.distinct())
        return items.map { e ->
            val v = values.getValue(e.id)
            val attrs = linkedMapOf<String, Any?>()
            when (resource) {
                Resource.POSTS, Resource.PAGES -> {
                    attrs["title"] = v["title"]; attrs["content"] = v["content"]; attrs["slug"] = e.slug; attrs["status"] = status(e.status)
                    attrs["seo"] = e.seo; attrs["sections"] = sections(c, v["sections"], assets)
                    if (resource == Resource.POSTS) attrs["publishedAt"] = time(e.publishedAt ?: e.publishAt)
                }
                Resource.LEGALS -> {
                    attrs["title"] = v["title"]; attrs["slug"] = e.slug; attrs["content"] = v["content"]; attrs["isEnabled"] = e.status == EntryStatus.PUBLISHED
                }
                Resource.CATEGORIES -> {
                    attrs["name"] = v["name"]; attrs["slug"] = e.slug; attrs["description"] = v["description"]; attrs["position"] = v["position"]
                    attrs["isEnabled"] = e.status == EntryStatus.PUBLISHED
                }
                Resource.CPT_ENTRIES -> {
                    attrs["title"] = v["title"]; attrs["slug"] = e.slug; attrs["status"] = status(e.status); attrs["sections"] = sections(c, v["sections"], assets)
                }
            }
            attrs["createdAt"] = time(e.createdAt); attrs["updatedAt"] = time(e.updatedAt)
            val doc = linkedMapOf<String, Any?>("type" to resource.path, "id" to idOf(e, refs), "attributes" to attrs)
            if (resource == Resource.CPT_ENTRIES) c.types[e.contentTypeApiId]?.cptId?.let { cpt ->
                doc["relationships"] = mapOf("cpts" to mapOf("data" to mapOf("type" to "cpts", "id" to cpt.toString())))
            }
            if (resource == Resource.CATEGORIES) {
                val parent = (v["parent"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                doc["relationships"] = mapOf("parent" to mapOf("data" to parent?.let { mapOf("type" to "categories", "id" to (parents[it]?.substringAfter(':') ?: it.toString())) }))
            }
            doc["links"] = mapOf("self" to self(resource, e, refs))
            doc
        }
    }

    /** Bloques de la zona dinámica → `sections` del PHP (`dynamic_fields`): nombres originales y todos los campos presentes. */
    private fun sections(c: Ctx, raw: Any?, assets: Map<Long, LegacyAsset>): List<Map<String, Any?>> {
        val blocks = raw as? List<*> ?: return emptyList()
        return blocks.mapIndexedNotNull { i, b ->
            val block = b as? Map<*, *> ?: return@mapIndexedNotNull null
            val type = c.types[block["__component"] as? String]
            val data = linkedMapOf<String, Any?>("cpt_entry_id" to null)
            data.putAll(fields(c, type, block, assets))
            linkedMapOf("section_id" to null, "cpt_id" to type?.cptId, "group_slug" to type?.slug, "group_title" to type?.title, "order" to i, "data" to data)
        }
    }

    private fun fields(c: Ctx, type: LegacyTypeInfo?, block: Map<*, *>, assets: Map<Long, LegacyAsset>): Map<String, Any?> {
        if (type == null) return block.filterKeys { it != "__component" }.mapKeys { it.key.toString() }
        val out = linkedMapOf<String, Any?>()
        for ((name, f) in type.fields) {
            val v = block[name]
            out[f.name] = when {
                f.item != null -> (v as? List<*>).orEmpty().map { row -> fields(c, c.types[f.item], row as? Map<*, *> ?: emptyMap<String, Any?>(), assets) }
                v == null -> if (f.type == "checkbox") emptyList<Any>() else null
                f.type == "image" || f.type == "file" -> media(v, assets)
                else -> v
            }
        }
        return out
    }

    /** Imágenes del PHP (`{id, url: "/storage/…"}`): la URL pasa a la entrega pública de StuvGraph 2 si el archivo se importó. */
    private fun media(v: Any?, assets: Map<Long, LegacyAsset>): Any? = when (v) {
        is Map<*, *> -> {
            val id = (v["id"] as? Number)?.toLong()
            val a = id?.let { assets[it] }
            if (a == null) v else v.mapKeys { it.key.toString() } + ("url" to "${base()}/api/v1/public/media/${a.id}/${a.fileName}")
        }
        is List<*> -> v.map { media(it, assets) }
        else -> v
    }

    private fun mediaRefs(raw: Any?): List<Long> = when (raw) {
        is Map<*, *> -> listOfNotNull((raw["id"] as? Number)?.toLong()?.takeIf { raw.containsKey("url") }) + raw.values.flatMap { mediaRefs(it) }
        is List<*> -> raw.flatMap { mediaRefs(it) }
        else -> emptyList()
    }

    private fun status(s: EntryStatus) = s.name.lowercase()
    /** Mismo formato que Carbon `toJSON()` del PHP: `2026-01-01T10:00:00.000000Z`. */
    private fun time(i: Instant?) = i?.let { LARAVEL_TIME.format(it.atOffset(ZoneOffset.UTC)) }

    companion object {
        const val MAX_UNPAGED = 1000
        private val LARAVEL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
    }
}
