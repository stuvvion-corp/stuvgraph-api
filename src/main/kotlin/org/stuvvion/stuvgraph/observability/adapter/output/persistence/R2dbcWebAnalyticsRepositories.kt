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
import org.stuvvion.stuvgraph.observability.application.SiteRepository
import org.stuvvion.stuvgraph.observability.application.WebEventRepository
import org.stuvvion.stuvgraph.observability.domain.PageStats
import org.stuvvion.stuvgraph.observability.domain.ShareStats
import org.stuvvion.stuvgraph.observability.domain.Site
import org.stuvvion.stuvgraph.observability.domain.Vital
import org.stuvvion.stuvgraph.observability.domain.VitalStats
import org.stuvvion.stuvgraph.observability.domain.WebEvent
import org.stuvvion.stuvgraph.observability.domain.WebPoint
import org.stuvvion.stuvgraph.observability.domain.WebTotals
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec

private fun ts(at: Instant) = OffsetDateTime.ofInstant(at, ZoneOffset.UTC)
private fun Row.str(name: String) = get(name, String::class.java)
private fun Row.long(name: String) = (get(name) as? Number)?.toLong() ?: 0L
private fun Row.at(name: String) = get(name, OffsetDateTime::class.java)?.toInstant()

class R2dbcSiteRepository(private val db: DatabaseClient) : SiteRepository {

    private fun map(r: Row, lastSeen: Boolean = false) = Site(
        r.get("id", UUID::class.java)!!, r.get("project_id", UUID::class.java)!!, r.str("name")!!, r.str("domain")!!, r.str("site_key")!!, r.at("created_at")!!,
        if (lastSeen) r.at("last_seen_at") else null,
    )

    override suspend fun list(projectId: UUID): List<Site> =
        db.sql("SELECT s.*, (SELECT max(e.created_at) FROM web_events e WHERE e.site_id = s.id) AS last_seen_at FROM observability_sites s WHERE s.project_id = :p ORDER BY s.created_at")
            .bind("p", projectId).map { r, _ -> map(r, lastSeen = true) }.all().collectList().awaitSingle()

    override suspend fun findByKey(siteKey: String): Site? =
        db.sql("SELECT * FROM observability_sites WHERE site_key = :k").bind("k", siteKey).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun create(projectId: UUID, name: String, domain: String, siteKey: String): Site? =
        db.sql("INSERT INTO observability_sites (project_id, name, domain, site_key) VALUES (:p, :n, :d, :k) ON CONFLICT (project_id, domain) DO NOTHING RETURNING *")
            .bind("p", projectId).bind("n", name).bind("d", domain).bind("k", siteKey).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun delete(projectId: UUID, id: UUID): Boolean =
        db.sql("DELETE FROM observability_sites WHERE project_id = :p AND id = :id").bind("p", projectId).bind("id", id).fetch().awaitRowsUpdated() > 0
}

class R2dbcWebEventRepository(private val db: DatabaseClient) : WebEventRepository {

    /** Un solo parámetro JSON por lote. El JOIN descarta los eventos de un sitio borrado entre el envío y el guardado. */
    override suspend fun insert(events: List<WebEvent>) {
        val rows = events.map {
            mapOf(
                "site_id" to it.siteId.toString(), "kind" to if (it.vital == null) "view" else "vital", "path" to it.path, "device" to it.device, "entry" to it.entry,
                "referrer" to it.referrer, "name" to it.vital?.name, "value" to it.value, "rating" to it.value?.let { v -> it.vital?.rating(v)?.key }, "created_at" to it.createdAt.toString(),
            )
        }
        db.sql(
            """INSERT INTO web_events (project_id, site_id, kind, path, device, entry, referrer, name, value, rating, created_at)
               SELECT s.project_id, s.id, r.kind, r.path, r.device, r.entry, r.referrer, r.name, r.value, r.rating, r.created_at
               FROM jsonb_to_recordset(:rows) AS r(site_id uuid, kind text, path text, device text, entry boolean, referrer text, name text,
                    value double precision, rating text, created_at timestamptz)
               JOIN observability_sites s ON s.id = r.site_id""",
        ).bind("rows", JsonCodec.write(rows)).fetch().awaitRowsUpdated()
    }

    /** Condición común; [kind] es una constante de esta clase. */
    private fun scope(kind: String, site: UUID?) = "project_id = :p AND kind = '$kind' AND created_at >= :f" + if (site == null) "" else " AND site_id = :s"

    private fun query(sql: String, projectId: UUID, site: UUID?, from: Instant) =
        db.sql(sql).bind("p", projectId).bind("f", ts(from)).let { if (site == null) it else it.bind("s", site) }

    override suspend fun totals(projectId: UUID, site: UUID?, from: Instant, to: Instant): WebTotals =
        query("SELECT count(*) AS views, count(*) FILTER (WHERE entry) AS visits FROM web_events WHERE ${scope("view", site)} AND created_at < :t", projectId, site, from)
            .bind("t", ts(to)).map { r, _ -> WebTotals(r.long("views"), r.long("visits")) }.one().awaitSingle()

