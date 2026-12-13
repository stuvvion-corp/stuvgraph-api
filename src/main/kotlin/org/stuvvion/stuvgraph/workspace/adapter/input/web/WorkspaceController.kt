package org.stuvvion.stuvgraph.workspace.adapter.input.web

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.ProjectAuthentication
import org.stuvvion.stuvgraph.access.adapter.input.web.panelUser
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.access.application.ProfileDirectory
import org.stuvvion.stuvgraph.content.adapter.input.web.Document
import org.stuvvion.stuvgraph.content.adapter.input.web.Resource
import org.stuvvion.stuvgraph.workspace.application.WorkspaceService
import org.stuvvion.stuvgraph.workspace.domain.ApiKeyView
import org.stuvvion.stuvgraph.workspace.domain.Project
import org.stuvvion.stuvgraph.workspace.domain.WorkspaceRules

data class ProjectAttributes(val name: String, val slug: String, val defaultLocale: String, val locales: List<String>, val createdAt: Instant)

data class CreateProjectRequest(
    @field:NotBlank @field:Size(max = 120) val name: String,
    @field:Size(max = 60) val slug: String? = null,
    @field:NotBlank val defaultLocale: String = "es",
    @field:Size(max = 20) val locales: List<String> = emptyList(),
)

data class UpdateProjectRequest(
    @field:NotBlank @field:Size(max = 120) val name: String,
    @field:NotBlank val defaultLocale: String,
    @field:Size(max = 20) val locales: List<String> = emptyList(),
)

data class ApiKeyAttributes(
    val name: String, val environment: String, val prefix: String, val abilities: List<String>, val expiresAt: Instant?,
    val lastUsedAt: Instant?, val revokedAt: Instant?, val createdAt: Instant, val token: String? = null,
)

data class CreateApiKeyRequest(
    @field:NotBlank @field:Size(max = 120) val name: String,
    val environment: String = "live",
    @field:Size(min = 1, max = 20) val abilities: List<String> = emptyList(),
    val expiresAt: Instant? = null,
)

data class SessionAttributes(
    val subject: String, val organizationId: UUID, val role: String, val canManage: Boolean, val projectId: UUID?, val abilities: Set<String>,
    val name: String? = null, val email: String? = null,
)

/**
 * Lo que el panel necesita fuera del contenido: sesión, proyectos de la organización y claves API.
 * `/session` y `/projects` funcionan aunque la organización aún no tenga proyectos.
 */
@RestController
class WorkspaceController(private val service: WorkspaceService, private val profiles: ProfileDirectory) {

    private fun res(p: Project) = Resource("project", p.id.toString(), ProjectAttributes(p.name, p.slug, p.defaultLocale, p.locales, p.createdAt))
    private fun res(k: ApiKeyView, token: String? = null) =
        Resource("api-key", k.id.toString(), ApiKeyAttributes(k.name, k.environment, k.prefix, k.abilities, k.expiresAt, k.lastUsedAt, k.revokedAt, k.createdAt, token))

    @GetMapping("/api/v1/session", produces = ["application/json", "application/vnd.api+json"])
    suspend fun session(auth: Authentication, @RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?): Document<Resource<SessionAttributes>> {
        val user = auth.panelUser()
        val ctx = (auth as? ProjectAuthentication)?.context
        // El token de Studio ya trae nombre y correo; el de Management no: se consulta el perfil.
        val profile = if (user.name.isNullOrBlank() || user.email.isNullOrBlank()) {
            authorization?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.let { profiles.forBearer(user.subject, it.substring(7).trim()) }
        } else null
        val name = user.name?.takeIf { it.isNotBlank() } ?: profile?.name?.takeIf { it.isNotBlank() }
        val email = user.email?.takeIf { it.isNotBlank() } ?: profile?.email?.takeIf { it.isNotBlank() }
        return Document(Resource("session", user.subject, SessionAttributes(user.subject, user.organizationId, user.role, user.canManage, ctx?.projectId, ctx?.abilities ?: emptySet(), name, email)))
    }

    @GetMapping("/api/v1/projects", produces = ["application/json", "application/vnd.api+json"])
    suspend fun projects(auth: Authentication) = Document(service.projects(auth.panelUser()).map { res(it) })

    @PostMapping("/api/v1/projects", produces = ["application/json", "application/vnd.api+json"]) @ResponseStatus(HttpStatus.CREATED)
    suspend fun createProject(auth: Authentication, @Valid @RequestBody body: CreateProjectRequest) =
        Document(res(service.createProject(auth.panelUser(), body.name, body.slug, body.defaultLocale, body.locales)))

    @PatchMapping("/api/v1/projects/{id}", produces = ["application/json", "application/vnd.api+json"])
    suspend fun updateProject(auth: Authentication, @PathVariable id: UUID, @Valid @RequestBody body: UpdateProjectRequest) =
        Document(res(service.updateProject(auth.panelUser(), id, body.name, body.defaultLocale, body.locales)))

    @GetMapping("/api/v1/api-keys", produces = ["application/json", "application/vnd.api+json"])
    suspend fun apiKeys(auth: Authentication) = Document(service.apiKeys(auth.projectContext()).map { res(it) }, mapOf("abilities" to WorkspaceRules.GRANTABLE.sorted()))

    @PostMapping("/api/v1/api-keys", produces = ["application/json", "application/vnd.api+json"]) @ResponseStatus(HttpStatus.CREATED)
    suspend fun createApiKey(auth: Authentication, @Valid @RequestBody body: CreateApiKeyRequest) =
        service.createApiKey(auth.projectContext(), body.name, body.environment, body.abilities, body.expiresAt).let { Document(res(it.key, it.token)) }

    @DeleteMapping("/api/v1/api-keys/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun revokeApiKey(auth: Authentication, @PathVariable id: UUID) = service.revokeApiKey(auth.projectContext(), id)
}
