package org.stuvvion.stuvgraph.entitlements.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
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

    override suspend fun forOrganization(organizationId: UUID): OrgEntitlements {
        val now = clock.instant()
        val hit = cache[organizationId]
        if (hit != null && Duration.between(hit.at, now) <= ttl) return hit.value
        return try {
            val fresh = source.fetch(organizationId) ?: OrgEntitlements.NONE
            cache[organizationId] = Item(fresh, now)
            fresh
        } catch (e: Exception) {
            if (hit != null && Duration.between(hit.at, now) <= staleGrace) hit.value else OrgEntitlements.NONE
        }
    }
}
