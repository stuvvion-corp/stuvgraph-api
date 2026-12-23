package org.stuvvion.stuvgraph.outbox.application

import java.time.Clock
import java.time.Duration
import java.util.UUID
import org.slf4j.LoggerFactory
import org.stuvvion.stuvgraph.content.application.port.ContentEvents
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus

data class OutboxEvent(val id: UUID, val projectId: UUID, val type: String, val payload: Map<String, Any?>, val attempts: Int)

interface OutboxRepository {
    suspend fun enqueue(projectId: UUID, type: String, payload: Map<String, Any?>)
    /** Reserva hasta `limit` eventos vencidos con un lease (varias réplicas no procesan el mismo evento a la vez). */
    suspend fun claim(limit: Int, lease: Duration): List<OutboxEvent>
    suspend fun delivered(id: UUID)
    suspend fun failed(id: UUID, retryIn: Duration?, error: String)
}

fun interface OutboxHandler {
    /** Lanza si debe reintentarse. */
    suspend fun handle(event: OutboxEvent)
}

/** Los cambios de contenido salen por el outbox (misma transacción lógica que el guardado; entrega al menos una vez). */
class OutboxContentEvents(private val outbox: OutboxRepository) : ContentEvents {
    override suspend fun entryChanged(entry: Entry, event: String) {
        val title = entry.data.values.firstNotNullOfOrNull { v -> (v["title"] ?: v["name"]) as? String }
        outbox.enqueue(entry.projectId, event, mapOf(
            "entryId" to entry.id.toString(), "contentType" to entry.contentTypeApiId, "version" to entry.version, "title" to title,
            // El cambio lo ve el público: está publicada y no son cambios pendientes.
            "live" to (entry.status == EntryStatus.PUBLISHED && !entry.hasPendingChanges),
        ))
    }
}

class OutboxRelay(
    private val outbox: OutboxRepository,
    private val handlers: List<OutboxHandler>,
    private val clock: Clock,
    private val maxAttempts: Int = 8,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    suspend fun relayOnce(batch: Int = 20): Int {
        val events = outbox.claim(batch, Duration.ofSeconds(60))
        for (e in events) {
            try {
                handlers.forEach { it.handle(e) }
                outbox.delivered(e.id)
            } catch (ex: Exception) {
                val attempt = e.attempts + 1
                val retry = if (attempt >= maxAttempts) null else Duration.ofSeconds(minOf(300L, 2L shl attempt.coerceAtMost(7)))
                log.warn("outbox event {} ({}) failed attempt {}: {}", e.id, e.type, attempt, ex.javaClass.simpleName)
                outbox.failed(e.id, retry, ex.javaClass.simpleName)
            }
        }
        return events.size
    }
}
