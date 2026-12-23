package org.stuvvion.stuvgraph.ai.adapter.input.web

import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerSentEvent
import org.springframework.http.codec.multipart.FilePart
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import kotlinx.coroutines.reactor.awaitSingle
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.ai.application.AiService
import org.stuvvion.stuvgraph.ai.application.SemanticSearchService
import org.stuvvion.stuvgraph.ai.domain.ImageInput
import org.stuvvion.stuvgraph.ai.domain.RewriteStyle
import org.stuvvion.stuvgraph.ai.domain.TextFormat
import org.stuvvion.stuvgraph.content.adapter.input.web.ContentMapper
import org.stuvvion.stuvgraph.content.adapter.input.web.Document
import org.stuvvion.stuvgraph.content.adapter.input.web.Locales
import org.stuvvion.stuvgraph.media.application.MediaService
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

data class GenerateRequest(
    @field:NotBlank @field:Size(max = 20_000) val brief: String,
    @field:Size(max = 10) val locale: String? = null,
    @field:Size(max = 60) val tone: String? = null,
    @field:Min(50) @field:Max(2_000) val maxWords: Int = 600,
    /** Si se indica, la IA propone valores para los campos de texto de ese tipo de contenido. */
    @field:Size(max = 64) val contentType: String? = null,
    /** Formato del texto generado cuando no se indica `contentType`: usa HTML para campos de texto enriquecido. */
    val format: TextFormat = TextFormat.MARKDOWN,
)
data class RewriteRequest(@field:NotBlank @field:Size(max = 20_000) val text: String, val style: RewriteStyle, @field:Size(max = 10) val locale: String? = null)
data class TranslateRequest(@field:Size(min = 1, max = 50) val values: Map<String, String>, @field:NotBlank val from: String, @field:NotBlank val to: String)
data class SeoRequest(@field:NotBlank @field:Size(max = 300) val title: String, @field:NotBlank @field:Size(max = 20_000) val body: String, @field:Size(max = 10) val locale: String? = null)
data class AddCreditsRequest(@field:Min(1) val tokens: Long, @field:NotBlank val kind: String, @field:Size(max = 500) val note: String? = null)
data class OverageRequest(@field:NotBlank val mode: String)
data class ContentModelRequest(@field:NotBlank @field:Size(max = 2_000) val description: String)

/** IA de contenido (Amazon Bedrock). Todas las respuestas son borradores con el id de generación para auditoría. */
@RestController
@RequestMapping("/api/v1")
class AiController(private val ai: AiService, private val search: SemanticSearchService, private val projects: ProjectRepository, private val media: MediaService) {

    private suspend fun defaultLocale(auth: Authentication) = projects.find(auth.projectContext().projectId)?.defaultLocale ?: throw NotFoundException("project")

    @PostMapping("/ai/generate")
    suspend fun generate(auth: Authentication, @Valid @RequestBody body: GenerateRequest): Any {
        val ctx = auth.projectContext()
        val locale = body.locale ?: defaultLocale(auth)
        return if (body.contentType != null) ai.generateEntry(ctx, body.contentType, body.brief, locale, body.tone)
        else ai.generate(ctx, body.brief, locale, body.tone, body.maxWords, body.format)
    }

