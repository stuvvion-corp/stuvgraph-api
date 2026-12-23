package org.stuvvion.stuvgraph

import java.net.InetAddress
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.outbox.application.OutboxEvent
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import org.stuvvion.stuvgraph.shared.adapter.output.crypto.AesGcmSecretCipher
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException
import org.stuvvion.stuvgraph.support.MutableClock
import org.stuvvion.stuvgraph.support.NoLimits
import org.stuvvion.stuvgraph.webhooks.application.DeliveryRepository
import org.stuvvion.stuvgraph.webhooks.application.PendingDelivery
import org.stuvvion.stuvgraph.webhooks.application.WebhookDispatcher
import org.stuvvion.stuvgraph.webhooks.application.WebhookFanoutHandler
import org.stuvvion.stuvgraph.webhooks.application.WebhookRepository
import org.stuvvion.stuvgraph.webhooks.application.WebhookSender
import org.stuvvion.stuvgraph.webhooks.application.WebhookService
import org.stuvvion.stuvgraph.webhooks.application.WebhookTarget
import org.stuvvion.stuvgraph.webhooks.domain.DeliveryLog
import org.stuvvion.stuvgraph.webhooks.domain.Webhook
import org.stuvvion.stuvgraph.webhooks.domain.WebhookEvents
import org.stuvvion.stuvgraph.webhooks.domain.WebhookKind
import org.stuvvion.stuvgraph.webhooks.domain.WebhookSignature
import org.stuvvion.stuvgraph.webhooks.domain.WebhookUrlPolicy

class FakeWebhooks : WebhookRepository {
    val items = mutableMapOf<UUID, Pair<Webhook, String>>()
    override suspend fun list(projectId: UUID) = items.values.map { it.first }.filter { it.projectId == projectId }
    override suspend fun find(projectId: UUID, id: UUID) = items[id]?.first?.takeIf { it.projectId == projectId }
    override suspend fun insert(projectId: UUID, name: String, url: String, events: Set<String>, environment: String, secretEnc: String, kind: WebhookKind): Webhook {
        val w = Webhook(UUID.randomUUID(), projectId, name, url, events, environment, true, Instant.EPOCH, Instant.EPOCH, kind)
        items[w.id] = w to secretEnc; return w
    }
    override suspend fun update(projectId: UUID, id: UUID, name: String, url: String, events: Set<String>, active: Boolean): Webhook? {
        val (w, s) = items[id]?.takeIf { it.first.projectId == projectId } ?: return null
        return w.copy(name = name, url = url, events = events, active = active).also { items[id] = it to s }
    }
    override suspend fun rotateSecret(projectId: UUID, id: UUID, secretEnc: String) =
        (find(projectId, id) != null).also { if (it) items[id] = items[id]!!.first to secretEnc }
    override suspend fun delete(projectId: UUID, id: UUID) = (find(projectId, id) != null).also { if (it) items.remove(id) }
    override suspend fun activeOf(projectId: UUID) = list(projectId).filter { it.active }
    override suspend fun target(id: UUID) = items[id]?.let { (w, s) -> WebhookTarget(w.url, w.environment, s, w.active, w.kind) }
}

class FakeDeliveries : DeliveryRepository {
    data class Row(val d: PendingDelivery, val eventId: UUID, var attempts: Int = 0, var delivered: Boolean = false, var code: Int? = null, var error: String? = null, var retry: Duration? = null)
    val rows = mutableListOf<Row>()
    override suspend fun enqueue(webhookId: UUID, projectId: UUID, eventId: UUID, eventType: String, payload: Map<String, Any?>, lockFor: Duration?): PendingDelivery? {
        if (rows.any { it.d.webhookId == webhookId && it.eventId == eventId }) return null
        val d = PendingDelivery(UUID.randomUUID(), webhookId, projectId, eventType, payload, 0, Instant.EPOCH)
        rows += Row(d, eventId); return d
    }
    override suspend fun enqueueOnce(webhookId: UUID, projectId: UUID, eventId: UUID, eventType: String, payload: Map<String, Any?>, delay: Duration) {
        if (rows.none { it.d.webhookId == webhookId && it.attempts == 0 }) enqueue(webhookId, projectId, eventId, eventType, payload, null)
    }
    override suspend fun claim(limit: Int, lease: Duration) = rows.filter { !it.delivered && (it.attempts == 0 || it.retry != null) }.take(limit).map { it.d.copy(attempts = it.attempts) }
    override suspend fun succeeded(id: UUID, responseCode: Int) { rows.first { it.d.id == id }.apply { attempts++; delivered = true; code = responseCode } }
    override suspend fun failed(id: UUID, responseCode: Int?, error: String, retryIn: Duration?) { rows.first { it.d.id == id }.apply { attempts++; code = responseCode; this.error = error; retry = retryIn } }
    override suspend fun recent(projectId: UUID, webhookId: UUID, limit: Int) = rows.filter { it.d.webhookId == webhookId }.map {
        DeliveryLog(it.d.id, it.d.eventType, it.attempts, it.delivered, it.code, it.error, null, it.d.createdAt)
    }
}

