package org.stuvvion.stuvgraph.entitlements.application

import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.r2dbc.core.DatabaseClient
import org.stuvvion.stuvgraph.content.application.port.ContentLimits
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.stuvvion.stuvgraph.shared.domain.EntitlementException

/** Límites del plan para crear contenido. Se cuentan por ORGANIZACIÓN (todos sus proyectos), como en el CMS original. */
class PlanContentLimits(private val gate: EntitlementsGate, private val db: DatabaseClient) : ContentLimits {

    override suspend fun checkCanCreateEntry(projectId: UUID, organizationId: UUID) {
        val e = gate.forOrganization(organizationId)
        if (!e.active) throw EntitlementException("organization has no active StuvGraph plan")
        val max = e.entriesMax ?: return
        if (count("SELECT count(*) AS c FROM entries x JOIN projects p ON p.id = x.project_id WHERE p.organization_id = :o AND x.deleted_at IS NULL", organizationId) >= max) {
            throw EntitlementException("plan limit reached: cms.entries.max=$max")
        }
    }

    override suspend fun checkCanCreateType(projectId: UUID, organizationId: UUID) {
        val e = gate.forOrganization(organizationId)
        if (!e.active) throw EntitlementException("organization has no active StuvGraph plan")
        val max = e.contentTypesMax ?: return
        if (count("SELECT count(*) AS c FROM content_types x JOIN projects p ON p.id = x.project_id WHERE p.organization_id = :o", organizationId) >= max) {
            throw EntitlementException("plan limit reached: cms.content_types.max=$max")
        }
    }

    private suspend fun count(sql: String, org: UUID): Long =
        db.sql(sql).bind("o", org).map { r, _ -> r.get("c", java.lang.Long::class.java)!!.toLong() }.one().awaitSingle()
}
