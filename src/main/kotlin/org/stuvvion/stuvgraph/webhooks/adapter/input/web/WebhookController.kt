package org.stuvvion.stuvgraph.webhooks.adapter.input.web

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.content.adapter.input.web.Document
import org.stuvvion.stuvgraph.content.adapter.input.web.Resource
import org.stuvvion.stuvgraph.webhooks.application.WebhookService
import org.stuvvion.stuvgraph.webhooks.domain.DeliveryLog
import org.stuvvion.stuvgraph.webhooks.domain.Webhook
import org.stuvvion.stuvgraph.webhooks.domain.WebhookEvents
import org.stuvvion.stuvgraph.webhooks.domain.WebhookKind

data class WebhookAttributes(
    val name: String, val url: String, val events: Set<String>, val environment: String, val active: Boolean,
    val createdAt: Instant, val updatedAt: Instant, val secret: String? = null, val kind: WebhookKind = WebhookKind.CUSTOM,
)

data class CreateWebhookRequest(
    @field:NotBlank @field:Size(max = 120) val name: String,
    @field:NotBlank @field:Size(max = 2048) val url: String,
    /** No hace falta con `kind: DEPLOY`. */
    @field:Size(max = 20) val events: List<String> = emptyList(),
    val environment: String = "live",
    val kind: WebhookKind = WebhookKind.CUSTOM,
)

data class UpdateWebhookRequest(
    @field:Size(max = 120) val name: String? = null,
    @field:Size(max = 2048) val url: String? = null,
    @field:Size(max = 20) val events: List<String>? = null,
    val active: Boolean? = null,
)

/** Webhooks del proyecto (habilidad `webhooks:manage`; roles OWNER/ADMIN). El secreto solo se muestra al crear o rotar. */
@RestController
@RequestMapping("/api/v1/webhooks", produces = ["application/json", "application/vnd.api+json"])
class WebhookController(private val service: WebhookService) {

    private fun res(w: Webhook, secret: String? = null) =
        Resource("webhook", w.id.toString(), WebhookAttributes(w.name, w.url, w.events, w.environment, w.active, w.createdAt, w.updatedAt, secret, w.kind))

    private fun res(d: DeliveryLog) = Resource("webhook-delivery", d.id.toString(), d)

    @GetMapping("/events")
    fun events() = Document(WebhookEvents.CATALOG.toList(), mapOf("groups" to listOf("*", "entry.*", "media.*")))

    @GetMapping
    suspend fun list(auth: Authentication) = Document(service.list(auth.projectContext()).map { res(it) })

    @GetMapping("/{id}")
    suspend fun get(auth: Authentication, @PathVariable id: UUID) = Document(res(service.get(auth.projectContext(), id)))

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(auth: Authentication, @Valid @RequestBody body: CreateWebhookRequest) =
        service.create(auth.projectContext(), body.name, body.url, body.events, body.environment, body.kind).let { Document(res(it.webhook, it.secret)) }

    @PatchMapping("/{id}")
    suspend fun update(auth: Authentication, @PathVariable id: UUID, @Valid @RequestBody body: UpdateWebhookRequest) =
        Document(res(service.update(auth.projectContext(), id, body.name, body.url, body.events, body.active)))

    @PostMapping("/{id}/rotate-secret")
    suspend fun rotate(auth: Authentication, @PathVariable id: UUID) =
        service.rotateSecret(auth.projectContext(), id).let { Document(res(it.webhook, it.secret)) }

    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun delete(auth: Authentication, @PathVariable id: UUID) = service.delete(auth.projectContext(), id)

    @PostMapping("/{id}/test")
    suspend fun test(auth: Authentication, @PathVariable id: UUID) = Document(res(service.test(auth.projectContext(), id)))

    @GetMapping("/{id}/deliveries")
    suspend fun deliveries(auth: Authentication, @PathVariable id: UUID, @RequestParam(defaultValue = "50") limit: Int) =
        Document(service.deliveries(auth.projectContext(), id, limit).map { res(it) })
}
