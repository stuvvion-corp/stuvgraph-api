package org.stuvvion.stuvgraph.observability.domain

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

/** Una petición ya terminada. [path] no lleva cadena de consulta: puede contener datos personales. */
data class RequestLog(
    val requestId: UUID,
    val projectId: UUID,
    val apiKeyId: UUID?,
    val method: String,
    val route: String,
    val path: String,
    val status: Int,
    val durationMs: Int,
    val bytes: Long,
    val userAgent: String?,
    val error: String?,
    val createdAt: Instant,
)

/** Fila de la lista de registros. [credential] es el nombre de la clave API, si todavía existe. */
data class RequestLogView(
    val id: Long, val requestId: UUID, val method: String, val route: String, val path: String, val status: Int, val durationMs: Int,
    val bytes: Long, val credential: String?, val userAgent: String?, val error: String?, val createdAt: Instant,
)

enum class Period(val key: String, val length: Duration, val bucket: String) {
    HOUR("1h", Duration.ofHours(1), "minute"),
    DAY("24h", Duration.ofDays(1), "hour"),
    WEEK("7d", Duration.ofDays(7), "hour"),
    MONTH("30d", Duration.ofDays(30), "day");

    companion object {
        fun of(raw: String?): Period = if (raw.isNullOrBlank()) DAY else entries.firstOrNull { it.key == raw }
            ?: throw InvalidInputException("invalid period", mapOf("period" to entries.joinToString { it.key }))
    }
}

/** Filtro de estado: un código (`404`) o una clase (`5xx`). */
data class StatusRange(val from: Int, val to: Int) {
    companion object {
        private val CLASS = Regex("^([1-5])xx$", RegexOption.IGNORE_CASE)
        fun of(raw: String?): StatusRange? {
            if (raw.isNullOrBlank()) return null
            CLASS.matchEntire(raw)?.let { val c = it.groupValues[1].toInt() * 100; return StatusRange(c, c + 99) }
            val code = raw.toIntOrNull()?.takeIf { it in 100..599 } ?: throw InvalidInputException("invalid status", mapOf("status" to "404 or 5xx"))
            return StatusRange(code, code)
        }
    }
}

data class LogFilter(val status: StatusRange?, val method: String?, val route: String?, val search: String?, val beforeId: Long?)

data class Latency(val avg: Double, val p50: Double, val p95: Double, val p99: Double)
data class Totals(val requests: Long, val errors4xx: Long, val errors5xx: Long, val errorRate: Double, val bytes: Long, val latencyMs: Latency)
data class PreviousTotals(val requests: Long, val errors5xx: Long, val errorRate: Double)
data class SeriesPoint(val at: Instant, val requests: Long, val errors: Long, val p95: Double)
data class RouteStats(val method: String, val route: String, val requests: Long, val errors: Long, val errorRate: Double, val avgMs: Double, val p95: Double)
data class ConsumerStats(val credential: String?, val requests: Long, val errors: Long)

data class Overview(
    val period: String, val from: Instant, val retentionDays: Long, val totals: Totals, val previous: PreviousTotals,
    val series: List<SeriesPoint>, val routes: List<RouteStats>, val consumers: List<ConsumerStats>,
)

fun errorRate(errors: Long, requests: Long): Double = if (requests == 0L) 0.0 else Math.round(errors * 10_000.0 / requests) / 100.0
