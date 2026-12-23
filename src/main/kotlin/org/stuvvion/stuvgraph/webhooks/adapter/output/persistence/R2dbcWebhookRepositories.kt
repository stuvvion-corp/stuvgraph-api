package org.stuvvion.stuvgraph.webhooks.adapter.output.persistence

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Row
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import org.stuvvion.stuvgraph.webhooks.application.DeliveryRepository
import org.stuvvion.stuvgraph.webhooks.application.PendingDelivery
import org.stuvvion.stuvgraph.webhooks.application.WebhookRepository
import org.stuvvion.stuvgraph.webhooks.application.WebhookTarget
import org.stuvvion.stuvgraph.webhooks.domain.DeliveryLog
import org.stuvvion.stuvgraph.webhooks.domain.Webhook
import org.stuvvion.stuvgraph.webhooks.domain.WebhookKind
import tools.jackson.core.type.TypeReference

class R2dbcWebhookRepository(private val db: DatabaseClient) : WebhookRepository {
    private val cols = "id, project_id, name, url, events, environment, active, created_at, updated_at, kind"

    private fun map(r: Row) = Webhook(
        id = r.get("id", UUID::class.java)!!,
        projectId = r.get("project_id", UUID::class.java)!!,
        name = r.get("name", String::class.java)!!,
        url = r.get("url", String::class.java)!!,
        events = (r.get("events", Array<String>::class.java) ?: emptyArray()).toCollection(linkedSetOf()),
        environment = r.get("environment", String::class.java)!!,
        active = r.get("active", java.lang.Boolean::class.java)!!.booleanValue(),
        createdAt = r.get("created_at", OffsetDateTime::class.java)!!.toInstant(),
        updatedAt = r.get("updated_at", OffsetDateTime::class.java)!!.toInstant(),
        kind = WebhookKind.valueOf(r.get("kind", String::class.java)!!),
    )

    override suspend fun list(projectId: UUID): List<Webhook> =
        db.sql("SELECT $cols FROM webhooks WHERE project_id = :p ORDER BY created_at").bind("p", projectId)
            .map { r, _ -> map(r) }.all().collectList().awaitSingle()

