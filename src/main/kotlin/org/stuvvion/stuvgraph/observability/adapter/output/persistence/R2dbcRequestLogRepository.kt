package org.stuvvion.stuvgraph.observability.adapter.output.persistence

import io.r2dbc.spi.Row
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.stuvvion.stuvgraph.observability.application.RequestLogRepository
import org.stuvvion.stuvgraph.observability.domain.ConsumerStats
import org.stuvvion.stuvgraph.observability.domain.Latency
import org.stuvvion.stuvgraph.observability.domain.LogFilter
import org.stuvvion.stuvgraph.observability.domain.RequestLog
import org.stuvvion.stuvgraph.observability.domain.RequestLogView
import org.stuvvion.stuvgraph.observability.domain.RouteStats
import org.stuvvion.stuvgraph.observability.domain.SeriesPoint
import org.stuvvion.stuvgraph.observability.domain.Totals
import org.stuvvion.stuvgraph.observability.domain.errorRate
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec

class R2dbcRequestLogRepository(private val db: DatabaseClient) : RequestLogRepository {

    private fun ts(at: Instant) = OffsetDateTime.ofInstant(at, ZoneOffset.UTC)
    private fun Row.str(name: String) = get(name, String::class.java)
    private fun Row.long(name: String) = (get(name) as? Number)?.toLong() ?: 0L
    private fun Row.ms(name: String) = (get(name) as? Number)?.toDouble()?.let { Math.round(it * 10) / 10.0 } ?: 0.0
    private fun Row.at(name: String) = get(name, OffsetDateTime::class.java)!!.toInstant()

    /** Un solo parámetro JSON por lote. El JOIN descarta los registros de un proyecto borrado entre la petición y el guardado. */
    override suspend fun insert(logs: List<RequestLog>) {
        val rows = logs.map {
            mapOf(
                "project_id" to it.projectId.toString(), "request_id" to it.requestId.toString(), "api_key_id" to it.apiKeyId?.toString(),
                "method" to it.method, "route" to it.route, "path" to it.path, "status" to it.status, "duration_ms" to it.durationMs,
                "bytes" to it.bytes, "user_agent" to it.userAgent, "error" to it.error, "created_at" to it.createdAt.toString(),
            )
        }
        db.sql(
            """INSERT INTO api_request_logs (project_id, request_id, api_key_id, method, route, path, status, duration_ms, bytes, user_agent, error, created_at)
               SELECT r.project_id, r.request_id, r.api_key_id, r.method, r.route, r.path, r.status, r.duration_ms, r.bytes, r.user_agent, r.error, r.created_at
               FROM jsonb_to_recordset(:rows) AS r(project_id uuid, request_id uuid, api_key_id uuid, method text, route text, path text, status smallint,
                    duration_ms integer, bytes bigint, user_agent text, error text, created_at timestamptz)
               JOIN projects p ON p.id = r.project_id""",
        ).bind("rows", JsonCodec.write(rows)).fetch().awaitRowsUpdated()
    }

    override suspend fun totals(projectId: UUID, from: Instant, to: Instant): Totals =
        db.sql(
            """SELECT count(*) AS requests, count(*) FILTER (WHERE status BETWEEN 400 AND 499) AS e4, count(*) FILTER (WHERE status >= 500) AS e5,
                      sum(bytes) AS bytes, avg(duration_ms) AS avg, percentile_cont(0.5) WITHIN GROUP (ORDER BY duration_ms) AS p50,
                      percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms) AS p95, percentile_cont(0.99) WITHIN GROUP (ORDER BY duration_ms) AS p99
               FROM api_request_logs WHERE project_id = :p AND created_at >= :f AND created_at < :t""",
        ).bind("p", projectId).bind("f", ts(from)).bind("t", ts(to)).map { r, _ ->
            val n = r.long("requests")
            Totals(n, r.long("e4"), r.long("e5"), errorRate(r.long("e5"), n), r.long("bytes"), Latency(r.ms("avg"), r.ms("p50"), r.ms("p95"), r.ms("p99")))
        }.one().awaitSingle()

    /** Incluye los tramos sin peticiones: un hueco en la gráfica es información. */
    override suspend fun series(projectId: UUID, from: Instant, bucket: String): List<SeriesPoint> =
        db.sql(
            """WITH hits AS (
                 SELECT date_trunc(:b, created_at) AS t, count(*) AS requests, count(*) FILTER (WHERE status >= 500) AS errors,
                        percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms) AS p95
                 FROM api_request_logs WHERE project_id = :p AND created_at >= :f GROUP BY 1)
               SELECT g.t, h.requests, h.errors, h.p95
               FROM generate_series(date_trunc(:b, CAST(:f AS timestamptz)), now(), CAST('1 ' || :b AS interval)) AS g(t) LEFT JOIN hits h ON h.t = g.t ORDER BY g.t""",
        ).bind("b", bucket).bind("p", projectId).bind("f", ts(from))
            .map { r, _ -> SeriesPoint(r.at("t"), r.long("requests"), r.long("errors"), r.ms("p95")) }.all().collectList().awaitSingle()

