package org.stuvvion.stuvgraph.content.adapter.input.graphql

import java.time.Instant
import java.util.UUID
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.access.application.ProjectRef
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.ai.application.AiService
import org.stuvvion.stuvgraph.ai.application.SemanticSearchService
import org.stuvvion.stuvgraph.ai.domain.AiDraft
import org.stuvvion.stuvgraph.ai.domain.RewriteStyle
import org.stuvvion.stuvgraph.ai.domain.TextFormat
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.application.PreviewService
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.EntryVersion
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.SchemaValidator
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import tools.jackson.core.type.TypeReference

/** Vista de una entrada en un idioma (lo que GraphQL expone como `Entry`). */
data class EntryView(val entry: Entry, val locale: String, val defaultLocale: String) {
    val id get() = entry.id.toString()
    val contentType get() = entry.contentTypeApiId
    val slug get() = entry.slug
    val status get() = entry.status
    val values get() = entry.valuesFor(locale, defaultLocale)
    val seo get() = entry.seo
    val title get() = (values["title"] ?: values["name"])?.toString()
    val seoMeta get() = entry.seo?.let(::SeoView)
    val availableLocales get() = entry.data.filterValues { it.isNotEmpty() }.keys.sorted()
    val version get() = entry.version
    val publishAt get() = entry.publishAt?.toString()
    val publishedAt get() = entry.publishedAt?.toString()
    val pendingChanges get() = entry.hasPendingChanges
    val createdAt get() = entry.createdAt.toString()
    val updatedAt get() = entry.updatedAt.toString()
}

data class ContentTypeView(val t: ContentType) {
    val id get() = t.id.toString()
    val apiId get() = t.apiId
    val name get() = t.name
    val description get() = t.description
    val kind get() = t.kind
    val fields: Any get() = JsonCodec.mapper.convertValue(t.fields, object : TypeReference<List<Map<String, Any?>>>() {})
    val active get() = t.active
    val slug get() = (t.meta["group"] as? Map<*, *>)?.get("slug")?.toString() ?: t.apiId
    val meta get() = t.meta
    val sortOrder get() = t.sortOrder
    val fieldDefinitions get() = t.fields.map { FieldView(it, t) }
    val createdAt get() = t.createdAt.toString()
    val updatedAt get() = t.updatedAt.toString()
}

data class EntryPageView(val items: List<EntryView>, val total: Long, val page: Int, val size: Int)
data class ScoredEntryView(val entry: EntryView, val score: Double)
data class EntryVersionView(val v: EntryVersion) {
    val version get() = v.version
    val status get() = v.status
    val data get() = v.data
    val seo get() = v.seo
    val author get() = v.author
    val createdAt get() = v.createdAt.toString()
}
data class AiTextView(val text: String, val generationId: String, val model: String, val inputTokens: Int, val outputTokens: Int)
data class AiValuesView(val values: Any, val generationId: String, val model: String, val inputTokens: Int, val outputTokens: Int)
data class AiSeoView(val title: String, val description: String, val slug: String, val keywords: List<String>, val generationId: String)
data class EntryPreviewView(val token: String, val url: String?, val expiresAt: String)
data class ContentLocalesView(val default: String, val active: List<String>)
data class ContentTypeInput(val apiId: String, val name: String, val description: String?, val kind: ContentKind?, val fields: Any?)

