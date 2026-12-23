package org.stuvvion.stuvgraph.webhooks.application

import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.slf4j.LoggerFactory
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.outbox.application.OutboxEvent
import org.stuvvion.stuvgraph.outbox.application.OutboxHandler
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.SecretCipher
import org.stuvvion.stuvgraph.webhooks.domain.DeliveryLog
import org.stuvvion.stuvgraph.webhooks.domain.SlackMessage
import org.stuvvion.stuvgraph.webhooks.domain.Webhook
import org.stuvvion.stuvgraph.webhooks.domain.WebhookEvents
import org.stuvvion.stuvgraph.webhooks.domain.WebhookKind
import org.stuvvion.stuvgraph.webhooks.domain.WebhookSignature
import org.stuvvion.stuvgraph.webhooks.domain.WebhookUrlPolicy

// ---------------------------------------------------------------- Puertos
interface WebhookRepository {
    suspend fun list(projectId: UUID): List<Webhook>
    suspend fun find(projectId: UUID, id: UUID): Webhook?
    suspend fun insert(projectId: UUID, name: String, url: String, events: Set<String>, environment: String, secretEnc: String, kind: WebhookKind): Webhook
    suspend fun update(projectId: UUID, id: UUID, name: String, url: String, events: Set<String>, active: Boolean): Webhook?
    suspend fun rotateSecret(projectId: UUID, id: UUID, secretEnc: String): Boolean
    suspend fun delete(projectId: UUID, id: UUID): Boolean
    suspend fun activeOf(projectId: UUID): List<Webhook>
    /** Secreto cifrado y URL actual (solo para el repartidor). */
    suspend fun target(id: UUID): WebhookTarget?
}

data class WebhookTarget(val url: String, val environment: String, val secretEnc: String, val active: Boolean, val kind: WebhookKind = WebhookKind.CUSTOM)

data class PendingDelivery(val id: UUID, val webhookId: UUID, val projectId: UUID, val eventType: String, val payload: Map<String, Any?>, val attempts: Int, val createdAt: Instant)

interface DeliveryRepository {
    /** Idempotente por (webhook, evento). `lockFor` reserva la fila para quien la crea (entrega inmediata de pruebas). */
    suspend fun enqueue(webhookId: UUID, projectId: UUID, eventId: UUID, eventType: String, payload: Map<String, Any?>, lockFor: Duration? = null): PendingDelivery?
    /** Como [enqueue] pero con espera, y sin crear otra si ya hay una sin enviar: una tanda de cambios es un solo aviso. */
    suspend fun enqueueOnce(webhookId: UUID, projectId: UUID, eventId: UUID, eventType: String, payload: Map<String, Any?>, delay: Duration)
    suspend fun claim(limit: Int, lease: Duration): List<PendingDelivery>
    suspend fun succeeded(id: UUID, responseCode: Int)
    suspend fun failed(id: UUID, responseCode: Int?, error: String, retryIn: Duration?)
    suspend fun recent(projectId: UUID, webhookId: UUID, limit: Int): List<DeliveryLog>
}

/** POST al destino. Devuelve el código HTTP; lanza si no hubo respuesta (DNS, conexión, timeout, destino interno). */
fun interface WebhookSender {
    suspend fun post(url: String, headers: Map<String, String>, body: ByteArray): Int
}

fun interface PayloadWriter {
    fun write(value: Map<String, Any?>): ByteArray
}

/** Límite del plan (Management) para el número de webhooks. Lanza `EntitlementException` si no se puede. */
fun interface WebhookLimits {
    suspend fun checkCanCreateWebhook(organizationId: UUID)
}

// ---------------------------------------------------------------- Casos de uso
const val WEBHOOKS_MANAGE = "webhooks:manage"

data class CreatedWebhook(val webhook: Webhook, val secret: String)

