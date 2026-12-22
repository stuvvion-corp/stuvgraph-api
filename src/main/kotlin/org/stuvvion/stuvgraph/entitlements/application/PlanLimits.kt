package org.stuvvion.stuvgraph.entitlements.application

import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.r2dbc.core.DatabaseClient
import org.stuvvion.stuvgraph.content.application.port.ContentLimits
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.stuvvion.stuvgraph.entitlements.api.OrgEntitlements
import org.stuvvion.stuvgraph.observability.application.SiteLimits
import org.stuvvion.stuvgraph.shared.domain.EntitlementException
import org.stuvvion.stuvgraph.webhooks.application.WebhookLimits
import org.stuvvion.stuvgraph.workspace.application.WorkspaceLimits

/**
 * Límites del plan al crear. Se cuentan por ORGANIZACIÓN (todos sus proyectos), como en el CMS original; los idiomas, por
 * proyecto. Solo frenan altas: lo que ya existe por encima del límite sigue funcionando.
 */
class PlanLimits(private val gate: EntitlementsGate, private val db: DatabaseClient) : ContentLimits, WorkspaceLimits, WebhookLimits, SiteLimits {

    override suspend fun checkCanCreateEntry(projectId: UUID, organizationId: UUID) =
        checkCount(organizationId, "cms.entries.max", "entries x JOIN projects p ON p.id = x.project_id", "x.deleted_at IS NULL") { it.entriesMax }

    override suspend fun checkCanCreateType(projectId: UUID, organizationId: UUID) =
        checkCount(organizationId, "cms.content_types.max", "content_types x JOIN projects p ON p.id = x.project_id") { it.contentTypesMax }

    override suspend fun checkCanCreateProject(organizationId: UUID) =
        checkCount(organizationId, "cms.projects.max", "projects p") { it.projectsMax }

    /** Las claves revocadas o caducadas no ocupan plaza. */
    override suspend fun checkCanCreateApiKey(organizationId: UUID) =
        checkCount(
            organizationId, "cms.api_keys.max", "api_keys x JOIN projects p ON p.id = x.project_id",
            "x.revoked_at IS NULL AND (x.expires_at IS NULL OR x.expires_at > now())",
        ) { it.apiKeysMax }

    override suspend fun checkCanCreateWebhook(organizationId: UUID) =
        checkCount(organizationId, "cms.webhooks.max", "webhooks x JOIN projects p ON p.id = x.project_id") { it.webhooksMax }

    override suspend fun checkCanCreateSite(organizationId: UUID) =
        checkCount(organizationId, "observability.projects.max", "observability_sites x JOIN projects p ON p.id = x.project_id") { it.sitesMax }

    override suspend fun checkLocales(organizationId: UUID, count: Int) {
        val max = activePlan(organizationId).localesMax ?: return
        if (count > max) throw reached("cms.locales.max", max)
    }

    private suspend fun activePlan(org: UUID): OrgEntitlements =
        gate.forOrganization(org).also { if (!it.active) throw EntitlementException("organization has no active StuvGraph plan") }

    /** [from] y [where] son constantes de esta clase; nunca reciben datos de la petición. */
    private suspend fun checkCount(org: UUID, key: String, from: String, where: String = "true", limit: (OrgEntitlements) -> Long?) {
        val max = limit(activePlan(org)) ?: return
        val used = db.sql("SELECT count(*) AS c FROM $from WHERE p.organization_id = :o AND $where").bind("o", org)
            .map { r, _ -> r.get("c", java.lang.Long::class.java)!!.toLong() }.one().awaitSingle()
        if (used >= max) throw reached(key, max)
    }

    private fun reached(key: String, max: Long) = EntitlementException("plan limit reached: $key=$max")
}
