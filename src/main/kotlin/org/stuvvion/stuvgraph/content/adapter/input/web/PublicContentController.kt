package org.stuvvion.stuvgraph.content.adapter.input.web

import com.github.benmanes.caffeine.cache.Caffeine
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.application.ProjectRef
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.experiments.application.ExperimentService
import org.stuvvion.stuvgraph.experiments.domain.Experiment
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

/**
 * Lectura pública y cacheable de lo publicado, sin clave API, solo de los tipos marcados con `publicRead`.
 * Todo va en la URL (también el idioma) para que el navegador y cualquier CDN guarden la respuesta: 1 minuto como fresca y
 * hasta 1 hora mientras se renueva en segundo plano. `ETag` evita volver a descargar lo que no cambió.
 */
@RestController
@RequestMapping("/api/v1/public/content/{projectId}", produces = [MediaType.APPLICATION_JSON_VALUE])
class PublicContentController(private val content: ContentService, private val projects: ProjectRepository, private val experiments: ExperimentService) {

    private class Cached(val body: ByteArray, val etag: String)

    /** Absorbe los picos: las peticiones iguales no llegan a la base de datos. */
    private val cache = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(15)).maximumWeight(16L * 1024 * 1024)
        .weigher { k: String, v: Cached -> k.length + v.body.size }.build<String, Cached>()

    @GetMapping("/{type}")
    suspend fun list(
        @PathVariable projectId: UUID, @PathVariable type: String,
        @RequestParam(required = false) locale: String?,
        @RequestParam("filter[slug]", required = false) slug: String?,
        @RequestParam("sort", defaultValue = "-publishedAt") sort: String,
        @RequestParam("page[number]", defaultValue = "1") page: Int,
        @RequestParam("page[size]", defaultValue = "25") size: Int,
    ): ResponseEntity<ByteArray> = respond(listOf(projectId, type, locale, slug, sort, page, size)) {
        val p = project(projectId)
        ContentMapper.page(content.listPublic(p, type, ListEntriesCommand(null, slug, null, sort, page, size)), Locales.exact(locale, p), p.defaultLocale)
    }

    @GetMapping("/{type}/{idOrSlug}")
    suspend fun get(
        @PathVariable projectId: UUID, @PathVariable type: String, @PathVariable idOrSlug: String, @RequestParam(required = false) locale: String?,
    ): ResponseEntity<ByteArray> = respond(listOf(projectId, type, idOrSlug, locale)) {
        val p = project(projectId)
        val entry = content.getPublic(p, type, idOrSlug)
        val target = Locales.exact(locale, p)
        Document(ContentMapper.entry(entry, target, p.defaultLocale), experiments.runningFor(p.id, entry.id)?.let { mapOf("experiment" to variants(it, target, p.defaultLocale)) })
    }

    /** Todas las variantes, para que la respuesta siga siendo la misma para todos y se pueda guardar en caché: elige el sitio. */
    private fun variants(e: Experiment, locale: String, defaultLocale: String) = mapOf(
        "id" to e.id, "goal" to e.goal,
        "variants" to e.variants.map { v -> mapOf("key" to v.key, "weight" to v.weight, "values" to v.values[defaultLocale].orEmpty() + (if (locale == defaultLocale) emptyMap() else v.values[locale].orEmpty())) },
    )

    private suspend fun project(id: UUID): ProjectRef = projects.find(id) ?: throw NotFoundException("project")

    private suspend fun respond(key: List<Any?>, load: suspend () -> Document<*>): ResponseEntity<ByteArray> {
        val id = key.joinToString("\u0000")
        val hit = cache.getIfPresent(id) ?: JsonCodec.mapper.writeValueAsBytes(load()).let { body ->
            Cached(body, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body), 0, 16)).also { cache.put(id, it) }
        }
        return ResponseEntity.ok().eTag(hit.etag).contentType(MediaType.APPLICATION_JSON)
            .cacheControl(CacheControl.maxAge(Duration.ofMinutes(1)).cachePublic().staleWhileRevalidate(Duration.ofHours(1)).staleIfError(Duration.ofDays(1)))
            .body(hit.body)
    }
}
