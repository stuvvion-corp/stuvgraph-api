package org.stuvvion.stuvgraph.entitlements.api

import java.util.UUID

/** Lo que el plan de la organización (decidido por Management) permite en StuvGraph. null = sin límite. */
data class OrgEntitlements(
    val active: Boolean,
    val modules: Set<String>,
    val entriesMax: Long?,
    val contentTypesMax: Long?,
    val aiTokensMonthly: Long?,
    val projectsMax: Long? = null,
    val apiKeysMax: Long? = null,
    val webhooksMax: Long? = null,
    val localesMax: Long? = null,
    /** Días de registros de peticiones. null = el valor por defecto de la app. */
    val logRetentionDays: Long? = null,
    /** Sitios que pueden enviar visitas y Web Vitals. */
    val sitesMax: Long? = null,
) {
    fun hasModule(name: String) = active && ("*" in modules || name in modules)

    companion object {
        val NONE = OrgEntitlements(false, emptySet(), 0, 0, 0, 0, 0, 0, 0, sitesMax = 0)
        /** Solo para desarrollo local sin Management (perfil dev). */
        val UNLIMITED = OrgEntitlements(true, setOf("*"), null, null, null)
    }
}

interface EntitlementsGate {
    /** Nunca lanza: si Management no responde y no hay dato fresco, devuelve [OrgEntitlements.NONE] (fail-closed). */
    suspend fun forOrganization(organizationId: UUID): OrgEntitlements
}

/** Informa de consumo a Management (idempotente por `eventId`). */
fun interface UsageReporter {
    suspend fun report(organizationId: UUID, eventId: UUID, metric: String, quantity: Long, unit: String)
}
