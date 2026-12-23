package org.stuvvion.stuvgraph.observability.domain

import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.experiments.domain.VariantEvent
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

/** Sitio del cliente que envía visitas y Web Vitals. [siteKey] es pública (va en su HTML): solo sirve para enviar eventos desde [domain]. */
data class Site(val id: UUID, val projectId: UUID, val name: String, val domain: String, val siteKey: String, val createdAt: Instant, val lastSeenAt: Instant? = null) {
    /** El dominio registrado y sus subdominios. */
    fun accepts(host: String?): Boolean = host != null && (host == domain || host.endsWith(".$domain"))
}

object SiteRules {
    private val DOMAIN = Regex("^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$")
    private val KEY = Regex("^site_[A-Za-z0-9]{24}$")

    fun name(raw: String): String = raw.trim().takeIf { it.length in 1..120 } ?: throw InvalidInputException("invalid name", mapOf("name" to "1-120 characters"))

    /** Admite que se pegue la URL completa. `www.` se quita: el dominio ya incluye sus subdominios. */
    fun domain(raw: String): String {
        val host = raw.trim().lowercase().substringAfter("://").substringBefore('/').substringBefore('?').substringBefore(':').removePrefix("www.")
        if (host.length > 253 || !DOMAIN.matches(host)) throw InvalidInputException("invalid domain", mapOf("domain" to "example.com"))
        return host
    }

    fun isKey(raw: String?) = raw != null && KEY.matches(raw)
}

enum class Rating(val key: String) { GOOD("good"), FAIR("fair"), POOR("poor") }

/** Umbrales de Google para cada métrica (milisegundos; CLS no tiene unidad). */
enum class Vital(private val good: Double, private val poor: Double, private val max: Double) {
    LCP(2500.0, 4000.0, 600_000.0), INP(200.0, 500.0, 600_000.0), CLS(0.1, 0.25, 100.0), FCP(1800.0, 3000.0, 600_000.0), TTFB(800.0, 1800.0, 600_000.0);

    fun rating(value: Double) = when { value <= good -> Rating.GOOD; value <= poor -> Rating.FAIR; else -> Rating.POOR }
    fun valid(value: Double) = value.isFinite() && value in 0.0..max
}

/** Evento ya validado. La valoración la decide el servidor, no el navegador. */
data class WebEvent(
    val projectId: UUID, val siteId: UUID, val path: String, val device: String, val entry: Boolean, val referrer: String?,
    val vital: Vital?, val value: Double?, val createdAt: Instant,
)

/** Lo que manda el navegador: nada de aquí es fiable. */
data class RawEvent(
    val type: String? = null, val path: String? = null, val device: String? = null, val entry: Boolean? = null, val referrer: String? = null,
    val name: String? = null, val value: Double? = null, val experiment: String? = null, val variant: String? = null,
) {
    /** Aviso de una prueba A/B. Que exista y esté en marcha se comprueba al sumarlo. */
    fun toVariantEvent(site: Site): VariantEvent? {
        if (type != "exposure" && type != "conversion") return null
        val id = experiment?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
        return variant?.takeIf { it.length in 1..40 }?.let { VariantEvent(site.projectId, id, it, conversion = type == "conversion") }
    }

    /** null = evento no válido, que se ignora sin rechazar el resto del envío. */
    fun toEvent(site: Site, now: Instant): WebEvent? {
        val clean = path?.substringBefore('?')?.substringBefore('#')?.filterNot { it.isISOControl() || it.isSurrogate() }?.take(500)?.takeIf { it.startsWith('/') } ?: return null
        val screen = device?.takeIf { it in DEVICES } ?: return null
        return when (type) {
            "view" -> WebEvent(site.projectId, site.id, clean, screen, entry == true, referrer?.lowercase()?.takeIf { it.length <= 253 && HOST.matches(it) }, null, null, now)
            "vital" -> {
                val vital = Vital.entries.firstOrNull { it.name == name } ?: return null
                val v = value?.takeIf(vital::valid) ?: return null
                WebEvent(site.projectId, site.id, clean, screen, false, null, vital, v, now)
            }
            else -> null
        }
    }

    private companion object {
        val DEVICES = setOf("mobile", "tablet", "desktop")
        val HOST = Regex("^[a-z0-9.-]+$")
    }
}

data class WebTotals(val views: Long, val visits: Long)
data class WebPoint(val at: Instant, val views: Long, val visits: Long)
data class VitalStats(val name: String, val p75: Double, val rating: String, val samples: Long, val good: Long, val fair: Long, val poor: Long)
data class PageStats(val path: String, val views: Long, val visits: Long, val lcpP75: Double?)
data class ShareStats(val name: String, val count: Long)

data class WebOverview(
    val period: String, val from: Instant, val retentionDays: Long, val totals: WebTotals, val previous: WebTotals, val series: List<WebPoint>,
    val vitals: List<VitalStats>, val pages: List<PageStats>, val referrers: List<ShareStats>, val devices: List<ShareStats>,
)
