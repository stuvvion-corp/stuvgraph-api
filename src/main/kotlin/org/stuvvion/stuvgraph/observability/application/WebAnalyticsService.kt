package org.stuvvion.stuvgraph.observability.application

import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.experiments.application.ExperimentRepository
import org.stuvvion.stuvgraph.experiments.domain.VariantEvent
import org.stuvvion.stuvgraph.observability.domain.PageStats
import org.stuvvion.stuvgraph.observability.domain.Period
import org.stuvvion.stuvgraph.observability.domain.RawEvent
import org.stuvvion.stuvgraph.observability.domain.ShareStats
import org.stuvvion.stuvgraph.observability.domain.Site
import org.stuvvion.stuvgraph.observability.domain.SiteRules
import org.stuvvion.stuvgraph.observability.domain.VitalStats
import org.stuvvion.stuvgraph.observability.domain.WebEvent
import org.stuvvion.stuvgraph.observability.domain.WebOverview
import org.stuvvion.stuvgraph.observability.domain.WebPoint
import org.stuvvion.stuvgraph.observability.domain.WebTotals
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

interface SiteRepository {
    suspend fun list(projectId: UUID): List<Site>
    suspend fun findByKey(siteKey: String): Site?
    /** null si el proyecto ya tiene ese dominio. */
    suspend fun create(projectId: UUID, name: String, domain: String, siteKey: String): Site?
    suspend fun delete(projectId: UUID, id: UUID): Boolean
}

interface WebEventRepository : Prunable {
    suspend fun insert(events: List<WebEvent>)
    suspend fun totals(projectId: UUID, site: UUID?, from: Instant, to: Instant): WebTotals
    suspend fun series(projectId: UUID, site: UUID?, from: Instant, bucket: String): List<WebPoint>
    suspend fun vitals(projectId: UUID, site: UUID?, from: Instant): List<VitalStats>
    suspend fun pages(projectId: UUID, site: UUID?, from: Instant, limit: Int): List<PageStats>
    suspend fun referrers(projectId: UUID, site: UUID?, from: Instant, limit: Int): List<ShareStats>
    suspend fun devices(projectId: UUID, site: UUID?, from: Instant): List<ShareStats>
}

fun interface SiteLimits { suspend fun checkCanCreateSite(organizationId: UUID) }

class WebEventBuffer(repository: WebEventRepository, capacity: Int = 20_000) : WriteBuffer<WebEvent>("web events", capacity, repository::insert)

/** Exposiciones y conversiones de las pruebas A/B. */
class VariantEventBuffer(experiments: ExperimentRepository, capacity: Int = 20_000) : WriteBuffer<VariantEvent>("variant events", capacity, experiments::count)

const val OBSERVABILITY_MANAGE = "observability:manage"

enum class IngestResult { ACCEPTED, UNKNOWN_SITE, WRONG_ORIGIN, TOO_MANY }

class WebAnalyticsService(
    private val sites: SiteRepository, private val events: WebEventRepository, private val buffer: WebEventBuffer, private val limits: SiteLimits,
    private val retention: Retention, private val clock: Clock, private val batchesPerMinute: Int = 600,
    private val variants: VariantEventBuffer? = null,
) {
    private val random = SecureRandom()

    suspend fun sites(ctx: ProjectContext): List<Site> { ctx.require(OBSERVABILITY_READ); return sites.list(ctx.projectId) }

    suspend fun createSite(ctx: ProjectContext, name: String, domain: String): Site {
        ctx.require(OBSERVABILITY_MANAGE)
        val label = SiteRules.name(name)
        val host = SiteRules.domain(domain)
        limits.checkCanCreateSite(ctx.organizationId)
        val key = "site_" + String(CharArray(24) { ALPHABET[random.nextInt(ALPHABET.length)] })
        return sites.create(ctx.projectId, label, host, key) ?: throw ConflictException("site $host already exists")
    }

    suspend fun deleteSite(ctx: ProjectContext, id: UUID) {
        ctx.require(OBSERVABILITY_MANAGE)
        if (!sites.delete(ctx.projectId, id)) throw NotFoundException("site $id")
        known.values.removeIf { it.site?.id == id }
    }

    suspend fun overview(ctx: ProjectContext, period: Period, site: UUID?): WebOverview {
        ctx.require(OBSERVABILITY_READ)
        val (from, days) = retention.start(ctx.organizationId, period)
        val p = ctx.projectId
        return WebOverview(
            period.key, from, days, events.totals(p, site, from, clock.instant()), events.totals(p, site, from.minus(period.length), from),
            events.series(p, site, from, period.bucket), events.vitals(p, site, from), events.pages(p, site, from, 15),
            events.referrers(p, site, from, 10), events.devices(p, site, from),
        )
    }

    // ---------------------------------------------------------------- Recepción pública

    private class Known(val site: Site?, val until: Instant)
    private class Window(val minute: Long, var used: Int)

    /** Evita una consulta por cada envío. Las claves inexistentes también se recuerdan, con tamaño acotado. */
    private val known = ConcurrentHashMap<String, Known>()
    private val windows = ConcurrentHashMap<UUID, Window>()

    private suspend fun site(key: String): Site? {
        val now = clock.instant()
        known[key]?.takeIf { it.until > now }?.let { return it.site }
        if (known.size >= 10_000) known.clear()
        return sites.findByKey(key).also { known[key] = Known(it, now.plus(CACHE)) }
    }

    private fun allowed(site: UUID): Boolean {
        val minute = clock.instant().epochSecond / 60
        val window = windows.compute(site) { _, w -> (if (w?.minute == minute) w else Window(minute, 0)).also { it.used++ } }!!
        return window.used <= batchesPerMinute
    }

    /** La clave es pública, así que se exige que el envío venga del dominio registrado. Fuera de un navegador el origen se puede falsificar: por eso hay además un límite por sitio. */
    suspend fun ingest(siteKey: String?, originHost: String?, raw: List<RawEvent>): IngestResult {
        if (!SiteRules.isKey(siteKey)) return IngestResult.UNKNOWN_SITE
        val site = site(siteKey!!) ?: return IngestResult.UNKNOWN_SITE
        if (!site.accepts(originHost?.lowercase())) return IngestResult.WRONG_ORIGIN
        if (!allowed(site.id)) return IngestResult.TOO_MANY
        val now = clock.instant()
        raw.take(MAX_EVENTS).forEach { e ->
            e.toEvent(site, now)?.let(buffer::record)
            e.toVariantEvent(site)?.let { variants?.record(it) }
        }
        return IngestResult.ACCEPTED
    }

    private companion object {
        const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"
        const val MAX_EVENTS = 50
        val CACHE: Duration = Duration.ofMinutes(1)
    }
}
