package org.stuvvion.stuvgraph.observability.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.stuvvion.stuvgraph.observability.domain.ConsumerStats
import org.stuvvion.stuvgraph.observability.domain.LogFilter
import org.stuvvion.stuvgraph.observability.domain.Overview
import org.stuvvion.stuvgraph.observability.domain.Period
import org.stuvvion.stuvgraph.observability.domain.PreviousTotals
import org.stuvvion.stuvgraph.observability.domain.RequestLog
import org.stuvvion.stuvgraph.observability.domain.RequestLogView
import org.stuvvion.stuvgraph.observability.domain.RouteStats
import org.stuvvion.stuvgraph.observability.domain.SeriesPoint
import org.stuvvion.stuvgraph.observability.domain.Totals
import org.stuvvion.stuvgraph.shared.domain.EntitlementException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

/** Datos con retención por plan. */
interface Prunable {
    suspend fun organizationsWithData(): List<UUID>
    /** Borra hasta [batch] filas anteriores a [before]; devuelve cuántas. */
    suspend fun prune(organizationId: UUID, before: Instant, batch: Int): Long
}

interface RequestLogRepository : Prunable {
    suspend fun insert(logs: List<RequestLog>)
    suspend fun totals(projectId: UUID, from: Instant, to: Instant): Totals
    suspend fun series(projectId: UUID, from: Instant, bucket: String): List<SeriesPoint>
    suspend fun routes(projectId: UUID, from: Instant, limit: Int): List<RouteStats>
    suspend fun consumers(projectId: UUID, from: Instant, limit: Int): List<ConsumerStats>
    suspend fun list(projectId: UUID, from: Instant, filter: LogFilter, limit: Int): List<RequestLogView>
    suspend fun find(projectId: UUID, from: Instant, id: Long): RequestLogView?
}

const val OBSERVABILITY_READ = "observability:read"
const val DEFAULT_RETENTION_DAYS = 90L

data class LogPage(val items: List<RequestLogView>, val nextBeforeId: Long?)

/**
 * Cola en memoria entre la petición y la base: registrar nunca espera ni hace fallar una petición. Si la base no da abasto se
 * descartan registros (y se avisa en el log), no peticiones.
 */
open class WriteBuffer<T : Any>(private val name: String, capacity: Int, private val sink: suspend (List<T>) -> Unit) {
    private val queue = ArrayBlockingQueue<T>(capacity)
    private val dropped = AtomicLong()
    private val log = LoggerFactory.getLogger(WriteBuffer::class.java)

    fun record(entry: T) { if (!queue.offer(entry)) dropped.incrementAndGet() }

    suspend fun flush(batch: Int = 500) {
        dropped.getAndSet(0).takeIf { it > 0 }?.let { log.warn("observability: {} {} dropped, buffer full", it, name) }
        while (true) {
            val items = ArrayList<T>(batch)
            if (queue.drainTo(items, batch) == 0) return
            sink(items)
            if (items.size < batch) return
        }
    }
}

class RequestLogBuffer(repository: RequestLogRepository, capacity: Int = 10_000) : WriteBuffer<RequestLog>("request logs", capacity, repository::insert)

/** Cuánto historial conserva el plan de cada organización. */
class Retention(private val gate: EntitlementsGate, private val clock: Clock) {
    suspend fun days(organizationId: UUID) = (gate.forOrganization(organizationId).logRetentionDays ?: DEFAULT_RETENTION_DAYS).coerceAtLeast(1)

    /** Inicio del periodo y días del plan. Pedir más de lo que se conserva es un 402, no una gráfica incompleta. */
    suspend fun start(organizationId: UUID, period: Period): Pair<Instant, Long> {
        val days = days(organizationId)
        if (period.length > Duration.ofDays(days)) throw EntitlementException("plan keeps $days day(s) of logs: observability.log_retention_days=$days")
        return clock.instant().minus(period.length) to days
    }

    /** Borra lo que queda fuera de la retención de cada plan, por lotes para no bloquear la tabla. */
    suspend fun prune(data: Prunable, batch: Int = 10_000) {
        for (org in data.organizationsWithData()) {
            val before = clock.instant().minus(Duration.ofDays(days(org)))
            while (data.prune(org, before, batch) == batch.toLong()) Unit
        }
    }
}

class ObservabilityService(private val logs: RequestLogRepository, private val retention: Retention, private val clock: Clock) {

    private suspend fun start(ctx: ProjectContext, period: Period): Pair<Instant, Long> {
        ctx.require(OBSERVABILITY_READ)
        return retention.start(ctx.organizationId, period)
    }

    suspend fun overview(ctx: ProjectContext, period: Period): Overview {
        val (from, days) = start(ctx, period)
        val before = logs.totals(ctx.projectId, from.minus(period.length), from)
        return Overview(
            period.key, from, days, logs.totals(ctx.projectId, from, clock.instant()),
            PreviousTotals(before.requests, before.errors5xx, before.errorRate),
            logs.series(ctx.projectId, from, period.bucket), logs.routes(ctx.projectId, from, 15), logs.consumers(ctx.projectId, from, 10),
        )
    }

    suspend fun list(ctx: ProjectContext, period: Period, filter: LogFilter, limit: Int): LogPage {
        val (from, _) = start(ctx, period)
        val size = limit.coerceIn(1, 200)
        val rows = logs.list(ctx.projectId, from, filter, size + 1)
        return LogPage(rows.take(size), if (rows.size > size) rows[size - 1].id else null)
    }

    suspend fun find(ctx: ProjectContext, id: Long): RequestLogView {
        ctx.require(OBSERVABILITY_READ)
        val from = clock.instant().minus(Duration.ofDays(retention.days(ctx.organizationId)))
        return logs.find(ctx.projectId, from, id) ?: throw NotFoundException("request log $id")
    }
}
