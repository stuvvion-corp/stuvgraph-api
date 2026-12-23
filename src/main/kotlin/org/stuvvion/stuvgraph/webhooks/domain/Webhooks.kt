package org.stuvvion.stuvgraph.webhooks.domain

import java.net.InetAddress
import java.net.URI
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

data class Webhook(
    val id: UUID,
    val projectId: UUID,
    val name: String,
    val url: String,
    val events: Set<String>,
    val environment: String,
    val active: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant,
    val kind: WebhookKind = WebhookKind.CUSTOM,
)

/** CUSTOM: evento firmado. DEPLOY: Vercel, Netlify y similares, que solo necesitan un aviso. SLACK: mensaje legible (también Mattermost). */
enum class WebhookKind {
    CUSTOM, DEPLOY, SLACK;

    /** Un despliegue solo hace falta cuando cambia lo que ve el público: guardar un borrador no lo dispara. */
    fun wants(event: String, payload: Map<String, Any?>): Boolean =
        this != DEPLOY || event in setOf("entry.published", "entry.unpublished") || (event in setOf("entry.updated", "entry.deleted") && payload["live"] == true)
}

/** Registro de una entrega (lo que ve el cliente en el panel; nunca incluye el secreto ni el cuerpo de la respuesta). */
data class DeliveryLog(
    val id: UUID,
    val eventType: String,
    val attempts: Int,
    val delivered: Boolean,
    val responseCode: Int?,
    val lastError: String?,
    val nextAttemptAt: Instant?,
    val createdAt: Instant,
)

object WebhookEvents {
    /** Eventos que emite este servicio. `entry.*` y `*` suscriben a grupos. */
    val CATALOG: Set<String> = linkedSetOf(
        "entry.created", "entry.updated", "entry.deleted", "entry.published", "entry.unpublished", "entry.scheduled", "entry.review_requested",
        "media.uploaded", "media.deleted",
    )
    const val TEST = "webhook.test"

    fun matches(subscribed: Set<String>, event: String): Boolean =
        "*" in subscribed || event in subscribed || "${event.substringBefore('.')}.*" in subscribed

    fun validate(events: Collection<String>): Set<String> {
        if (events.isEmpty()) throw InvalidInputException("events must not be empty", mapOf("events" to "required"))
        val groups = CATALOG.map { it.substringBefore('.') + ".*" }.toSet()
        val unknown = events.filterNot { it == "*" || it in CATALOG || it in groups }
        if (unknown.isNotEmpty()) throw InvalidInputException("unknown events", mapOf("events" to "unknown: ${unknown.joinToString()}"))
        return events.toCollection(linkedSetOf())
    }
}

object SlackMessage {
    private val ACTIONS = mapOf(
        "entry.created" to "Created", "entry.updated" to "Updated", "entry.deleted" to "Deleted", "entry.published" to "Published", "entry.unpublished" to "Unpublished",
        "entry.scheduled" to "Scheduled", "entry.review_requested" to "Ready for review", "media.uploaded" to "File uploaded", "media.deleted" to "File deleted",
    )

    fun of(event: String, payload: Map<String, Any?>): String {
        if (event == WebhookEvents.TEST) return "StuvGraph is connected to this channel."
        val attributes = payload["attributes"] as? Map<*, *>
        val title = (attributes?.get("title") ?: attributes?.get("fileName"))?.toString()?.takeIf { it.isNotBlank() }?.take(200)
        return "${ACTIONS[event] ?: event}: " + (title?.let { "*${escape(it)}*" } ?: "`${payload["id"]}`") + " (${escape(payload["type"].toString())})"
    }

    /** Lo que Slack exige: sin esto, un título podría mencionar a todo el canal o esconder un enlace. */
    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('\n', ' ')
}

/**
 * Firma compatible con el CMS Laravel: `X-CMS-Signature` = HMAC-SHA256 en hex del cuerpo crudo.
 * Además `X-Stuvgraph-Signature: t=<epoch>,v1=<hex(HMAC(secret, "<t>." + cuerpo))>` para que el receptor pueda rechazar repeticiones.
 */
object WebhookSignature {
    fun hex(secret: String, body: ByteArray): String = hmac(secret, body)
    fun timestamped(secret: String, epochSeconds: Long, body: ByteArray): String =
        "t=$epochSeconds,v1=" + hmac(secret, "$epochSeconds.".toByteArray() + body)

    private fun hmac(secret: String, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return HexFormat.of().formatHex(mac.doFinal(data))
    }
}

/**
 * Destinos permitidos. Solo https (http únicamente si se habilita para desarrollo), sin credenciales en la URL y sin
 * direcciones internas escritas literalmente. La resolución DNS se vuelve a comprobar al conectar (adaptador HTTP),
 * para que un nombre público que resuelve a una IP interna tampoco llegue a la red privada ni a los metadatos de EC2.
 */
object WebhookUrlPolicy {
    /** `allowInternal` (solo desarrollo y pruebas) acepta http y destinos locales. */
    fun check(raw: String, allowInternal: Boolean = false): String {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: throw invalid("invalid url")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && !(allowInternal && scheme == "http")) throw invalid("url must use https")
        if (uri.host.isNullOrBlank()) throw invalid("url must have a host")
        if (uri.userInfo != null) throw invalid("url must not contain credentials")
        if (raw.length > 2048) throw invalid("url too long")
        if (allowInternal) return uri.toString()
        val host = uri.host.trim('[', ']').lowercase()
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".internal") || host.endsWith(".local")) throw invalid("internal host not allowed")
        if (looksLikeIp(host) && !isPublic(InetAddress.getByName(host))) throw invalid("internal address not allowed")
        return uri.toString()
    }

    /** Dirección enrutable en Internet (no loopback, privada, enlace local —incluye 169.254.169.254—, CGNAT, multicast ni reservada). */
    fun isPublic(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
        val b = a.address
        if (b.size == 4) {
            val o0 = b[0].toInt() and 0xff; val o1 = b[1].toInt() and 0xff
            if (o0 == 0 || o0 >= 240) return false                       // 0/8, 240/4 y broadcast
            if (o0 == 100 && o1 in 64..127) return false                 // 100.64/10 CGNAT
            if (o0 == 192 && o1 == 0 && (b[2].toInt() and 0xff) == 0) return false // 192.0.0/24
            if (o0 == 198 && (o1 == 18 || o1 == 19)) return false        // 198.18/15
        } else {
            val first = b[0].toInt() and 0xff
            if (first and 0xfe == 0xfc) return false                     // fc00::/7 ULA
            val mapped = b.take(10).all { it.toInt() == 0 } && (b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff
            if (mapped) return isPublic(InetAddress.getByAddress(b.copyOfRange(12, 16)))
        }
        return true
    }

    private fun looksLikeIp(host: String) = host.contains(':') || host.matches(Regex("^[0-9.]+$"))
    private fun invalid(msg: String) = InvalidInputException(msg, mapOf("url" to msg))
}