@Controller
class GraphqlController(
    private val content: ContentService,
    private val projects: ProjectRepository,
    private val ai: AiService,
    private val search: SemanticSearchService,
    private val previews: PreviewService,
) {
    private val fieldsType = object : TypeReference<List<FieldDefinition>>() {}

    private suspend fun project(auth: Authentication): ProjectRef = projects.find(auth.projectContext().projectId) ?: throw NotFoundException("project")
    private fun loc(p: ProjectRef, requested: String?) = requested?.takeIf { it in p.locales || it == p.defaultLocale } ?: p.defaultLocale
    private fun uuid(s: String) = runCatching { UUID.fromString(s) }.getOrElse { throw NotFoundException("entry $s") }
    private fun fields(raw: Any?): List<FieldDefinition> =
        runCatching { JsonCodec.mapper.convertValue(raw ?: emptyList<Any>(), fieldsType) }.getOrElse { throw InvalidInputException("invalid fields definition") }
    @Suppress("UNCHECKED_CAST")
    private fun obj(raw: Any?, name: String): Map<String, Any?> = raw as? Map<String, Any?> ?: throw InvalidInputException("$name must be an object")

    // ------------------------------------------------------------------ Query
    @QueryMapping
    suspend fun contentLocales(auth: Authentication): ContentLocalesView = project(auth).let { ContentLocalesView(it.defaultLocale, (listOf(it.defaultLocale) + it.locales).distinct()) }

    @QueryMapping
    suspend fun contentTypes(auth: Authentication) = content.listTypes(auth.projectContext()).map(::ContentTypeView)

    @QueryMapping
    suspend fun contentType(auth: Authentication, @Argument apiId: String): ContentTypeView? =
        runCatching { ContentTypeView(content.getType(auth.projectContext(), apiId)) }.getOrElse { if (it is NotFoundException) null else throw it }

    @QueryMapping
    suspend fun entries(
        auth: Authentication, @Argument type: String, @Argument status: EntryStatus?, @Argument slug: String?, @Argument search: String?,
        @Argument sort: String?, @Argument page: Int?, @Argument size: Int?, @Argument locale: String?,
    ): EntryPageView {
        val p = project(auth); val l = loc(p, locale)
        val r = content.listEntries(auth.projectContext(), type, ListEntriesCommand(status, slug, search, sort, page ?: 1, size ?: 25))
        return EntryPageView(r.items.map { EntryView(it, l, p.defaultLocale) }, r.total, r.page, r.size)
    }

    @QueryMapping
    suspend fun entry(auth: Authentication, @Argument type: String, @Argument idOrSlug: String, @Argument locale: String?): EntryView? {
        val p = project(auth)
        return runCatching { EntryView(content.getEntry(auth.projectContext(), type, idOrSlug), loc(p, locale), p.defaultLocale) }
            .getOrElse { if (it is NotFoundException) null else throw it }
    }

    @QueryMapping
    suspend fun entryVersions(auth: Authentication, @Argument id: String) = content.versions(auth.projectContext(), uuid(id)).map(::EntryVersionView)

    @QueryMapping
    suspend fun semanticSearch(auth: Authentication, @Argument query: String, @Argument type: String?, @Argument locale: String?, @Argument limit: Int?): List<ScoredEntryView> {
        val p = project(auth); val l = loc(p, locale)
        return search.search(auth.projectContext(), query, type, l, limit ?: 10).map { ScoredEntryView(EntryView(it.entry, l, p.defaultLocale), it.score) }
    }

    // ------------------------------------------------------------------ Entry (campos calculados)
    @SchemaMapping(typeName = "Entry", field = "references")
    suspend fun references(auth: Authentication, view: EntryView, @Argument field: String): List<EntryView> {
        val type = content.getType(auth.projectContext(), view.entry.contentTypeApiId)
        val f = type.field(field) ?: throw InvalidInputException("unknown field $field")
        val ids = SchemaValidator.references(listOf(f), view.entry.valuesFor(view.defaultLocale, view.defaultLocale))[field].orEmpty()
        return content.resolveReferences(auth.projectContext(), ids).map { EntryView(it, view.locale, view.defaultLocale) }
    }

    @SchemaMapping(typeName = "Entry", field = "related")
    suspend fun related(auth: Authentication, view: EntryView, @Argument limit: Int?): List<EntryView> =
        search.related(auth.projectContext(), view.entry.id, view.locale, limit ?: 5).map { EntryView(it.entry, view.locale, view.defaultLocale) }

    // ------------------------------------------------------------------ Mutation
    @MutationMapping
    suspend fun createContentType(auth: Authentication, @Argument input: ContentTypeInput) = ContentTypeView(
        content.createType(auth.projectContext(), CreateTypeCommand(input.apiId, input.name, input.description, input.kind ?: ContentKind.COLLECTION, fields(input.fields))),
    )

    @MutationMapping
    suspend fun updateContentType(auth: Authentication, @Argument apiId: String, @Argument name: String, @Argument description: String?, @Argument fields: Any?) =
        ContentTypeView(content.updateType(auth.projectContext(), apiId, name, description, fields(fields)))

    @MutationMapping
    suspend fun createEntry(auth: Authentication, @Argument type: String, @Argument values: Any?, @Argument slug: String?, @Argument seo: Any?, @Argument locale: String?): EntryView {
        val p = project(auth)
        val e = content.createEntry(auth.projectContext(), type, SaveEntryCommand(slug, locale, obj(values, "values"), seo?.let { obj(it, "seo") }))
        return EntryView(e, p.defaultLocale, p.defaultLocale)
    }

    @MutationMapping
    suspend fun updateEntry(
        auth: Authentication, @Argument type: String, @Argument id: String, @Argument values: Any?, @Argument slug: String?,
        @Argument seo: Any?, @Argument locale: String?, @Argument version: Int?, @Argument pending: Boolean?,
    ): EntryView {
        val p = project(auth); val l = locale ?: p.defaultLocale
        val e = content.updateEntry(auth.projectContext(), type, uuid(id), SaveEntryCommand(slug, l, obj(values, "values"), seo?.let { obj(it, "seo") }, version, pending ?: false))
        return EntryView(e, l, p.defaultLocale)
    }

    @MutationMapping
    suspend fun publishEntry(auth: Authentication, @Argument id: String, @Argument at: String?): EntryView {
        val p = project(auth)
        val instant = at?.let { runCatching { Instant.parse(it) }.getOrElse { throw InvalidInputException("at must be ISO-8601") } }
        return EntryView(content.publish(auth.projectContext(), uuid(id), instant), p.defaultLocale, p.defaultLocale)
    }

    @MutationMapping
    suspend fun createEntryPreview(auth: Authentication, @Argument type: String, @Argument id: String, @Argument locale: String?): EntryPreviewView =
        previews.create(auth.projectContext(), type, uuid(id).toString(), locale).let { EntryPreviewView(it.token, it.url, it.expiresAt.toString()) }

    @MutationMapping
    suspend fun setEntryStatus(auth: Authentication, @Argument id: String, @Argument status: EntryStatus): EntryView {
        val p = project(auth)
        return EntryView(content.changeStatus(auth.projectContext(), uuid(id), status), p.defaultLocale, p.defaultLocale)
    }

    @MutationMapping
    suspend fun restoreEntryVersion(auth: Authentication, @Argument id: String, @Argument version: Int): EntryView {
        val p = project(auth)
        return EntryView(content.restore(auth.projectContext(), uuid(id), version), p.defaultLocale, p.defaultLocale)
    }

    @MutationMapping
    suspend fun deleteEntry(auth: Authentication, @Argument id: String): Boolean { content.delete(auth.projectContext(), uuid(id)); return true }

    // ------------------------------------------------------------------ IA
    private fun <T> text(d: AiDraft<T>, s: String) = AiTextView(s, d.generationId.toString(), d.model, d.usage.inputTokens, d.usage.outputTokens)
    private fun <T> values(d: AiDraft<T>, v: Any) = AiValuesView(v, d.generationId.toString(), d.model, d.usage.inputTokens, d.usage.outputTokens)

    @MutationMapping
    suspend fun aiGenerate(auth: Authentication, @Argument brief: String, @Argument locale: String?, @Argument tone: String?, @Argument maxWords: Int?, @Argument format: TextFormat?): AiTextView {
        val p = project(auth)
        return ai.generate(auth.projectContext(), brief, loc(p, locale), tone, maxWords ?: 600, format ?: TextFormat.MARKDOWN).let { text(it, it.result) }
    }

    @MutationMapping
    suspend fun aiGenerateEntry(auth: Authentication, @Argument type: String, @Argument brief: String, @Argument locale: String?, @Argument tone: String?): AiValuesView {
        val p = project(auth)
        return ai.generateEntry(auth.projectContext(), type, brief, loc(p, locale), tone).let { values(it, it.result) }
    }

    @MutationMapping
    suspend fun aiRewrite(auth: Authentication, @Argument text: String, @Argument style: RewriteStyle, @Argument locale: String?): AiTextView {
        val p = project(auth)
        return ai.rewrite(auth.projectContext(), text, style, loc(p, locale)).let { text(it, it.result) }
    }

    @MutationMapping
    suspend fun aiTranslate(auth: Authentication, @Argument values: Any?, @Argument from: String, @Argument to: String): AiValuesView {
        val input = obj(values, "values").mapValues { (_, v) -> v?.toString() ?: "" }
        return ai.translate(auth.projectContext(), input, from, to).let { values(it, it.result) }
    }

    @MutationMapping
    suspend fun aiSeo(auth: Authentication, @Argument title: String, @Argument body: String, @Argument locale: String?): AiSeoView {
        val p = project(auth)
        val d = ai.seo(auth.projectContext(), title, body, loc(p, locale))
        return AiSeoView(d.result.title, d.result.description, d.result.slug, d.result.keywords, d.generationId.toString())
    }

    @MutationMapping
    suspend fun aiProposeContentType(auth: Authentication, @Argument description: String): AiValuesView =
        ai.proposeContentType(auth.projectContext(), description).let { values(it, JsonCodec.mapper.convertValue(it.result, object : TypeReference<Map<String, Any?>>() {})) }
}
