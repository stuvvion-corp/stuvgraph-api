package org.stuvvion.stuvgraph.content.adapter.input.web

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.Instant
import org.stuvvion.stuvgraph.content.application.port.Page
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.EntryVersion
import org.stuvvion.stuvgraph.content.domain.FieldDefinition

/** Envoltorio estilo JSON:API (`data`, `meta`, `links`) para mantener la forma de respuesta del CMS PHP. */
data class Document<T>(val data: T, val meta: Map<String, Any?>? = null)
data class Resource<A>(val type: String, val id: String, val attributes: A)

data class ContentTypeAttributes(
    val apiId: String, val name: String, val description: String?, val kind: ContentKind,
    val fields: List<FieldDefinition>, val active: Boolean, val createdAt: Instant, val updatedAt: Instant,
    val meta: Map<String, Any?> = emptyMap(), val sortOrder: Int = 0, val publicRead: Boolean = false,
)

data class EntryAttributes(
    val contentType: String, val slug: String?, val status: EntryStatus, val locale: String,
    val values: Map<String, Any?>, val seo: Map<String, Any?>?, val version: Int,
    val publishAt: Instant?, val publishedAt: Instant?, val createdAt: Instant, val updatedAt: Instant,
    /** Hay cambios guardados sin publicar; los lectores siguen viendo la versión publicada. */
    val pendingChanges: Boolean = false,
)

data class CreateContentTypeRequest(
    @field:NotBlank @field:Size(max = 64) val apiId: String,
    @field:NotBlank @field:Size(max = 120) val name: String,
    @field:Size(max = 500) val description: String? = null,
    val kind: ContentKind = ContentKind.COLLECTION,
    @field:Size(max = 100) val fields: List<FieldDefinition> = emptyList(),
    val meta: Map<String, Any?> = emptyMap(),
    val sortOrder: Int = 0,
)

data class UpdateContentTypeRequest(
    @field:NotBlank @field:Size(max = 120) val name: String,
    @field:Size(max = 500) val description: String? = null,
    @field:Size(max = 100) val fields: List<FieldDefinition> = emptyList(),
    val meta: Map<String, Any?>? = null,
    val active: Boolean? = null,
    val sortOrder: Int? = null,
    /** Permite leer lo publicado de este tipo sin clave API en `/public/content`. */
    val publicRead: Boolean? = null,
)

data class SaveEntryRequest(
    @field:Size(max = 200) val slug: String? = null,
    val values: Map<String, Any?> = emptyMap(),
    val seo: Map<String, Any?>? = null,
    /** Control optimista: la versión que el editor tenía al abrir la entrada. */
    val version: Int? = null,
    /** Sobre contenido publicado: guarda los cambios sin publicarlos todavía. */
    val pending: Boolean = false,
)

data class PublishRequest(val at: Instant? = null)
data class PreviewRequest(@field:Size(max = 10) val locale: String? = null)
data class StatusRequest(val status: EntryStatus)

object ContentMapper {
    fun type(t: ContentType) = Resource("content-types", t.apiId, ContentTypeAttributes(t.apiId, t.name, t.description, t.kind, t.fields, t.active, t.createdAt, t.updatedAt, t.meta, t.sortOrder, t.publicRead))

    fun entry(e: Entry, locale: String, defaultLocale: String) = Resource(
        e.contentTypeApiId, e.id.toString(),
        EntryAttributes(e.contentTypeApiId, e.slug, e.status, locale, e.valuesFor(locale, defaultLocale), e.seo, e.version, e.publishAt, e.publishedAt, e.createdAt, e.updatedAt, e.hasPendingChanges),
    )

    fun page(p: Page<Entry>, locale: String, defaultLocale: String) = Document(
        p.items.map { entry(it, locale, defaultLocale) },
        mapOf("page" to mapOf("currentPage" to p.page, "perPage" to p.size, "total" to p.total, "lastPage" to ((p.total + p.size - 1) / p.size).coerceAtLeast(1))),
    )

    fun version(v: EntryVersion) = Resource("entry-versions", v.version.toString(), v)
}