    override suspend fun find(projectId: UUID, id: UUID): Webhook? =
        db.sql("SELECT $cols FROM webhooks WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id)
            .map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun insert(projectId: UUID, name: String, url: String, events: Set<String>, environment: String, secretEnc: String, kind: WebhookKind): Webhook =
        db.sql(
            """INSERT INTO webhooks (project_id, name, url, events, environment, secret_enc, kind)
               VALUES (:p, :n, :u, :e, :env, :s, :k) RETURNING $cols""",
        ).bind("p", projectId).bind("n", name).bind("u", url).bind("e", events.toTypedArray()).bind("env", environment).bind("s", secretEnc).bind("k", kind.name)
            .map { r, _ -> map(r) }.one().awaitSingle()

    override suspend fun update(projectId: UUID, id: UUID, name: String, url: String, events: Set<String>, active: Boolean): Webhook? =
        db.sql(
            """UPDATE webhooks SET name = :n, url = :u, events = :e, active = :a, updated_at = now()
               WHERE project_id = :p AND id = :id RETURNING $cols""",
        ).bind("n", name).bind("u", url).bind("e", events.toTypedArray()).bind("a", active).bind("p", projectId).bind("id", id)
            .map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun rotateSecret(projectId: UUID, id: UUID, secretEnc: String): Boolean =
        db.sql("UPDATE webhooks SET secret_enc = :s, updated_at = now() WHERE project_id = :p AND id = :id")
            .bind("s", secretEnc).bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() > 0

    override suspend fun delete(projectId: UUID, id: UUID): Boolean =
        db.sql("DELETE FROM webhooks WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() > 0

    override suspend fun activeOf(projectId: UUID): List<Webhook> =
        db.sql("SELECT $cols FROM webhooks WHERE project_id = :p AND active").bind("p", projectId)
            .map { r, _ -> map(r) }.all().collectList().awaitSingle()

    override suspend fun target(id: UUID): WebhookTarget? =
        db.sql("SELECT url, environment, secret_enc, active, kind FROM webhooks WHERE id = :id").bind("id", id).map { r, _ ->
            WebhookTarget(r.get("url", String::class.java)!!, r.get("environment", String::class.java)!!, r.get("secret_enc", String::class.java)!!,
                r.get("active", java.lang.Boolean::class.java)!!.booleanValue(), WebhookKind.valueOf(r.get("kind", String::class.java)!!))
        }.one().awaitSingleOrNull()
}

class R2dbcDeliveryRepository(private val db: DatabaseClient) : DeliveryRepository {
    private val mapType = object : TypeReference<Map<String, Any?>>() {}
    private val pendingCols = "id, webhook_id, project_id, event_type, payload, attempts, created_at"

    private fun pending(r: Row) = PendingDelivery(
        r.get("id", UUID::class.java)!!, r.get("webhook_id", UUID::class.java)!!, r.get("project_id", UUID::class.java)!!,
        r.get("event_type", String::class.java)!!, JsonCodec.read(r.get("payload", Json::class.java), mapType).orEmpty(),
        r.get("attempts", Integer::class.java)!!.toInt(), r.get("created_at", OffsetDateTime::class.java)!!.toInstant(),
    )

    override suspend fun enqueue(webhookId: UUID, projectId: UUID, eventId: UUID, eventType: String, payload: Map<String, Any?>, lockFor: Duration?): PendingDelivery? =
        db.sql(
            """INSERT INTO webhook_deliveries (webhook_id, project_id, event_id, event_type, payload, locked_until)
               VALUES (:w, :p, :e, :t, :d, CASE WHEN :lock > 0 THEN now() + make_interval(secs => :lock) END)
               ON CONFLICT (webhook_id, event_id) DO NOTHING RETURNING $pendingCols""",
        ).bind("w", webhookId).bind("p", projectId).bind("e", eventId).bind("t", eventType).bind("d", JsonCodec.write(payload))
            .bind("lock", (lockFor?.seconds ?: 0L).toDouble())
            .map { r, _ -> pending(r) }.one().awaitSingleOrNull()

    override suspend fun enqueueOnce(webhookId: UUID, projectId: UUID, eventId: UUID, eventType: String, payload: Map<String, Any?>, delay: Duration) {
        db.sql(
            """INSERT INTO webhook_deliveries (webhook_id, project_id, event_id, event_type, payload, next_attempt_at)
               SELECT :w, :p, :e, :t, :d, now() + make_interval(secs => :delay)
               WHERE NOT EXISTS (SELECT 1 FROM webhook_deliveries WHERE webhook_id = :w AND delivered_at IS NULL AND attempts = 0 AND locked_until IS NULL)
               ON CONFLICT (webhook_id, event_id) DO NOTHING""",
        ).bind("w", webhookId).bind("p", projectId).bind("e", eventId).bind("t", eventType).bind("d", JsonCodec.write(payload)).bind("delay", delay.seconds.toDouble())
            .fetch().awaitRowsUpdated()
    }

    override suspend fun claim(limit: Int, lease: Duration): List<PendingDelivery> =
        db.sql(
            """UPDATE webhook_deliveries SET locked_until = now() + make_interval(secs => :lease)
               WHERE id IN (SELECT id FROM webhook_deliveries
                            WHERE delivered_at IS NULL AND next_attempt_at <= now() AND (locked_until IS NULL OR locked_until < now())
                            ORDER BY next_attempt_at LIMIT :l FOR UPDATE SKIP LOCKED)
               RETURNING $pendingCols""",
        ).bind("lease", lease.seconds.toDouble()).bind("l", limit).map { r, _ -> pending(r) }.all().collectList().awaitSingle()

    override suspend fun succeeded(id: UUID, responseCode: Int) {
        db.sql("UPDATE webhook_deliveries SET delivered_at = now(), attempts = attempts + 1, response_code = :c, last_error = NULL, locked_until = NULL WHERE id = :id")
            .bind("c", responseCode).bind("id", id).fetch().awaitRowsUpdated()
    }

    /** retryIn = null → agotado: queda sin próximo intento (visible en el registro del webhook). */
    override suspend fun failed(id: UUID, responseCode: Int?, error: String, retryIn: Duration?) {
        val next = if (retryIn == null) "'infinity'::timestamptz" else "now() + make_interval(secs => ${retryIn.seconds})"
        val spec = db.sql(
            "UPDATE webhook_deliveries SET attempts = attempts + 1, response_code = :c, last_error = :e, locked_until = NULL, next_attempt_at = $next WHERE id = :id",
        )
        (if (responseCode == null) spec.bindNull("c", Integer::class.java) else spec.bind("c", responseCode))
            .bind("e", error.take(500)).bind("id", id).fetch().awaitRowsUpdated()
    }

    override suspend fun recent(projectId: UUID, webhookId: UUID, limit: Int): List<DeliveryLog> =
        db.sql(
            """SELECT id, event_type, attempts, delivered_at, response_code, last_error,
                      CASE WHEN delivered_at IS NULL AND next_attempt_at <> 'infinity' THEN next_attempt_at END AS next_attempt_at, created_at
               FROM webhook_deliveries
               WHERE project_id = :p AND webhook_id = :w ORDER BY created_at DESC LIMIT :l""",
        ).bind("p", projectId).bind("w", webhookId).bind("l", limit).map { r, _ ->
            val delivered = r.get("delivered_at", OffsetDateTime::class.java) != null
            val next = r.get("next_attempt_at", OffsetDateTime::class.java)
            DeliveryLog(
                r.get("id", UUID::class.java)!!, r.get("event_type", String::class.java)!!, r.get("attempts", Integer::class.java)!!.toInt(),
                delivered, r.get("response_code", Integer::class.java)?.toInt(), r.get("last_error", String::class.java),
                next?.toInstant(), r.get("created_at", OffsetDateTime::class.java)!!.toInstant(),
            )
        }.all().collectList().awaitSingle()
}
