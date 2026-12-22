package org.stuvvion.stuvgraph.workspace.application

import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.access.domain.ApiKeyHasher
import org.stuvvion.stuvgraph.access.domain.PanelUser
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.workspace.domain.ApiKeyView
import org.stuvvion.stuvgraph.workspace.domain.Project
import org.stuvvion.stuvgraph.workspace.domain.WorkspaceRules

interface ProjectAdminRepository {
    suspend fun listByOrganization(organizationId: UUID): List<Project>
    suspend fun find(organizationId: UUID, id: UUID): Project?
    suspend fun slugTaken(organizationId: UUID, slug: String): Boolean
    suspend fun insert(organizationId: UUID, name: String, slug: String, defaultLocale: String, locales: List<String>): Project
    suspend fun update(organizationId: UUID, id: UUID, name: String, defaultLocale: String, locales: List<String>): Project?
}

interface ApiKeyAdminRepository {
    suspend fun list(projectId: UUID): List<ApiKeyView>
    suspend fun insert(projectId: UUID, name: String, environment: String, prefix: String, tokenHash: String, abilities: List<String>, expiresAt: Instant?): ApiKeyView
    suspend fun revoke(projectId: UUID, id: UUID, at: Instant): Boolean
}

/** Límites del plan (Management) para proyectos, claves e idiomas. Lanzan `EntitlementException` si no se puede. */
interface WorkspaceLimits {
    suspend fun checkCanCreateProject(organizationId: UUID)
    suspend fun checkCanCreateApiKey(organizationId: UUID)
    /** [count] idiomas en un mismo proyecto. */
    suspend fun checkLocales(organizationId: UUID, count: Int)
}

data class CreatedApiKey(val key: ApiKeyView, val token: String)

/** Proyectos de la organización y claves API: lo que el panel necesita además del contenido. */
class WorkspaceService(
    private val projects: ProjectAdminRepository,
    private val keys: ApiKeyAdminRepository,
    private val limits: WorkspaceLimits,
    private val clock: Clock,
) {
    private val random = SecureRandom()
    private val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    suspend fun projects(user: PanelUser): List<Project> = projects.listByOrganization(user.organizationId)

    suspend fun createProject(user: PanelUser, name: String, slug: String?, defaultLocale: String, locales: List<String>): Project {
        if (!user.canManage) throw ForbiddenOperationException("only owners and admins create projects")
        val n = WorkspaceRules.name(name)
        val s = WorkspaceRules.slug(slug, n)
        val (d, all) = WorkspaceRules.locales(defaultLocale, locales)
        if (projects.slugTaken(user.organizationId, s)) throw ConflictException("project slug $s already used")
        limits.checkCanCreateProject(user.organizationId)
        limits.checkLocales(user.organizationId, all.size)
        return projects.insert(user.organizationId, n, s, d, all)
    }

    suspend fun updateProject(user: PanelUser, id: UUID, name: String, defaultLocale: String, locales: List<String>): Project {
        if (!user.canManage) throw ForbiddenOperationException("only owners and admins change projects")
        val (d, all) = WorkspaceRules.locales(defaultLocale, locales)
        val n = WorkspaceRules.name(name)
        val current = projects.find(user.organizationId, id) ?: throw NotFoundException("project $id")
        // Un proyecto que ya supera el límite se puede renombrar o reducir; solo se frena añadir idiomas.
        if (all.size > current.locales.size) limits.checkLocales(user.organizationId, all.size)
        return projects.update(user.organizationId, id, n, d, all) ?: throw NotFoundException("project $id")
    }

    /** Solo personas (JWT del panel) gestionan claves: una clave `cms_*`, aunque tenga `*`, no puede crear otras. */
    private fun requireKeyAdmin(ctx: ProjectContext) {
        if (!ctx.actor.startsWith("user:")) throw ForbiddenOperationException("api keys are managed from the panel")
        ctx.require(WorkspaceRules.API_KEYS_MANAGE)
    }

    suspend fun apiKeys(ctx: ProjectContext): List<ApiKeyView> {
        requireKeyAdmin(ctx)
        return keys.list(ctx.projectId)
    }

    /** El token (`cms_live_…`) se devuelve una sola vez; en la base solo queda su SHA-256. */
    suspend fun createApiKey(ctx: ProjectContext, name: String, environment: String, abilities: List<String>, expiresAt: Instant?): CreatedApiKey {
        requireKeyAdmin(ctx)
        val env = environment.trim().lowercase().takeIf { it == "live" || it == "test" } ?: throw InvalidInputException("invalid environment", mapOf("environment" to "live or test"))
        if (expiresAt != null && !expiresAt.isAfter(clock.instant())) throw InvalidInputException("expiresAt must be in the future", mapOf("expiresAt" to "future"))
        val keyName = WorkspaceRules.name(name)
        val granted = WorkspaceRules.abilities(abilities)
        limits.checkCanCreateApiKey(ctx.organizationId)
        val token = "cms_${env}_" + (1..40).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        check(ApiKeyHasher.looksValid(token))
        val view = keys.insert(ctx.projectId, keyName, env, token.take(16), ApiKeyHasher.hash(token), granted, expiresAt)
        return CreatedApiKey(view, token)
    }

    suspend fun revokeApiKey(ctx: ProjectContext, id: UUID) {
        requireKeyAdmin(ctx)
        if (!keys.revoke(ctx.projectId, id, clock.instant())) throw NotFoundException("api key $id")
    }
}
