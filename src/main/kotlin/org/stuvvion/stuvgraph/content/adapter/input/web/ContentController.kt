package org.stuvvion.stuvgraph.content.adapter.input.web

import jakarta.validation.Valid
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.application.TypeSettingsCommand
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.application.PreviewService
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

/** REST v1. Parámetros estilo JSON:API (`filter[...]`, `page[number]`, `page[size]`, `sort`) como el CMS PHP. */
@RestController
@RequestMapping("/api/v1", produces = ["application/json", "application/vnd.api+json"])
class ContentController(private val content: ContentService, private val previews: PreviewService, private val projects: ProjectRepository) {

    private suspend fun project(auth: Authentication) = projects.find(auth.projectContext().projectId) ?: throw NotFoundException("project")

    // ---- Tipos de contenido
    @GetMapping("/content-types")
    suspend fun types(auth: Authentication) = Document(content.listTypes(auth.projectContext()).map(ContentMapper::type))

    @GetMapping("/content-types/{apiId}")
    suspend fun type(auth: Authentication, @PathVariable apiId: String) = Document(ContentMapper.type(content.getType(auth.projectContext(), apiId)))

    @PostMapping("/content-types") @ResponseStatus(HttpStatus.CREATED)
    suspend fun createType(auth: Authentication, @Valid @RequestBody body: CreateContentTypeRequest) =
        Document(ContentMapper.type(content.createType(auth.projectContext(), CreateTypeCommand(body.apiId, body.name, body.description, body.kind, body.fields, body.meta, body.sortOrder))))

    /** Crea la estructura base (posts, páginas, legales, categorías) si falta. Idempotente. */
    @PostMapping("/content-types/bootstrap")
    suspend fun bootstrap(auth: Authentication) = Document(content.bootstrap(auth.projectContext()).map(ContentMapper::type))

