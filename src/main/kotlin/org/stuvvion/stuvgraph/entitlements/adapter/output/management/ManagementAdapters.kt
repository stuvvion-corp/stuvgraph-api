package org.stuvvion.stuvgraph.entitlements.adapter.output.management

import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.client.awaitBody
import org.stuvvion.stuvgraph.entitlements.api.OrgEntitlements
import org.stuvvion.stuvgraph.entitlements.api.UsageReporter
import org.stuvvion.stuvgraph.entitlements.application.EntitlementSource

/** Token de cuenta de servicio de Management (client_credentials). Se cachea hasta poco antes de caducar. Nunca se registra. */
class ServiceTokenProvider(
    private val web: WebClient,
    private val tokenUrl: String,
    private val clientId: String,
    private val clientSecret: String,
    private val clock: Clock,
) {
    private data class Cached(val token: String, val expiresAt: Instant)
    @Volatile private var cached: Cached? = null
    private val lock = Mutex()

    suspend fun token(forceRefresh: Boolean = false): String {
        cached?.takeIf { !forceRefresh && it.expiresAt.isAfter(clock.instant()) }?.let { return it.token }
        return lock.withLock {
            val again = cached
            if (!forceRefresh && again != null && again.expiresAt.isAfter(clock.instant())) return again.token
            val form = LinkedMultiValueMap<String, String>().apply {
                add("grant_type", "client_credentials"); add("client_id", clientId); add("client_secret", clientSecret)
            }
            val resp = web.post().uri(tokenUrl).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form)).retrieve().awaitBody<Map<String, Any?>>()
            val t = resp["access_token"] as? String ?: error("token endpoint returned no access_token")
            val ttl = (resp["expires_in"] as? Number)?.toLong() ?: 300L
            cached = Cached(t, clock.instant().plusSeconds((ttl - 30).coerceAtLeast(30)))
            t
        }
    }
}

/** GET /api/v1/organizations/{id}/entitlements?appKey=stuvgraph (mismo contrato que usa el CMS PHP y StuvCommerce). */
class ManagementEntitlementSource(
    private val web: WebClient,
    private val tokens: ServiceTokenProvider,
    private val appKey: String,
) : EntitlementSource {

    override suspend fun fetch(organizationId: UUID): OrgEntitlements? {
        val token = tokens.token()
        val body = try {
            web.get().uri { it.path("/api/v1/organizations/{id}/entitlements").queryParam("appKey", appKey).build(organizationId) }
                .headers { it.setBearerAuth(token) }.retrieve().awaitBody<Map<String, Any?>>()
        } catch (e: WebClientResponseException) {
            when (e.statusCode) {
                HttpStatus.NOT_FOUND -> return null
                HttpStatus.UNAUTHORIZED -> { tokens.token(forceRefresh = true); throw e }
                else -> throw e
            }
        }
        return map(body)
    }

    internal companion object {
        private val ACTIVE = setOf("TRIAL", "ACTIVE")

        @Suppress("UNCHECKED_CAST")
        fun map(payload: Map<String, Any?>): OrgEntitlements {
            val grants = (payload["grants"] as? List<Map<String, Any?>>).orEmpty()
            fun int(key: String): Long? = grants.firstOrNull { it["key"] == key }?.get("intValue")?.let { (it as? Number)?.toLong() }
            val modules = grants.mapNotNull { g ->
                val key = g["key"] as? String ?: return@mapNotNull null
                val on = (g["boolValue"] as? Boolean) ?: true
                if (key.startsWith("module.") && on) key.removePrefix("module.") else null
            }.toSet()
            return OrgEntitlements(
                active = (payload["status"] as? String) in ACTIVE,
                modules = modules,
                entriesMax = int("cms.entries.max"),
                contentTypesMax = int("cms.content_types.max"),
                aiTokensMonthly = int("ai.tokens.monthly"),
                projectsMax = int("cms.projects.max"),
                apiKeysMax = int("cms.api_keys.max"),
                webhooksMax = int("cms.webhooks.max"),
                localesMax = int("cms.locales.max"),
                logRetentionDays = int("observability.log_retention_days"),
                sitesMax = int("observability.projects.max"),
            )
        }
    }
}

/** POST /api/v1/usage/events. Idempotente por eventId. Un evento rechazado se registra (solo el código) y no se reintenta. */
class ManagementUsageReporter(
    private val web: WebClient,
    private val tokens: ServiceTokenProvider,
    private val appKey: String,
    private val clock: Clock,
) : UsageReporter {
    private val log = LoggerFactory.getLogger(javaClass)

    override suspend fun report(organizationId: UUID, eventId: UUID, metric: String, quantity: Long, unit: String) {
        val event = mapOf(
            "eventId" to eventId.toString(), "organizationId" to organizationId.toString(), "appKey" to appKey,
            "metric" to metric, "kind" to "USAGE", "quantity" to quantity, "unit" to unit,
            "occurredAt" to clock.instant().toString(), "correlationId" to "stuvgraph-$eventId",
        )
        val token = tokens.token()
        val body = web.post().uri("/api/v1/usage/events").headers { it.setBearerAuth(token) }
            .bodyValue(mapOf("events" to listOf(event))).retrieve().awaitBody<Map<String, Any?>>()
        (body["rejected"] as? List<*>).orEmpty().forEach { log.error("usage event {} rejected by Management: {}", eventId, (it as? Map<*, *>)?.get("code")) }
    }
}