class RecordingSender(var status: Int = 200, var fail: Boolean = false) : WebhookSender {
    data class Call(val url: String, val headers: Map<String, String>, val body: ByteArray)
    val calls = mutableListOf<Call>()
    override suspend fun post(url: String, headers: Map<String, String>, body: ByteArray): Int {
        calls += Call(url, headers, body)
        if (fail) throw java.net.ConnectException("refused")
        return status
    }
}

class WebhooksTest {
    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val cipher = AesGcmSecretCipher(key)
    private val clock = MutableClock()
    private val repo = FakeWebhooks()
    private val deliveries = FakeDeliveries()
    private val sender = RecordingSender()
    private val dispatcher = WebhookDispatcher(repo, deliveries, cipher, sender, { JsonCodec.mapper.writeValueAsBytes(it) }, clock)
    private val service = WebhookService(repo, deliveries, cipher, dispatcher, NoLimits)
    private val project = UUID.randomUUID()
    private val admin = ProjectContext(project, UUID.randomUUID(), "u", setOf("*"))

    @Test fun `url policy blocks internal targets and plain http`() {
        assertEquals("https://hooks.example.com/x", WebhookUrlPolicy.check("https://hooks.example.com/x"))
        listOf("http://hooks.example.com", "https://localhost/x", "https://169.254.169.254/latest", "https://10.0.0.5", "https://[::1]/",
            "https://user:pw@example.com", "ftp://example.com", "https://127.0.0.1", "https://100.64.1.1", "https://metadata.google.internal")
            .forEach { assertFailsWith<InvalidInputException>(it) { WebhookUrlPolicy.check(it) } }
        assertEquals("http://localhost:9000/h", WebhookUrlPolicy.check("http://localhost:9000/h", allowInternal = true))
        assertFalse(WebhookUrlPolicy.isPublic(InetAddress.getByName("::ffff:10.0.0.1")))
        assertTrue(WebhookUrlPolicy.isPublic(InetAddress.getByName("1.1.1.1")))
    }

    @Test fun `event subscriptions support groups and reject unknown events`() {
        assertTrue(WebhookEvents.matches(setOf("entry.*"), "entry.published"))
        assertTrue(WebhookEvents.matches(setOf("*"), "media.uploaded"))
        assertFalse(WebhookEvents.matches(setOf("entry.created"), "entry.updated"))
        assertFailsWith<InvalidInputException> { WebhookEvents.validate(listOf("post.created")) }
        assertFailsWith<InvalidInputException> { WebhookEvents.validate(emptyList()) }
    }

    @Test fun `deploy hooks fire once per batch and only when the public site changes`() = runBlocking<Unit> {
        service.create(admin, "Vercel", "https://api.vercel.com/v1/integrations/deploy/x", emptyList(), kind = WebhookKind.DEPLOY)
        val fanout = WebhookFanoutHandler(repo, deliveries)
        suspend fun event(type: String, live: Boolean) = fanout.handle(OutboxEvent(UUID.randomUUID(), project, type, mapOf("entryId" to "1", "contentType" to "post", "live" to live), 0))
        event("entry.created", false); event("entry.updated", false); event("entry.deleted", false)
        assertEquals(0, deliveries.rows.size)
        event("entry.published", true); event("entry.updated", true); event("entry.published", true)
        assertEquals(1, deliveries.rows.size)
        dispatcher.dispatchOnce()
        assertEquals("{}", String(sender.calls.single().body))
        assertTrue(sender.calls.single().headers.keys.none { it.startsWith("X-") })
        event("entry.unpublished", false)
        assertEquals(2, deliveries.rows.size)
    }