    @DeleteMapping("/content-types/{apiId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteType(auth: Authentication, @PathVariable apiId: String) = content.deleteType(auth.projectContext(), apiId)

    @PutMapping("/content-types/{apiId}")
    suspend fun updateType(auth: Authentication, @PathVariable apiId: String, @Valid @RequestBody body: UpdateContentTypeRequest) =
        Document(ContentMapper.type(content.updateType(auth.projectContext(), apiId, body.name, body.description, body.fields, TypeSettingsCommand(body.meta, body.active, body.sortOrder, body.publicRead))))

    // ---- Entradas
    @GetMapping("/entries/{type}")
    suspend fun list(
        auth: Authentication, request: ServerHttpRequest, @PathVariable type: String,
        @RequestParam("filter[status]", required = false) status: String?,
        @RequestParam("filter[slug]", required = false) slug: String?,
        @RequestParam("filter[search]", required = false) search: String?,
        @RequestParam("sort", required = false) sort: String?,
        @RequestParam("page[number]", defaultValue = "1") page: Int,
        @RequestParam("page[size]", defaultValue = "25") size: Int,
    ): Document<*> {
        val p = project(auth)
        val st = status?.let { runCatching { EntryStatus.valueOf(it.uppercase()) }.getOrElse { throw InvalidInputException("unknown status $status") } }
        val result = content.listEntries(auth.projectContext(), type, ListEntriesCommand(st, slug, search, sort, page, size))
        return ContentMapper.page(result, Locales.resolve(request, p), p.defaultLocale)
    }

    @GetMapping("/entries/{type}/{idOrSlug}")
    suspend fun get(auth: Authentication, request: ServerHttpRequest, @PathVariable type: String, @PathVariable idOrSlug: String): Document<*> {
        val p = project(auth)
        return Document(ContentMapper.entry(content.getEntry(auth.projectContext(), type, idOrSlug), Locales.resolve(request, p), p.defaultLocale))
    }

    @PostMapping("/entries/{type}") @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(auth: Authentication, request: ServerHttpRequest, @PathVariable type: String, @Valid @RequestBody body: SaveEntryRequest): Document<*> {
        val p = project(auth)
        val locale = request.headers.getFirst("X-Locale")
        val e = content.createEntry(auth.projectContext(), type, SaveEntryCommand(body.slug, locale, body.values, body.seo))
        return Document(ContentMapper.entry(e, p.defaultLocale, p.defaultLocale))
    }

    /** Guarda los valores de UN idioma (cabecera `X-Locale`; por defecto el idioma principal del proyecto). */
    @PatchMapping("/entries/{type}/{id}")
    suspend fun update(auth: Authentication, request: ServerHttpRequest, @PathVariable type: String, @PathVariable id: UUID, @Valid @RequestBody body: SaveEntryRequest): Document<*> {
        val p = project(auth)
        val locale = request.headers.getFirst("X-Locale") ?: p.defaultLocale
        val e = content.updateEntry(auth.projectContext(), type, id, SaveEntryCommand(body.slug, locale, body.values, body.seo, body.version, body.pending))
        return Document(ContentMapper.entry(e, locale, p.defaultLocale))
    }

    @DeleteMapping("/entries/{type}/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun delete(auth: Authentication, @PathVariable type: String, @PathVariable id: UUID) {
        content.getEntry(auth.projectContext(), type, id.toString())
        content.delete(auth.projectContext(), id)
    }

    /** Publica ya o programa (`at` futuro). */
    @PostMapping("/entries/{type}/{id}/publish")
    suspend fun publish(auth: Authentication, @PathVariable type: String, @PathVariable id: UUID, @RequestBody(required = false) body: PublishRequest?): Document<*> {
        val p = project(auth)
        content.getEntry(auth.projectContext(), type, id.toString())
        return Document(ContentMapper.entry(content.publish(auth.projectContext(), id, body?.at), p.defaultLocale, p.defaultLocale))
    }

    /** Flujo editorial: DRAFT → IN_REVIEW → PUBLISHED / ARCHIVED. */
    @PostMapping("/entries/{type}/{id}/status")
    suspend fun status(auth: Authentication, @PathVariable type: String, @PathVariable id: UUID, @RequestBody body: StatusRequest): Document<*> {
        val p = project(auth)
        content.getEntry(auth.projectContext(), type, id.toString())
        return Document(ContentMapper.entry(content.changeStatus(auth.projectContext(), id, body.status), p.defaultLocale, p.defaultLocale))
    }

    /** Enlace temporal para ver la entrada en el sitio del cliente antes de publicarla. */
    @PostMapping("/entries/{type}/{id}/preview")
    suspend fun preview(auth: Authentication, @PathVariable type: String, @PathVariable id: UUID, @RequestBody(required = false) body: PreviewRequest?): Document<*> =
        Document(previews.create(auth.projectContext(), type, id.toString(), body?.locale))

    /** Descarta los cambios pendientes de una entrada publicada. */
    @DeleteMapping("/entries/{type}/{id}/pending")
    suspend fun discardPending(auth: Authentication, @PathVariable type: String, @PathVariable id: UUID): Document<*> {
        val p = project(auth)
        content.getEntry(auth.projectContext(), type, id.toString())
        return Document(ContentMapper.entry(content.discardPending(auth.projectContext(), id), p.defaultLocale, p.defaultLocale))
    }

    @GetMapping("/entries/{type}/{id}/versions")
    suspend fun versions(auth: Authentication, @PathVariable type: String, @PathVariable id: UUID): Document<*> {
        content.getEntry(auth.projectContext(), type, id.toString())
        return Document(content.versions(auth.projectContext(), id).map(ContentMapper::version))
    }

    @PostMapping("/entries/{type}/{id}/versions/{version}/restore")
    suspend fun restore(auth: Authentication, @PathVariable type: String, @PathVariable id: UUID, @PathVariable version: Int): Document<*> {
        val p = project(auth)
        content.getEntry(auth.projectContext(), type, id.toString())
        return Document(ContentMapper.entry(content.restore(auth.projectContext(), id, version), p.defaultLocale, p.defaultLocale))
    }
}
