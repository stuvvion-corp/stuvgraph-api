package org.stuvvion.stuvgraph.mcp.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.access.application.ProjectRef
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.ai.application.SemanticSearchService
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.application.PreviewService
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

/** Una herramienta que un asistente de IA puede usar. `inputSchema` es JSON Schema 2020-12. */
class McpTool(
    val name: String, val title: String, val description: String, val inputSchema: Map<String, Any?>, val readOnly: Boolean, val destructive: Boolean,
    internal val allowed: (ProjectContext) -> Boolean,
    internal val run: suspend (ProjectContext, Args) -> Any,
)

/** Argumentos con los errores que el modelo necesita para corregirse solo. */
class Args(private val raw: Map<String, Any?>) {
    fun text(name: String): String? = when (val v = raw[name]) { null -> null; is String -> v.trim().ifEmpty { null }; else -> bad(name, "must be a string") }
    fun required(name: String): String = text(name) ?: bad(name, "required")
    fun int(name: String): Int? = when (val v = raw[name]) { null -> null; is Int -> v; else -> bad(name, "must be an integer") }
    @Suppress("UNCHECKED_CAST")
    fun obj(name: String): Map<String, Any?>? = when (val v = raw[name]) { null -> null; is Map<*, *> -> v as Map<String, Any?>; else -> bad(name, "must be an object") }
    fun id(name: String): UUID = runCatching { UUID.fromString(required(name)) }.getOrElse { bad(name, "must be the entry id (UUID)") }
    fun status(name: String): EntryStatus? = text(name)?.let { s -> EntryStatus.entries.firstOrNull { it.name.equals(s, ignoreCase = true) } ?: bad(name, "use one of ${EntryStatus.entries.joinToString()}") }
    fun instant(name: String): Instant? = text(name)?.let { s -> runCatching { Instant.parse(s) }.getOrElse { bad(name, "must be ISO-8601, e.g. 2027-01-31T14:00:00Z") } }
    private fun bad(name: String, why: String): Nothing = throw InvalidInputException("invalid arguments", mapOf(name to why))
}

/**
 * Herramientas MCP. Solo llaman a los casos de uso de REST y GraphQL: los permisos, la validación y los límites del plan
 * son los de la clave API. No hay herramienta para borrar, y lo que se crea queda en borrador.
 */
