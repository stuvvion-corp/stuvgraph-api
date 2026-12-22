package org.stuvvion.stuvgraph.observability.adapter.input.web

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.core.io.ClassPathResource
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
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
import org.stuvvion.stuvgraph.observability.application.IngestResult
import org.stuvvion.stuvgraph.observability.application.WebAnalyticsService
import org.stuvvion.stuvgraph.observability.domain.Period
import org.stuvvion.stuvgraph.observability.domain.RawEvent
import org.stuvvion.stuvgraph.observability.domain.Site
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import tools.jackson.core.JacksonException
import tools.jackson.core.type.TypeReference

data class SiteAttributes(val name: String, val domain: String, val siteKey: String, val createdAt: Instant, val lastSeenAt: Instant?)
data class CreateSiteRequest(@field:NotBlank @field:Size(max = 120) val name: String, @field:NotBlank @field:Size(max = 2048) val domain: String)

/** Sitios del cliente y sus visitas y Web Vitals (`observability:read`; crear y borrar, `observability:manage`; roles OWNER/ADMIN). */
@RestController
@RequestMapping("/api/v1/observability", produces = ["application/json", "application/vnd.api+json"])
class WebAnalyticsController(private val service: WebAnalyticsService) {

    private fun res(s: Site) = Resource("observability-site", s.id.toString(), SiteAttributes(s.name, s.domain, s.siteKey, s.createdAt, s.lastSeenAt))

    @GetMapping("/web")
    suspend fun overview(auth: Authentication, @RequestParam(required = false) period: String?, @RequestParam(required = false) site: UUID?) =
        service.overview(auth.projectContext(), Period.of(period), site).let { Document(Resource("observability-web", it.period, it)) }

    @GetMapping("/sites")
    suspend fun sites(auth: Authentication) = Document(service.sites(auth.projectContext()).map(::res))

    @PostMapping("/sites") @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(auth: Authentication, @Valid @RequestBody body: CreateSiteRequest) = Document(res(service.createSite(auth.projectContext(), body.name, body.domain)))

    @DeleteMapping("/sites/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun delete(auth: Authentication, @PathVariable id: UUID) = service.deleteSite(auth.projectContext(), id)
}

/** Lo que usa el navegador del visitante. Sin credencial ni cookies: por eso `Access-Control-Allow-Origin: *` no expone nada. */
@RestController
@RequestMapping("/api/v1/public/observability")
class WebAnalyticsPublicController(private val service: WebAnalyticsService) {
    private class Batch(val site: String? = null, val events: List<RawEvent>? = null)

    private val sdk = ClassPathResource("observability/sdk.js").getContentAsByteArray()

    @GetMapping("/sdk.js", produces = ["application/javascript"])
    fun sdk(): ResponseEntity<ByteArray> = ResponseEntity.ok().contentType(MediaType("application", "javascript", Charsets.UTF_8))
        .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePublic()).header(ALLOW_ORIGIN, "*").body(sdk)

    /** El cuerpo es JSON enviado como `text/plain`, para que el navegador no haga una petición previa. */
    @PostMapping("/events")
    suspend fun events(@RequestHeader("Origin", required = false) origin: String?, @RequestBody body: String): ResponseEntity<Void> {
        if (body.length > MAX_BODY) return answer(HttpStatus.CONTENT_TOO_LARGE)
        val batch = try { JsonCodec.read(body, BATCH) } catch (e: JacksonException) { return answer(HttpStatus.BAD_REQUEST) }
        val host = origin?.let { runCatching { URI(it).host }.getOrNull() }
        return answer(when (service.ingest(batch.site, host, batch.events.orEmpty())) {
            IngestResult.ACCEPTED -> HttpStatus.ACCEPTED
            IngestResult.UNKNOWN_SITE -> HttpStatus.UNAUTHORIZED
            IngestResult.WRONG_ORIGIN -> HttpStatus.FORBIDDEN
            IngestResult.TOO_MANY -> HttpStatus.TOO_MANY_REQUESTS
        })
    }

    private fun answer(status: HttpStatus): ResponseEntity<Void> = ResponseEntity.status(status).header(ALLOW_ORIGIN, "*").build()

    private companion object {
        const val ALLOW_ORIGIN = "Access-Control-Allow-Origin"
        const val MAX_BODY = 65_536
        val BATCH = object : TypeReference<Batch>() {}
    }
}