    override suspend fun routes(projectId: UUID, from: Instant, limit: Int): List<RouteStats> =
        db.sql(
            """SELECT method, route, count(*) AS requests, count(*) FILTER (WHERE status >= 500) AS errors, avg(duration_ms) AS avg,
                      percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms) AS p95
               FROM api_request_logs WHERE project_id = :p AND created_at >= :f GROUP BY method, route ORDER BY requests DESC, route LIMIT :l""",
        ).bind("p", projectId).bind("f", ts(from)).bind("l", limit).map { r, _ ->
            val n = r.long("requests"); val e = r.long("errors")
            RouteStats(r.str("method")!!, r.str("route")!!, n, e, errorRate(e, n), r.ms("avg"), r.ms("p95"))
        }.all().collectList().awaitSingle()

    override suspend fun consumers(projectId: UUID, from: Instant, limit: Int): List<ConsumerStats> =
        db.sql(
            """SELECT max(k.name) AS name, count(*) AS requests, count(*) FILTER (WHERE l.status >= 500) AS errors
               FROM api_request_logs l LEFT JOIN api_keys k ON k.id = l.api_key_id
               WHERE l.project_id = :p AND l.created_at >= :f GROUP BY l.api_key_id ORDER BY requests DESC LIMIT :l""",
        ).bind("p", projectId).bind("f", ts(from)).bind("l", limit)
            .map { r, _ -> ConsumerStats(r.str("name"), r.long("requests"), r.long("errors")) }.all().collectList().awaitSingle()

    private val view = """SELECT l.id, l.request_id, l.method, l.route, l.path, l.status, l.duration_ms, l.bytes, k.name AS credential, l.user_agent, l.error, l.created_at
        FROM api_request_logs l LEFT JOIN api_keys k ON k.id = l.api_key_id WHERE l.project_id = :p AND l.created_at >= :f"""

    private fun map(r: Row) = RequestLogView(
        r.long("id"), r.get("request_id", UUID::class.java)!!, r.str("method")!!, r.str("route")!!, r.str("path")!!, r.long("status").toInt(),
        r.long("duration_ms").toInt(), r.long("bytes"), r.str("credential"), r.str("user_agent"), r.str("error"), r.at("created_at"),
    )

    override suspend fun list(projectId: UUID, from: Instant, filter: LogFilter, limit: Int): List<RequestLogView> {
        val where = StringBuilder(view)
        val binds = linkedMapOf<String, Any>("p" to projectId, "f" to ts(from), "l" to limit)
        filter.status?.let { where.append(" AND l.status BETWEEN :s1 AND :s2"); binds["s1"] = it.from; binds["s2"] = it.to }
        filter.method?.let { where.append(" AND l.method = :m"); binds["m"] = it.uppercase() }
        filter.route?.let { where.append(" AND l.route = :r"); binds["r"] = it }
        filter.search?.let { where.append(" AND l.path ILIKE :q"); binds["q"] = "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }
        filter.beforeId?.let { where.append(" AND l.id < :b"); binds["b"] = it }
        return db.sql("$where ORDER BY l.id DESC LIMIT :l").bindValues(binds).map { r, _ -> map(r) }.all().collectList().awaitSingle()
    }

    override suspend fun find(projectId: UUID, from: Instant, id: Long): RequestLogView? =
        db.sql("$view AND l.id = :id").bind("p", projectId).bind("f", ts(from)).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun organizationsWithLogs(): List<UUID> =
        db.sql("SELECT DISTINCT organization_id FROM projects p WHERE EXISTS (SELECT 1 FROM api_request_logs l WHERE l.project_id = p.id)")
            .map { r, _ -> r.get("organization_id", UUID::class.java)!! }.all().collectList().awaitSingle()

    override suspend fun prune(organizationId: UUID, before: Instant, batch: Int): Long =
        db.sql(
            """DELETE FROM api_request_logs WHERE id IN (SELECT l.id FROM api_request_logs l JOIN projects p ON p.id = l.project_id
               WHERE p.organization_id = :o AND l.created_at < :b LIMIT :l)""",
        ).bind("o", organizationId).bind("b", ts(before)).bind("l", batch).fetch().awaitRowsUpdated().toLong()
}
