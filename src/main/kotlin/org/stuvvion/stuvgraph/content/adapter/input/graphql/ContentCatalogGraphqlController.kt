package org.stuvvion.stuvgraph.content.adapter.input.graphql

import java.util.UUID
import org.springframework.beans.factory.annotation.Value
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.BatchMapping
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.access.application.ProjectRef
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.media.adapter.input.web.publicUrl
import org.stuvvion.stuvgraph.media.application.MediaAbilities
import org.stuvvion.stuvgraph.media.application.MediaService
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

/**
 * Consultas con nombre y campos tipados que ofrecía el GraphQL del CMS PHP (`posts`, `pages`, `legals`, `categories`,
 * secciones con sus archivos, grupos de campos). Todo sale de [ContentService]: mismos permisos y visibilidad.
 */
@Controller
class ContentCatalogGraphqlController(
    private val content: ContentService,
    private val projects: ProjectRepository,
    private val media: MediaService,
    @Value("\${stuvgraph.media.public-base-url:}") private val publicBase: String,
) {
    private suspend fun project(ctx: ProjectContext): ProjectRef = projects.find(ctx.projectId) ?: throw NotFoundException("project")
    private fun loc(p: ProjectRef, requested: String?) = requested?.takeIf { it in p.locales || it == p.defaultLocale } ?: p.defaultLocale

    private suspend fun page(auth: Authentication, type: String, status: EntryStatus?, slug: String?, search: String?, sort: String?, page: Int?, size: Int?, locale: String?): EntryPageView {
        val ctx = auth.projectContext(); val p = project(ctx); val l = loc(p, locale)
        val r = content.listEntries(ctx, type, ListEntriesCommand(status, slug, search, sort, page ?: 1, size ?: 25))
        return EntryPageView(r.items.map { EntryView(it, l, p.defaultLocale) }, r.total, r.page, r.size)
    }

    private suspend fun one(auth: Authentication, type: String, id: String?, slug: String?, locale: String?): EntryView? {
        val key = id ?: slug ?: return null
        val ctx = auth.projectContext(); val p = project(ctx)
        return try { EntryView(content.getEntry(ctx, type, key), loc(p, locale), p.defaultLocale) } catch (_: NotFoundException) { null }
    }

    // ------------------------------------------------------------------ Contenido fijo
    @QueryMapping
    suspend fun posts(auth: Authentication, @Argument status: EntryStatus?, @Argument slug: String?, @Argument search: String?, @Argument sort: String?, @Argument page: Int?, @Argument size: Int?, @Argument locale: String?) =
        page(auth, "post", status, slug, search, sort, page, size, locale)

    @QueryMapping
    suspend fun post(auth: Authentication, @Argument id: String?, @Argument slug: String?, @Argument locale: String?) = one(auth, "post", id, slug, locale)

    @QueryMapping
    suspend fun pages(auth: Authentication, @Argument status: EntryStatus?, @Argument slug: String?, @Argument search: String?, @Argument sort: String?, @Argument page: Int?, @Argument size: Int?, @Argument locale: String?) =
        page(auth, "page", status, slug, search, sort, page, size, locale)

    @QueryMapping
    suspend fun page(auth: Authentication, @Argument id: String?, @Argument slug: String?, @Argument locale: String?) = one(auth, "page", id, slug, locale)

    @QueryMapping
    suspend fun legals(auth: Authentication, @Argument page: Int?, @Argument size: Int?, @Argument locale: String?) =
        page(auth, "legal", null, null, null, "createdAt", page, size, locale)

    @QueryMapping
    suspend fun legal(auth: Authentication, @Argument id: String?, @Argument slug: String?, @Argument locale: String?) = one(auth, "legal", id, slug, locale)

    // ------------------------------------------------------------------ Categorías
    @QueryMapping
    suspend fun categories(auth: Authentication, @Argument locale: String?): List<CategoryView> = allCategories(auth, locale)

    @QueryMapping
    suspend fun category(auth: Authentication, @Argument id: String?, @Argument slug: String?, @Argument locale: String?): CategoryView? =
        one(auth, "category", id, slug, locale)?.let(::CategoryView)

    @BatchMapping(typeName = "Category", field = "parent")
    suspend fun categoryParent(auth: Authentication, items: List<CategoryView>): List<CategoryView?> {
        val ctx = auth.projectContext()
        val ids = items.mapNotNull { c -> c.parentId?.let { runCatching { UUID.fromString(it) }.getOrNull() } }.distinct()
        val found = content.resolveReferences(ctx, ids).associateBy { it.id.toString() }
        return items.map { c -> found[c.parentId]?.let { CategoryView(EntryView(it, c.entry.locale, c.entry.defaultLocale)) } }
    }

    @BatchMapping(typeName = "Category", field = "children")
    suspend fun categoryChildren(auth: Authentication, items: List<CategoryView>): List<List<CategoryView>> {
        val byParent = allCategories(auth, items.first().entry.locale).groupBy { it.parentId }
        return items.map { byParent[it.id].orEmpty() }
    }

    private suspend fun allCategories(auth: Authentication, locale: String?): List<CategoryView> {
        val out = mutableListOf<CategoryView>()
        for (n in 1..10) {
            val p = page(auth, "category", null, null, null, "createdAt", n, ContentService.MAX_PAGE_SIZE, locale)
            out += p.items.map(::CategoryView)
            if (p.items.size < ContentService.MAX_PAGE_SIZE) break
        }
        return out.sortedBy { it.position }
    }

    // ------------------------------------------------------------------ Entry → tipo y secciones
    @BatchMapping(typeName = "Entry", field = "type")
    suspend fun entryType(auth: Authentication, items: List<EntryView>): List<ContentTypeView> {
        val types = types(auth)
        return items.map { ContentTypeView(types.getValue(it.contentType)) }
    }

    @SchemaMapping(typeName = "Entry", field = "sections")
    fun sections(view: EntryView, @Argument field: String?): List<SectionView> =
        (view.values[field ?: "sections"] as? List<*>).orEmpty().mapIndexedNotNull { i, b -> (b as? Map<*, *>)?.let { SectionView(i, it, view.locale) } }

    @BatchMapping(typeName = "Section", field = "group")
    suspend fun sectionGroup(auth: Authentication, items: List<SectionView>): List<ContentTypeView?> {
        val types = types(auth)
        return items.map { s -> types[s.component]?.let(::ContentTypeView) }
    }

    @BatchMapping(typeName = "Section", field = "media")
    suspend fun sectionMedia(auth: Authentication, items: List<SectionView>): List<List<SectionMediaView>> {
        val ctx = auth.projectContext(); val types = types(auth)
        val refs = items.map { s -> SectionMedia.mediaIds(s.data, types[s.component]?.fields.orEmpty(), types) }
        // Sin `media:read` se devuelven solo los archivos incrustados en el bloque.
        val assets = if (!ctx.can(MediaAbilities.READ)) emptyMap() else refs.flatten().map { it.third }.distinct().mapNotNull { id ->
            runCatching { UUID.fromString(id) }.getOrNull()?.let { uuid -> try { id to media.get(ctx, uuid) } catch (_: NotFoundException) { null } }
        }.toMap()
        return items.mapIndexed { i, s ->
            SectionMedia.embedded(s.data, publicBase) + refs[i].mapNotNull { (field, row, id) ->
                assets[id]?.let { a -> SectionMediaView(field, row, id, publicUrl(publicBase, a), a.mimeType, a.alt[s.locale] ?: a.alt.values.firstOrNull(), null, null) }
            }
        }
    }

    // ------------------------------------------------------------------ Grupos de campos
    @BatchMapping(typeName = "Field", field = "subFields")
    suspend fun subFields(auth: Authentication, items: List<FieldView>): List<List<FieldView>> {
        val types = types(auth)
        return items.map { f -> types[f.component]?.let { t -> t.fields.map { FieldView(it, t) } }.orEmpty() }
    }

    private suspend fun types(auth: Authentication) = content.listTypes(auth.projectContext()).associateBy { it.apiId }

    @MutationMapping
    suspend fun deleteContentType(auth: Authentication, @Argument apiId: String): Boolean { content.deleteType(auth.projectContext(), apiId); return true }

    @MutationMapping
    suspend fun bootstrapContentTypes(auth: Authentication): List<ContentTypeView> = content.bootstrap(auth.projectContext()).map(::ContentTypeView)
}