    @Test fun `slack gets a readable message that cannot mention the channel`() = runBlocking<Unit> {
        service.create(admin, "Equipo", "https://hooks.slack.com/services/x", listOf("entry.review_requested"), kind = WebhookKind.SLACK)
        WebhookFanoutHandler(repo, deliveries).handle(OutboxEvent(UUID.randomUUID(), project, "entry.review_requested", mapOf("entryId" to "1", "contentType" to "post", "title" to "Hola <!channel> & más"), 0))
        dispatcher.dispatchOnce()
        assertEquals("""{"text":"Ready for review: *Hola &lt;!channel&gt; &amp; más* (post)"}""", String(sender.calls.single().body))
    }

    @Test fun `secrets are encrypted with a random iv and need the key`() {
        val a = cipher.encrypt("whsec_x"); val b = cipher.encrypt("whsec_x")
        assertNotEquals(a, b); assertEquals("whsec_x", cipher.decrypt(a))
        assertFailsWith<UpstreamUnavailableException> { AesGcmSecretCipher(null).encrypt("x") }
        assertFailsWith<Exception> { AesGcmSecretCipher(Base64.getEncoder().encodeToString(ByteArray(32) { 9 })).decrypt(a) }
    }

    @Test fun `create returns the secret once and requires webhooks manage`() = runBlocking<Unit> {
        val created = service.create(admin, "Sitio", "https://hooks.example.com/cms", listOf("entry.*"))
        assertTrue(created.secret.startsWith("whsec_"))
        assertEquals(created.secret, cipher.decrypt(repo.items[created.webhook.id]!!.second))
        val reader = admin.copy(abilities = setOf("entries:read"))
        assertFailsWith<ForbiddenOperationException> { service.list(reader) }
        assertFailsWith<NotFoundException> { service.get(admin.copy(projectId = UUID.randomUUID()), created.webhook.id) }
    }

    @Test fun `fanout is idempotent and delivery is signed like the PHP CMS`() = runBlocking<Unit> {
        val created = service.create(admin, "Sitio", "https://hooks.example.com/cms", listOf("entry.published"))
        service.create(admin, "Otro", "https://hooks.example.com/b", listOf("media.*"))
        val fanout = WebhookFanoutHandler(repo, deliveries)
        val event = OutboxEvent(UUID.randomUUID(), project, "entry.published", mapOf("entryId" to "e1", "contentType" to "article", "version" to 3), 0)
        fanout.handle(event); fanout.handle(event)
        assertEquals(1, deliveries.rows.size)

        assertEquals(1, dispatcher.dispatchOnce())
        val call = sender.calls.single()
        assertEquals(WebhookSignature.hex(created.secret, call.body), call.headers["X-CMS-Signature"])
        assertEquals("entry.published", call.headers["X-CMS-Event"])
        assertTrue(call.headers["X-Stuvgraph-Signature"]!!.startsWith("t=${clock.instant().epochSecond},v1="))
        val body = JsonCodec.mapper.readValue(call.body, Map::class.java)
        assertEquals(deliveries.rows.single().d.id.toString(), body["id"])
        assertEquals(mapOf("id" to "e1", "type" to "article", "attributes" to mapOf("version" to 3)), body["payload"])
        assertTrue(deliveries.rows.single().delivered)
    }

    @Test fun `failures retry with backoff and stop after max attempts`() = runBlocking<Unit> {
        val w = service.create(admin, "Sitio", "https://hooks.example.com/cms", listOf("*")).webhook
        WebhookFanoutHandler(repo, deliveries).handle(OutboxEvent(UUID.randomUUID(), project, "entry.created", mapOf("entryId" to "e1"), 0))
        sender.status = 500
        dispatcher.dispatchOnce()
        val row = deliveries.rows.single()
        assertEquals(Duration.ofSeconds(30), row.retry); assertEquals(500, row.code)
        sender.fail = true
        repeat(10) { dispatcher.dispatchOnce() }
        assertEquals(8, row.attempts); assertNull(row.retry); assertFalse(row.delivered)
        assertEquals(1, service.deliveries(admin, w.id).size)
    }

    @Test fun `test delivery runs now and inactive webhooks are not called`() = runBlocking<Unit> {
        val w = service.create(admin, "Sitio", "https://hooks.example.com/cms", listOf("*")).webhook
        val result = service.test(admin, w.id)
        assertTrue(result.delivered); assertEquals(WebhookEvents.TEST, sender.calls.single().headers["X-CMS-Event"])
        service.update(admin, w.id, null, null, null, active = false)
        WebhookFanoutHandler(repo, deliveries).handle(OutboxEvent(UUID.randomUUID(), project, "entry.created", mapOf("entryId" to "e1"), 0))
        assertEquals(1, deliveries.rows.size)
    }
}
