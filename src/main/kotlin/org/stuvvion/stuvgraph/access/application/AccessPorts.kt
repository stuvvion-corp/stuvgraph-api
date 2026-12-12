package org.stuvvion.stuvgraph.access.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.access.domain.ApiKey

interface ApiKeyRepository {
    suspend fun findByHash(tokenHash: String): ApiKey?
    suspend fun touch(id: UUID, at: Instant)
}

data class ProjectRef(val id: UUID, val organizationId: UUID, val defaultLocale: String, val locales: List<String>)

interface ProjectRepository {
    suspend fun find(id: UUID): ProjectRef?
    /** Proyecto más antiguo de la organización (sesión de panel sin `X-Project-Id`). */
    suspend fun firstOfOrganization(organizationId: UUID): ProjectRef?
}