class WebhookService(
    private val webhooks: WebhookRepository,
    private val deliveries: DeliveryRepository,
    private val cipher: SecretCipher,
    private val dispatcher: WebhookDispatcher,
    private val limits: WebhookLimits,
    private val allowInternalTargets: Boolean = false,
    private val random: SecureRandom = SecureRandom(),
) {
    suspend fun list(ctx: ProjectContext): List<Webhook> { ctx.require(WEBHOOKS_MANAGE); return webhooks.list(ctx.projectId) }

    suspend fun get(ctx: ProjectContext, id: UUID): Webhook { ctx.require(WEBHOOKS_MANAGE); return webhooks.find(ctx.projectId, id) ?: throw NotFoundException("webhook") }

    /** El secreto se devuelve UNA vez, al crear (o al rotarlo). */
    suspend fun create(ctx: ProjectContext, name: String, url: String, events: Collection<String>, environment: String = "live", kind: WebhookKind = WebhookKind.CUSTOM): CreatedWebhook {
        ctx.require(WEBHOOKS_MANAGE)
        if (environment !in setOf("live", "test")) throw InvalidInputException("invalid environment", mapOf("environment" to "live or test"))
        val cleanName = name.trim().ifEmpty { throw InvalidInputException("name required", mapOf("name" to "required")) }
        val target = WebhookUrlPolicy.check(url, allowInternalTargets)
        // Un despliegue atiende a todo lo que cambia el sitio: elegir eventos sueltos solo daría páginas sin actualizar.
        val subscribed = if (kind == WebhookKind.DEPLOY) setOf("entry.*") else WebhookEvents.validate(events)
        limits.checkCanCreateWebhook(ctx.organizationId)
        val secret = newSecret()
        val w = webhooks.insert(ctx.projectId, cleanName, target, subscribed, environment, cipher.encrypt(secret), kind)
        return CreatedWebhook(w, secret)
    }

    suspend fun update(ctx: ProjectContext, id: UUID, name: String?, url: String?, events: Collection<String>?, active: Boolean?): Webhook {
        val current = get(ctx, id)
        return webhooks.update(
            ctx.projectId, id, name?.trim()?.ifEmpty { null } ?: current.name,
            url?.let { WebhookUrlPolicy.check(it, allowInternalTargets) } ?: current.url,
            events?.takeIf { current.kind != WebhookKind.DEPLOY }?.let { WebhookEvents.validate(it) } ?: current.events, active ?: current.active,
        ) ?: throw NotFoundException("webhook")
    }

    suspend fun rotateSecret(ctx: ProjectContext, id: UUID): CreatedWebhook {
        val w = get(ctx, id)
        val secret = newSecret()
        if (!webhooks.rotateSecret(ctx.projectId, id, cipher.encrypt(secret))) throw NotFoundException("webhook")
        return CreatedWebhook(w, secret)
    }

    suspend fun delete(ctx: ProjectContext, id: UUID) {
        ctx.require(WEBHOOKS_MANAGE)
        if (!webhooks.delete(ctx.projectId, id)) throw NotFoundException("webhook")
    }

    suspend fun deliveries(ctx: ProjectContext, id: UUID, limit: Int = 50): List<DeliveryLog> {
        get(ctx, id)
        return deliveries.recent(ctx.projectId, id, limit.coerceIn(1, 200))
    }

    /** Envía un evento `webhook.test` ahora y devuelve el resultado de ese intento (queda en el registro). */
    suspend fun test(ctx: ProjectContext, id: UUID): DeliveryLog {
        val w = get(ctx, id)
        val pending = deliveries.enqueue(w.id, ctx.projectId, UUID.randomUUID(), WebhookEvents.TEST, mapOf("id" to w.id.toString(), "type" to "webhook"), Duration.ofMinutes(1))
            ?: throw IllegalStateException("test delivery not created")
        return dispatcher.deliver(pending)
    }

    private fun newSecret(): String = "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
}

