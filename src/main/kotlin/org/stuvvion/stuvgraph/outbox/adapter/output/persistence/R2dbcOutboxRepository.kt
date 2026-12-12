package org.stuvvion.stuvgraph.outbox.adapter.output.persistence

import io.r2dbc.postgresql.codec.Json
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.stuvvion.stuvgraph.outbox.application.OutboxEvent
import org.stuvvion.stuvgraph.outbox.application.OutboxRepository
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import tools.jackson.core.type.TypeReference

class R2dbcOutboxRepository(private val db: DatabaseClient) : OutboxRepository {
    private val mapType = object : TypeReference<Map<String, Any?>>() {}

    override suspend fun enqueue(projectId: UUID, type: String, payload: Map<String, Any?>) {
        db.sql("INSERT INTO outbox_events (project_id, event_type, payload) VALUES (:p, :t, :d)")
            .bind("p", projectId).bind("t", type).bind("d", JsonCodec.write(payload)).fetch().awaitRowsUpdated()
    }

    override suspend fun claim(limit: Int, lease: Duration): List<OutboxEvent> =
        db.sql(
            """UPDATE outbox_events SET locked_until = now() + make_interval(secs => :lease)
               WHERE id IN (SELECT id FROM outbox_events
                            WHERE delivered_at IS NULL AND next_attempt_at <= now() AND (locked_until IS NULL OR locked_until < now())
                            ORDER BY next_attempt_at LIMIT :l FOR UPDATE SKIP LOCKED)
               RETURNING id, project_id, event_type, payload, attempts""",
        ).bind("lease", lease.seconds.toDouble()).bind("l", limit)
            .map { r, _ ->
                OutboxEvent(
                    r.get("id", UUID::class.java)!!, r.get("project_id", UUID::class.java)!!, r.get("event_type", String::class.java)!!,
                    JsonCodec.read(r.get("payload", Json::class.java), mapType).orEmpty(), r.get("attempts", Integer::class.java)!!.toInt(),
                )
            }.all().collectList().awaitSingle()

    override suspend fun delivered(id: UUID) {
        db.sql("UPDATE outbox_events SET delivered_at = now(), locked_until = NULL WHERE id = :id").bind("id", id).fetch().awaitRowsUpdated()
    }

    /** retryIn = null → se agotó: queda como no entregado y sin próximo intento (visible para operación). */
    override suspend fun failed(id: UUID, retryIn: Duration?, error: String) {
        val next = if (retryIn == null) "'infinity'::timestamptz" else "now() + make_interval(secs => ${retryIn.seconds})"
        db.sql("UPDATE outbox_events SET attempts = attempts + 1, locked_until = NULL, last_error = :e, next_attempt_at = $next WHERE id = :id")
            .bind("e", error.take(500)).bind("id", id).fetch().awaitRowsUpdated()
    }
}
