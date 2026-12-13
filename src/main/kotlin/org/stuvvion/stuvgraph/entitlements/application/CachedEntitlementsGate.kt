package org.stuvvion.stuvgraph.entitlements.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.slf4j.LoggerFactory
import org.stuvvion.stuvgraph.entitlements.api.OrgEntitlements

fun interface EntitlementSource {
    /** null = la organización no tiene suscripción a esta app. Lanza si Management no está disponible. */
    suspend fun fetch(organizationId: UUID): OrgEntitlements?
}

/** TTL corto; si Management falla se usa el último dato dentro de [staleGrace] y después se deniega (fail-closed). */
class CachedEntitlementsGate(
    private val source: EntitlementSource,
    private val clock: Clock,
    private val ttl: Duration,
    private val staleGrace: Duration,
) : EntitlementsGate {
    private data class Item(val value: OrgEntitlements, val at: Instant)
    private val cache = ConcurrentHashMap<UUID, Item>()
    private val log = LoggerFactory.getLogger(javaClass)

    override suspend fun forOrganization(organizationId: UUID): OrgEntitlements {
        val now = clock.instant()
        val hit = cache[organizationId]
        if (hit != null && Duration.between(hit.at, now) <= ttl) return hit.value
        return try {
            val fetched = source.fetch(organizationId)
            if (fetched == null) log.warn("entitlements: Management has no StuvGraph subscription for organization {}", organizationId)
            else if (!fetched.active) log.warn("entitlements: organization {} has a non-active StuvGraph subscription", organizationId)
            val fresh = fetched ?: OrgEntitlements.NONE
            cache[organizationId] = Item(fresh, now)
            fresh
        } catch (e: Exception) {
            log.warn("entitlements: could not read organization {} from Management ({}: {}); using {}", organizationId, e.javaClass.simpleName, e.message?.take(200), if (hit != null && Duration.between(hit.at, now) <= staleGrace) "stale cache" else "deny")
            if (hit != null && Duration.between(hit.at, now) <= staleGrace) hit.value else OrgEntitlements.NONE
        }
    }
}