/** Del outbox a una entrega por webhook suscrito. Reintentar el evento no duplica entregas (UNIQUE webhook+evento). */
class WebhookFanoutHandler(private val webhooks: WebhookRepository, private val deliveries: DeliveryRepository) : OutboxHandler {
    override suspend fun handle(event: OutboxEvent) {
        if (event.type !in WebhookEvents.CATALOG) return
        val payload = mapOf(
            "id" to (event.payload["entryId"] ?: event.payload["id"]),
            "type" to (event.payload["contentType"] ?: event.type.substringBefore('.')),
            "attributes" to event.payload.filterKeys { it !in setOf("entryId", "id", "contentType") },
        )
        for (w in webhooks.activeOf(event.projectId)) {
            if (!WebhookEvents.matches(w.events, event.type) || !w.kind.wants(event.type, event.payload)) continue
            if (w.kind == WebhookKind.DEPLOY) deliveries.enqueueOnce(w.id, event.projectId, event.id, event.type, payload, DEPLOY_DELAY)
            else deliveries.enqueue(w.id, event.projectId, event.id, event.type, payload)
        }
    }
}

/** Espera antes de pedir un despliegue: publicar 50 entradas seguidas es un solo despliegue. */
private val DEPLOY_DELAY: Duration = Duration.ofSeconds(20)

class WebhookDispatcher(
    private val webhooks: WebhookRepository,
    private val deliveries: DeliveryRepository,
    private val cipher: SecretCipher,
    private val sender: WebhookSender,
    private val json: PayloadWriter,
    private val clock: Clock,
    private val maxAttempts: Int = 8,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    suspend fun dispatchOnce(batch: Int = 20): Int {
        val pending = deliveries.claim(batch, Duration.ofSeconds(60))
        pending.forEach { deliver(it) }
        return pending.size
    }

    /** Un intento. 2xx = entregado; cualquier otra cosa se reintenta con espera exponencial (máx. 1 h) hasta `maxAttempts`. */
    suspend fun deliver(d: PendingDelivery): DeliveryLog {
        val target = webhooks.target(d.webhookId)
        if (target == null || !target.active) {
            deliveries.failed(d.id, null, "webhook inactive or deleted", null)
            return log(d, false, null, "webhook inactive or deleted", null)
        }
        val now = clock.instant()
        if (target.kind != WebhookKind.CUSTOM) {
            val body = if (target.kind == WebhookKind.SLACK) mapOf("text" to SlackMessage.of(d.eventType, d.payload)) else emptyMap()
            return send(d, target.url, mapOf("Content-Type" to "application/json", "User-Agent" to USER_AGENT), json.write(body))
        }
        val body = json.write(mapOf("id" to d.id.toString(), "event" to d.eventType, "environment" to target.environment, "payload" to d.payload, "sent_at" to now.toString()))
        val secret = cipher.decrypt(target.secretEnc)
        val headers = mapOf(
            "Content-Type" to "application/json",
            "User-Agent" to USER_AGENT,
            "X-CMS-Signature" to WebhookSignature.hex(secret, body),
            "X-CMS-Event" to d.eventType,
            "X-CMS-Delivery" to d.id.toString(),
            "X-CMS-Environment" to target.environment,
            "X-Stuvgraph-Signature" to WebhookSignature.timestamped(secret, now.epochSecond, body),
        )
        return send(d, target.url, headers, body)
    }

    private suspend fun send(d: PendingDelivery, url: String, headers: Map<String, String>, body: ByteArray): DeliveryLog {
        val attempt = d.attempts + 1
        val retry = if (attempt >= maxAttempts) null else Duration.ofSeconds(minOf(3600L, 30L shl (attempt - 1).coerceAtMost(7)))
        return try {
            val code = sender.post(url, headers, body)
            if (code in 200..299) { deliveries.succeeded(d.id, code); log(d, true, code, null, null) }
            else { deliveries.failed(d.id, code, "HTTP $code", retry); log(d, false, code, "HTTP $code", retry) }
        } catch (e: Exception) {
            val reason = (e.message ?: e.javaClass.simpleName).take(200)
            this.log.info("webhook delivery {} attempt {} failed: {}", d.id, attempt, e.javaClass.simpleName)
            deliveries.failed(d.id, null, reason, retry)
            log(d, false, null, reason, retry)
        }
    }

    private fun log(d: PendingDelivery, ok: Boolean, code: Int?, error: String?, retry: Duration?) =
        DeliveryLog(d.id, d.eventType, d.attempts + 1, ok, code, error, retry?.let { clock.instant().plus(it) }, d.createdAt)

    private companion object { const val USER_AGENT = "StuvGraph-Webhooks/2" }
}
