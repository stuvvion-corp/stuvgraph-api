package org.stuvvion.stuvgraph.workspace

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.stuvvion.stuvgraph.access.domain.ApiKeyHasher
import org.stuvvion.stuvgraph.access.domain.PanelUser
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.support.MutableClock
import org.stuvvion.stuvgraph.support.NoLimits
import org.stuvvion.stuvgraph.workspace.application.ApiKeyAdminRepository
import org.stuvvion.stuvgraph.workspace.application.ProjectAdminRepository
import org.stuvvion.stuvgraph.workspace.application.WorkspaceService
import org.stuvvion.stuvgraph.workspace.domain.ApiKeyView
import org.stuvvion.stuvgraph.workspace.domain.Project
import org.stuvvion.stuvgraph.workspace.domain.WorkspaceRules

class WorkspaceTest {
    private val clock = MutableClock()

    private class Projects(private val clock: MutableClock) : ProjectAdminRepository {
        val items = mutableListOf<Project>()
        override suspend fun listByOrganization(organizationId: UUID) = items.filter { it.organizationId == organizationId }
        override suspend fun find(organizationId: UUID, id: UUID) = items.firstOrNull { it.organizationId == organizationId && it.id == id }
        override suspend fun slugTaken(organizationId: UUID, slug: String) = items.any { it.organizationId == organizationId && it.slug == slug }
        override suspend fun insert(organizationId: UUID, name: String, slug: String, defaultLocale: String, locales: List<String>) =
            Project(UUID.randomUUID(), organizationId, name, slug, defaultLocale, locales, clock.now).also { items += it }
        override suspend fun update(organizationId: UUID, id: UUID, name: String, defaultLocale: String, locales: List<String>) =
            find(organizationId, id)?.copy(name = name, defaultLocale = defaultLocale, locales = locales)?.also { u -> items.replaceAll { if (it.id == id) u else it } }
    }

    private class Keys : ApiKeyAdminRepository {
        val items = mutableListOf<Pair<UUID, ApiKeyView>>()
        val hashes = mutableListOf<String>()
        override suspend fun list(projectId: UUID) = items.filter { it.first == projectId }.map { it.second }
        override suspend fun insert(projectId: UUID, name: String, environment: String, prefix: String, tokenHash: String, abilities: List<String>, expiresAt: Instant?): ApiKeyView {
            hashes += tokenHash
            return ApiKeyView(UUID.randomUUID(), name, environment, prefix, abilities, expiresAt, null, null, Instant.EPOCH).also { items += projectId to it }
        }
        override suspend fun revoke(projectId: UUID, id: UUID, at: Instant): Boolean {
            val i = items.indexOfFirst { it.first == projectId && it.second.id == id }
            if (i < 0) return false
            items[i] = projectId to items[i].second.copy(revokedAt = at); return true
        }
    }

    @Test fun `owners create projects with normalized slug and validated locales, editors cannot`() = runBlocking<Unit> {
        val projects = Projects(clock)
        val service = WorkspaceService(projects, Keys(), NoLimits, clock)
        val org = UUID.randomUUID()
        val owner = PanelUser("u1", org, "OWNER")
        val p = service.createProject(owner, "Sitio Público Ñandú", null, "es", listOf("en", "es-MX"))
        assertEquals("sitio-publico-nandu", p.slug)
        assertEquals(listOf("es", "en", "es-MX"), p.locales)
        assertFailsWith<ConflictException> { service.createProject(owner, "Otro", "sitio-publico-nandu", "es", emptyList()) }
        assertFailsWith<InvalidInputException> { service.createProject(owner, "Otro", null, "ES_es", emptyList()) }
        assertFailsWith<ForbiddenOperationException> { service.createProject(PanelUser("u2", org, "EDITOR"), "X", null, "es", emptyList()) }
        assertEquals(1, service.projects(PanelUser("u2", org, "VIEWER")).size)
        assertEquals(0, service.projects(PanelUser("u3", UUID.randomUUID(), "OWNER")).size, "other organization")
        assertEquals("Nuevo", service.updateProject(owner, p.id, "Nuevo", "en", listOf("es")).name)
    }

    @Test fun `api keys are shown once, stored hashed, managed only by panel admins`() = runBlocking<Unit> {
        val keys = Keys()
        val service = WorkspaceService(Projects(clock), keys, NoLimits, clock)
        val project = UUID.randomUUID()
        val admin = ProjectContext(project, UUID.randomUUID(), "user:u1", setOf("*"))
        val created = service.createApiKey(admin, "Sitio", "live", listOf("entries:read", "content-types:read"), null)
        assertTrue(ApiKeyHasher.looksValid(created.token))
        assertEquals(listOf(ApiKeyHasher.hash(created.token)), keys.hashes)
        assertEquals(created.token.take(16), created.key.prefix)
        assertFailsWith<InvalidInputException> { service.createApiKey(admin, "x", "prod", listOf("*"), null) }
        assertFailsWith<InvalidInputException> { service.createApiKey(admin, "x", "live", listOf(WorkspaceRules.API_KEYS_MANAGE), null) }
        assertFailsWith<InvalidInputException> { service.createApiKey(admin, "x", "live", listOf("*"), clock.now.minusSeconds(1)) }
        val apiKeyCaller = ProjectContext(project, admin.organizationId, "key:abc", setOf("*"))
        assertFailsWith<ForbiddenOperationException> { service.createApiKey(apiKeyCaller, "x", "live", listOf("*"), null) }
        val editor = ProjectContext(project, admin.organizationId, "user:u2", setOf("entries:*"))
        assertFailsWith<ForbiddenOperationException> { service.apiKeys(editor) }
        service.revokeApiKey(admin, created.key.id)
        assertEquals(clock.now, service.apiKeys(admin).single().revokedAt)
    }
}