class McpTools(
    private val content: ContentService,
    private val projects: ProjectRepository,
    private val previews: PreviewService,
    private val search: SemanticSearchService,
) {
    /** Las que permite la credencial, siempre en el mismo orden. */
    fun list(ctx: ProjectContext): List<McpTool> = tools.filter { it.allowed(ctx) }

    fun find(ctx: ProjectContext, name: String): McpTool? = tools.firstOrNull { it.name == name && it.allowed(ctx) }

    suspend fun call(ctx: ProjectContext, tool: McpTool, arguments: Map<String, Any?>): Any = tool.run(ctx, Args(arguments))

    private val tools = listOf(
        tool("list_content_types", "List content types", "Lists the content types of this project (apiId, name, kind). Start here: every other tool needs a type apiId.",
            schema(), can = { it.can(Abilities.TYPES_READ) || it.can(Abilities.ENTRIES_READ) }) { ctx, _ ->
            val p = project(ctx)
            mapOf("defaultLocale" to p.defaultLocale, "locales" to (listOf(p.defaultLocale) + p.locales).distinct(),
                "types" to content.listTypes(ctx).map { mapOf("apiId" to it.apiId, "name" to it.name, "description" to it.description, "kind" to it.kind.name) })
        },
        tool("get_content_type", "Get content type", "Returns the fields of a content type: name, type, whether it is required or translatable, and its limits. Read it before creating or updating entries.",
            schema("type" to TYPE, required = listOf("type")), can = { it.can(Abilities.TYPES_READ) || it.can(Abilities.ENTRIES_READ) }) { ctx, a -> type(content.getType(ctx, a.required("type"))) },
        tool("search_entries", "Search entries", "Lists or searches the entries of a type (id, slug, title, status). Use get_entry for the full content.",
            schema("type" to TYPE, "search" to text("Full-text search"), "status" to STATUS, "slug" to text("Exact slug"), "locale" to LOCALE,
                "page" to integer("Page number, starting at 1"), "size" to integer("Results per page, 1-50 (default 20)"), required = listOf("type")),
            can = { it.can(Abilities.ENTRIES_READ) }) { ctx, a ->
            val p = project(ctx)
            val r = content.listEntries(ctx, a.required("type"), ListEntriesCommand(a.status("status"), a.text("slug"), a.text("search"), null, a.int("page") ?: 1, (a.int("size") ?: 20).coerceIn(1, 50)))
            mapOf("total" to r.total, "page" to r.page, "size" to r.size, "entries" to r.items.map { summary(it, locale(p, a), p.defaultLocale) })
        },
        tool("semantic_search", "Search by meaning", "Finds published entries by meaning, not exact words. Uses the AI quota of the plan.",
            schema("query" to text("What to look for, 2-500 characters"), "type" to TYPE, "locale" to LOCALE, "limit" to integer("Maximum results, 1-20 (default 5)"), required = listOf("query")),
            can = { it.can(Abilities.ENTRIES_READ) && it.can(Abilities.AI_USE) }) { ctx, a ->
            val p = project(ctx); val l = locale(p, a)
            mapOf("entries" to search.search(ctx, a.required("query"), a.text("type"), l, (a.int("limit") ?: 5).coerceIn(1, 20)).map { summary(it.entry, l, p.defaultLocale) + ("score" to it.score) })
        },
        tool("get_entry", "Get entry", "Returns one entry with all its values in a language.",
            schema("type" to TYPE, "idOrSlug" to text("Entry id or slug"), "locale" to LOCALE, required = listOf("type", "idOrSlug")), can = { it.can(Abilities.ENTRIES_READ) }) { ctx, a ->
            val p = project(ctx); full(content.getEntry(ctx, a.required("type"), a.required("idOrSlug")), locale(p, a), p.defaultLocale)
        },
        tool("create_entry", "Create draft entry", "Creates an entry as a DRAFT in the default language. It is not visible on the site until it is published.",
            schema("type" to TYPE, "values" to VALUES, "slug" to text("Lowercase words separated by hyphens"), "seo" to SEO, required = listOf("type", "values")),
            readOnly = false, can = { it.can(Abilities.ENTRIES_CREATE) }) { ctx, a ->
            val p = project(ctx)
            full(content.createEntry(ctx, a.required("type"), SaveEntryCommand(a.text("slug"), null, a.obj("values").orEmpty(), a.obj("seo"))), p.defaultLocale, p.defaultLocale)
        },
        tool("update_entry", "Update entry", "Changes only the fields you send, in one language; a null value clears the field. Every save keeps the previous version. If the entry is PUBLISHED, the change is live immediately: confirm with the user first.",
            schema("type" to TYPE, "id" to text("Entry id (UUID)"), "values" to VALUES, "locale" to LOCALE, "slug" to text("New slug"), "seo" to SEO, required = listOf("type", "id", "values")),
            readOnly = false, destructive = true, can = { it.can(Abilities.ENTRIES_UPDATE) && it.can(Abilities.ENTRIES_READ) }) { ctx, a ->
            val p = project(ctx); val l = a.text("locale") ?: p.defaultLocale; val id = a.id("id")
            val current = content.getEntry(ctx, a.required("type"), id.toString())
            val values = current.data[l].orEmpty() + a.obj("values").orEmpty()
            val seo = a.obj("seo")?.let { current.seo.orEmpty() + it }
            full(content.updateEntry(ctx, a.required("type"), id, SaveEntryCommand(a.text("slug"), l, values.filterValues { it != null }, seo, current.version)), l, p.defaultLocale)
        },
        tool("create_preview_link", "Create preview link", "Creates a one-hour link to see an unpublished entry on the site. `url` is null if the project has no preview address in its settings.",
            schema("type" to TYPE, "id" to text("Entry id (UUID)"), "locale" to LOCALE, required = listOf("type", "id")),
            can = { it.can(Abilities.DRAFTS_READ) && it.can(Abilities.ENTRIES_READ) }) { ctx, a ->
            val link = previews.create(ctx, a.required("type"), a.id("id").toString(), a.text("locale"))
            mapOf("url" to link.url, "expiresAt" to link.expiresAt.toString())
        },
        tool("publish_entry", "Publish entry", "Publishes an entry now, or schedules it if `at` is in the future. This makes it public: confirm with the user first.",
            schema("type" to TYPE, "id" to text("Entry id (UUID)"), "at" to text("Optional ISO-8601 date to schedule it"), required = listOf("type", "id")),
            readOnly = false, destructive = true, can = { it.can(Abilities.ENTRIES_PUBLISH) && it.can(Abilities.ENTRIES_READ) }) { ctx, a ->
            val p = project(ctx); val at = a.instant("at")
            val e = content.getEntry(ctx, a.required("type"), a.id("id").toString())
            summary(content.publish(ctx, e.id, at), p.defaultLocale, p.defaultLocale)
        },
    )

    private suspend fun project(ctx: ProjectContext): ProjectRef = projects.find(ctx.projectId) ?: throw NotFoundException("project")

    private fun locale(p: ProjectRef, a: Args): String {
        val l = a.text("locale") ?: return p.defaultLocale
        if (l != p.defaultLocale && l !in p.locales) throw InvalidInputException("invalid arguments", mapOf("locale" to "not active; use one of ${(listOf(p.defaultLocale) + p.locales).distinct()}"))
        return l
    }

    private fun summary(e: Entry, locale: String, default: String): Map<String, Any?> {
        val v = e.valuesFor(locale, default)
        return mapOf("id" to e.id.toString(), "type" to e.contentTypeApiId, "slug" to e.slug, "title" to (v["title"] ?: v["name"])?.toString(), "status" to e.status.name,
            "publishAt" to e.publishAt?.toString(), "publishedAt" to e.publishedAt?.toString(), "updatedAt" to e.updatedAt.toString())
    }

    private fun full(e: Entry, locale: String, default: String) =
        summary(e, locale, default) + mapOf("locale" to locale, "version" to e.version, "values" to e.valuesFor(locale, default), "seo" to e.seo)

    private fun type(t: ContentType) = mapOf("apiId" to t.apiId, "name" to t.name, "description" to t.description, "kind" to t.kind.name, "fields" to t.fields.map(::field))

    private fun field(f: FieldDefinition): Map<String, Any?> = mapOf(
        "name" to f.name, "label" to f.label, "description" to f.description, "type" to f.type.name, "required" to f.required, "localized" to f.localized, "unique" to f.unique,
        "many" to f.many, "repeatable" to f.repeatable, "validation" to f.validation, "references" to f.references, "component" to f.component, "components" to f.components,
    ).filterValues { it != null }

    private companion object {
        fun text(description: String) = mapOf("type" to "string", "description" to description)
        fun integer(description: String) = mapOf("type" to "integer", "description" to description)
        val TYPE = text("Content type apiId, e.g. post")
        val LOCALE = text("Language code of the project, e.g. es. Defaults to the project's main language")
        val VALUES = mapOf("type" to "object", "description" to "Field values by field name, as defined by get_content_type")
        val SEO = mapOf("type" to "object", "description" to "SEO metadata: title, description, canonical, ogImage, noindex")
        val STATUS = mapOf("type" to "string", "enum" to EntryStatus.entries.map { it.name }, "description" to "Only entries in this status")

        fun schema(vararg props: Pair<String, Any>, required: List<String> = emptyList()): Map<String, Any?> =
            mapOf("type" to "object", "properties" to linkedMapOf(*props), "additionalProperties" to false) + if (required.isEmpty()) emptyMap() else mapOf("required" to required)

        fun tool(name: String, title: String, description: String, schema: Map<String, Any?>, readOnly: Boolean = true, destructive: Boolean = false,
                 can: (ProjectContext) -> Boolean, run: suspend (ProjectContext, Args) -> Any) = McpTool(name, title, description, schema, readOnly, destructive, can, run)
    }
}
