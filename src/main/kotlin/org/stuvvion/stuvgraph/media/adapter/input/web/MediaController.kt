package org.stuvvion.stuvgraph.media.adapter.input.web

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.content.adapter.input.web.Document
import org.stuvvion.stuvgraph.content.adapter.input.web.Resource
import org.stuvvion.stuvgraph.media.application.MediaService
import org.stuvvion.stuvgraph.media.domain.Asset
import org.stuvvion.stuvgraph.media.domain.ImageVariant

data class MediaAttributes(
    val fileName: String, val mimeType: String, val size: Long, val folder: String, val title: String?, val alt: Map<String, String>,
    val url: String, val status: String, val createdAt: Instant, val updatedAt: Instant,
)

data class StartUploadRequest(
    @field:NotBlank @field:Size(max = 255) val fileName: String,
    @field:NotBlank @field:Size(max = 100) val mimeType: String,
    @field:Positive val size: Long,
    @field:Size(max = 300) val folder: String? = null,
    @field:Size(max = 200) val title: String? = null,
)

data class UpdateMediaRequest(
    @field:Size(max = 300) val folder: String? = null,
    @field:Size(max = 200) val title: String? = null,
    @field:Size(max = 20) val alt: Map<String, String>? = null,
)

/**
 * Medios. Subida en dos pasos para no pasar archivos por la API:
 * `POST /media/uploads` → PUT del archivo a `uploadUrl` (S3) con las cabeceras indicadas → `POST /media/{id}/complete`.
 * Cada archivo tiene una URL pública estable (`url`) que redirige a una URL temporal de S3.
 */
@RestController
@RequestMapping("/api/v1/media", produces = ["application/json", "application/vnd.api+json"])
class MediaController(private val media: MediaService, @Value("\${stuvgraph.media.public-base-url:}") private val publicBase: String) {

    private fun res(a: Asset) = Resource("media", a.id.toString(), MediaAttributes(
        a.fileName, a.mimeType, a.size, a.folder, a.title, a.alt, publicUrl(publicBase, a), a.status.name.lowercase(), a.createdAt, a.updatedAt,
    ))

    @PostMapping("/uploads") @ResponseStatus(HttpStatus.CREATED)
    suspend fun start(auth: Authentication, @Valid @RequestBody body: StartUploadRequest): Document<*> {
        val t = media.startUpload(auth.projectContext(), body.fileName, body.mimeType, body.size, body.folder, body.title)
        return Document(res(t.asset), mapOf("upload" to mapOf("method" to "PUT", "url" to t.uploadUrl.toString(), "headers" to t.headers, "expiresAt" to t.expiresAt)))
    }

    @PostMapping("/{id}/complete")
    suspend fun complete(auth: Authentication, @PathVariable id: UUID) = Document(res(media.completeUpload(auth.projectContext(), id)))

    @GetMapping
    suspend fun list(
        auth: Authentication,
        @RequestParam("filter[folder]", required = false) folder: String?,
        @RequestParam("filter[search]", required = false) search: String?,
        @RequestParam("page[number]", defaultValue = "1") page: Int,
        @RequestParam("page[size]", defaultValue = "25") size: Int,
    ): Document<*> {
        val p = media.list(auth.projectContext(), folder, search, page, size)
        return Document(p.items.map(::res), mapOf("page" to mapOf("number" to p.page, "size" to p.size, "total" to p.total)))
    }

    @GetMapping("/folders")
    suspend fun folders(auth: Authentication) = Document(media.folders(auth.projectContext()))

    @GetMapping("/{id}")
    suspend fun get(auth: Authentication, @PathVariable id: UUID) = Document(res(media.get(auth.projectContext(), id)))

    @PatchMapping("/{id}")
    suspend fun update(auth: Authentication, @PathVariable id: UUID, @Valid @RequestBody body: UpdateMediaRequest) =
        Document(res(media.update(auth.projectContext(), id, body.folder, body.title, body.alt)))

    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun delete(auth: Authentication, @PathVariable id: UUID) = media.delete(auth.projectContext(), id)
}

/**
 * Entrega pública sin credencial (imágenes en sitios web): redirige a una URL temporal de S3. Solo archivos listos.
 * Imágenes a medida: `w` ancho, `ar` proporción con recorte (`16:9`), `fm` formato (`auto`, `webp`, `jpg`, `png`) y `q` calidad.
 */
@RestController
@RequestMapping("/api/v1/public/media")
class PublicMediaController(private val media: MediaService) {
    /** Compatibilidad: `/storage/{id}/{archivo}` del CMS Laravel (incluidas sus conversiones) → archivo importado. */
    @GetMapping("/legacy/{legacyId}/{*path}")
    suspend fun legacy(@PathVariable legacyId: Long, @PathVariable path: String): ResponseEntity<Void> =
        redirect(media.publicLegacyDownload(legacyId, path))

    @GetMapping("/{id}", "/{id}/{fileName}")
    suspend fun file(
        @PathVariable id: UUID,
        @RequestParam(required = false) w: Int?,
        @RequestParam(required = false) ar: String?,
        @RequestParam(required = false) fm: String?,
        @RequestParam(required = false) q: Int?,
        @RequestHeader(HttpHeaders.ACCEPT, required = false) accept: String?,
    ): ResponseEntity<Void> {
        val webp = accept?.contains("image/webp") == true
        return redirect(media.publicImage(id) { mime -> ImageVariant.of(mime, w, ar, fm, q, webp) }, varyByAccept = fm.equals("auto", ignoreCase = true))
    }

    private fun redirect(to: URI, varyByAccept: Boolean = false): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.FOUND).location(to)
            .apply { if (varyByAccept) varyBy(HttpHeaders.ACCEPT) }
            .cacheControl(CacheControl.maxAge(Duration.ofMinutes(50)).cachePublic()).build()
}

fun publicUrl(base: String, a: Asset): String = base.trimEnd('/') + "/api/v1/public/media/${a.id}/${a.fileName}"