    @PostMapping("/ai/generate/stream", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    suspend fun generateStream(auth: Authentication, @Valid @RequestBody body: GenerateRequest): Flow<ServerSentEvent<String>> {
        val locale = body.locale ?: defaultLocale(auth)
        return ai.generateStream(auth.projectContext(), body.brief, locale, body.tone, body.maxWords).map { ServerSentEvent.builder(it).event("delta").build() }
    }

    @PostMapping("/ai/rewrite")
    suspend fun rewrite(auth: Authentication, @Valid @RequestBody body: RewriteRequest) =
        ai.rewrite(auth.projectContext(), body.text, body.style, body.locale ?: defaultLocale(auth))

    @PostMapping("/ai/translate")
    suspend fun translate(auth: Authentication, @Valid @RequestBody body: TranslateRequest) =
        ai.translate(auth.projectContext(), body.values, body.from, body.to)

    @GetMapping("/ai/credits")
    suspend fun credits(auth: Authentication) = ai.credits(auth.projectContext())

    @PostMapping("/ai/credits")
    suspend fun addCredits(auth: Authentication, @Valid @RequestBody body: AddCreditsRequest): Any {
        ai.addCredits(auth.projectContext(), body.tokens, body.kind, body.note)
        return ai.credits(auth.projectContext())
    }

    @PutMapping("/ai/credits/overage")
    suspend fun overage(auth: Authentication, @Valid @RequestBody body: OverageRequest): Any {
        ai.setOverageMode(auth.projectContext(), body.mode)
        return ai.credits(auth.projectContext())
    }

    @PostMapping("/ai/seo")
    suspend fun seo(auth: Authentication, @Valid @RequestBody body: SeoRequest) =
        ai.seo(auth.projectContext(), body.title, body.body, body.locale ?: defaultLocale(auth))

    @PostMapping("/ai/alt-text", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    suspend fun altText(auth: Authentication, @RequestPart("image") image: FilePart, @RequestParam(required = false) locale: String?): Any {
        val mime = image.headers().contentType?.toString() ?: throw InvalidInputException("image content type is required")
        val joined = DataBufferUtils.join(image.content(), AiService.MAX_IMAGE_BYTES + 1).awaitSingle()
        val bytes = ByteArray(joined.readableByteCount()).also { joined.read(it); DataBufferUtils.release(joined) }
        return ai.altText(auth.projectContext(), ImageInput(bytes, mime), locale ?: defaultLocale(auth))
    }

    /** Texto alternativo de un archivo de la biblioteca. No lo guarda: se acepta con `PATCH /media/{id}`. */
    @PostMapping("/media/{id}/alt-text")
    suspend fun mediaAltText(auth: Authentication, @PathVariable id: UUID, @RequestParam(required = false) locale: String?): Any {
        val ctx = auth.projectContext()
        val target = locale ?: defaultLocale(auth)
        ai.guard(ctx)
        val file = media.image(ctx, id, AiService.MAX_IMAGE_BYTES)
        return ai.altText(ctx, ImageInput(file.bytes, file.mimeType), target)
    }

    @PostMapping("/ai/content-model")
    suspend fun contentModel(auth: Authentication, @Valid @RequestBody body: ContentModelRequest) = ai.proposeContentType(auth.projectContext(), body.description)

    /** Búsqueda semántica sobre contenido publicado. */
    @GetMapping("/search")
    suspend fun search(
        auth: Authentication, request: ServerHttpRequest,
        @RequestParam q: String, @RequestParam(required = false) type: String?, @RequestParam(defaultValue = "10") limit: Int,
    ): Document<*> {
        val p = projects.find(auth.projectContext().projectId) ?: throw NotFoundException("project")
        val locale = Locales.resolve(request, p)
        val hits = search.search(auth.projectContext(), q, type, locale, limit)
        return Document(hits.map { ContentMapper.entry(it.entry, locale, p.defaultLocale) }, mapOf("scores" to hits.map { it.score }))
    }

    @GetMapping("/entries/{type}/{id}/related")
    suspend fun related(auth: Authentication, request: ServerHttpRequest, @PathVariable type: String, @PathVariable id: UUID, @RequestParam(defaultValue = "5") limit: Int): Document<*> {
        val p = projects.find(auth.projectContext().projectId) ?: throw NotFoundException("project")
        val locale = Locales.resolve(request, p)
        val hits = search.related(auth.projectContext(), id, locale, limit)
        return Document(hits.map { ContentMapper.entry(it.entry, locale, p.defaultLocale) }, mapOf("scores" to hits.map { it.score }))
    }
}
