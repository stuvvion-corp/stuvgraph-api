package org.stuvvion.stuvgraph.access.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ApiKeyHasher
import org.stuvvion.stuvgraph.access.domain.ProjectContext

/** Resuelve el [ProjectContext] de cada credencial. Devuelve null ante cualquier credencial no válida (→ 401). */
class AccessService(
    private val keys: ApiKeyRepository,
    private val projects: ProjectRepository,
    private val clock: Clock,
) {
    suspend fun fromApiKey(plain: String): ProjectContext? {
        if (!ApiKeyHasher.looksValid(plain)) return null
        val key = keys.findByHash(ApiKeyHasher.hash(plain)) ?: return null
        val now = clock.instant()
        if (!key.usableAt(now)) return null
        runCatching { keys.touch(key.id, now) }
        return key.toContext()
    }

    /**
     * Usuario del panel/app con JWT de Management. El proyecto pedido debe pertenecer a su organización; si no, se trata
     * como inexistente (null → 404 en la capa web), igual que un recurso ajeno.
     */
    suspend fun fromManagementUser(subject: String, organizationId: UUID, role: String, requestedProject: UUID?): ProjectContext? {
        val project = if (requestedProject != null) projects.find(requestedProject) else projects.firstOfOrganization(organizationId)
        if (project == null || project.organizationId != organizationId) return null
        return ProjectContext(project.id, organizationId, "user:$subject", Abilities.forRole(role), role = role.uppercase())
    }
}