    override suspend fun series(projectId: UUID, site: UUID?, from: Instant, bucket: String): List<WebPoint> =
        query(
            """WITH hits AS (
                 SELECT date_trunc(:b, created_at) AS t, count(*) AS views, count(*) FILTER (WHERE entry) AS visits
                 FROM web_events WHERE ${scope("view", site)} GROUP BY 1)
               SELECT g.t, h.views, h.visits
               FROM generate_series(date_trunc(:b, CAST(:f AS timestamptz)), now(), CAST('1 ' || :b AS interval)) AS g(t) LEFT JOIN hits h ON h.t = g.t ORDER BY g.t""",
            projectId, site, from,
        ).bind("b", bucket).map { r, _ -> WebPoint(r.at("t")!!, r.long("views"), r.long("visits")) }.all().collectList().awaitSingle()

    /** Percentil 75, el que usa Google para valorar un sitio. */
    override suspend fun vitals(projectId: UUID, site: UUID?, from: Instant): List<VitalStats> =
        query(
            """SELECT name, percentile_cont(0.75) WITHIN GROUP (ORDER BY value) AS p75, count(*) AS samples, count(*) FILTER (WHERE rating = 'good') AS good,
                      count(*) FILTER (WHERE rating = 'fair') AS fair, count(*) FILTER (WHERE rating = 'poor') AS poor
               FROM web_events WHERE ${scope("vital", site)} GROUP BY name""",
            projectId, site, from,
        ).map { r, _ ->
            val vital = Vital.valueOf(r.str("name")!!)
            val p75 = (r.get("p75") as Number).toDouble()
            VitalStats(vital.name, round(p75, 1000), vital.rating(p75).key, r.long("samples"), r.long("good"), r.long("fair"), r.long("poor"))
        }.all().collectList().awaitSingle().sortedBy { Vital.valueOf(it.name) }

    override suspend fun pages(projectId: UUID, site: UUID?, from: Instant, limit: Int): List<PageStats> =
        query(
            """WITH top AS (SELECT path, count(*) AS views, count(*) FILTER (WHERE entry) AS visits FROM web_events WHERE ${scope("view", site)}
                            GROUP BY path ORDER BY views DESC, path LIMIT :l),
                    lcp AS (SELECT path, percentile_cont(0.75) WITHIN GROUP (ORDER BY value) AS p75 FROM web_events
                            WHERE ${scope("vital", site)} AND name = 'LCP' AND path IN (SELECT path FROM top) GROUP BY path)
               SELECT t.path, t.views, t.visits, l.p75 FROM top t LEFT JOIN lcp l ON l.path = t.path ORDER BY t.views DESC, t.path""",
            projectId, site, from,
        ).bind("l", limit).map { r, _ -> PageStats(r.str("path")!!, r.long("views"), r.long("visits"), (r.get("p75") as? Number)?.toDouble()?.let { round(it, 1) }) }
            .all().collectList().awaitSingle()

    override suspend fun referrers(projectId: UUID, site: UUID?, from: Instant, limit: Int): List<ShareStats> =
        share("referrer", "AND referrer IS NOT NULL", projectId, site, from, limit)

    override suspend fun devices(projectId: UUID, site: UUID?, from: Instant): List<ShareStats> = share("device", "", projectId, site, from, 3)

    /** [column] y [extra] son constantes de esta clase. */
    private suspend fun share(column: String, extra: String, projectId: UUID, site: UUID?, from: Instant, limit: Int): List<ShareStats> =
        query("SELECT $column AS name, count(*) AS c FROM web_events WHERE ${scope("view", site)} $extra GROUP BY 1 ORDER BY c DESC, 1 LIMIT :l", projectId, site, from)
            .bind("l", limit).map { r, _ -> ShareStats(r.str("name")!!, r.long("c")) }.all().collectList().awaitSingle()

    private fun round(value: Double, factor: Int) = Math.round(value * factor).toDouble() / factor

    override suspend fun organizationsWithData(): List<UUID> =
        db.sql("SELECT DISTINCT organization_id FROM projects p WHERE EXISTS (SELECT 1 FROM web_events e WHERE e.project_id = p.id)")
            .map { r, _ -> r.get("organization_id", UUID::class.java)!! }.all().collectList().awaitSingle()

    override suspend fun prune(organizationId: UUID, before: Instant, batch: Int): Long =
        db.sql(
            """DELETE FROM web_events WHERE id IN (SELECT e.id FROM web_events e JOIN projects p ON p.id = e.project_id
               WHERE p.organization_id = :o AND e.created_at < :b LIMIT :l)""",
        ).bind("o", organizationId).bind("b", ts(before)).bind("l", batch).fetch().awaitRowsUpdated().toLong()
}
