package org.stuvvion.stuvgraph.studio.adapter.input.graphql

import jakarta.validation.Valid
import java.util.UUID
import org.springframework.beans.factory.annotation.Value
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.stuvvion.stuvgraph.access.adapter.input.web.ProjectAuthentication
import org.stuvvion.stuvgraph.access.adapter.input.web.panelUser
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.ai.application.AiService
import org.stuvvion.stuvgraph.media.adapter.input.web.StartUploadRequest
import org.stuvvion.stuvgraph.media.adapter.input.web.publicUrl
import org.stuvvion.stuvgraph.media.application.MediaService
import org.stuvvion.stuvgraph.media.domain.Asset
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.studio.application.BackupService
import org.stuvvion.stuvgraph.studio.application.InsightService
import org.stuvvion.stuvgraph.studio.application.SeoService
import org.stuvvion.stuvgraph.studio.application.SettingsService
import org.stuvvion.stuvgraph.webhooks.adapter.input.web.CreateWebhookRequest
import org.stuvvion.stuvgraph.webhooks.adapter.input.web.UpdateWebhookRequest
import org.stuvvion.stuvgraph.webhooks.application.WebhookService
import org.stuvvion.stuvgraph.webhooks.domain.WebhookEvents
import org.stuvvion.stuvgraph.workspace.adapter.input.web.CreateProjectRequest
import org.stuvvion.stuvgraph.workspace.adapter.input.web.UpdateProjectRequest
import org.stuvvion.stuvgraph.workspace.application.WorkspaceService

data class MediaView(private val a: Asset, private val publicBase: String) {
    val id get() = a.id.toString()
    val fileName get() = a.fileName
    val mimeType get() = a.mimeType
    val size get() = a.size
    val folder get() = a.folder
    val title get() = a.title
    val alt get() = a.alt
    val url get() = publicUrl(publicBase, a)
    val status get() = a.status
    val createdAt get() = a.createdAt
    val updatedAt get() = a.updatedAt
}
data class MediaPageView(val items: List<MediaView>, val total: Long, val page: Int, val size: Int)
data class MediaUploadView(val media: MediaView, val method: String, val url: String, val headers: Map<String, String>, val expiresAt: Any)
data class WebhookSecretView(val webhook: Any, val secret: String)
data class SessionView(val subject: String, val name: String?, val email: String?, val organizationId: String, val role: String, val canManage: Boolean, val projectId: String?, val abilities: List<String>)

/**
 * Medios, ajustes, webhooks, proyectos y herramientas del panel por GraphQL. Cada operación llama al mismo caso de uso que
 * su ruta REST. Crear claves API y descargar copias de seguridad sigue siendo solo REST.
 */
@Controller
class StudioGraphqlController(
    private val media: MediaService,
    private val settings: SettingsService,
    private val webhooks: WebhookService,
    private val workspace: WorkspaceService,
    private val backups: BackupService,
    private val insights: InsightService,
    private val seo: SeoService,
    private val ai: AiService,
    @Value("\${stuvgraph.media.public-base-url:}") private val publicBase: String,
) {
    private fun uuid(s: String) = runCatching { UUID.fromString(s) }.getOrElse { throw NotFoundException(s) }
    private fun view(a: Asset) = MediaView(a, publicBase)
    private suspend fun <T> orNull(block: suspend () -> T): T? = try { block() } catch (_: NotFoundException) { null }

    // ------------------------------------------------------------------ Medios
    @QueryMapping
    suspend fun media(auth: Authentication, @Argument folder: String?, @Argument search: String?, @Argument page: Int?, @Argument size: Int?): MediaPageView =
        media.list(auth.projectContext(), folder, search, page ?: 1, size ?: 25).let { MediaPageView(it.items.map(::view), it.total, it.page, it.size) }

    @QueryMapping
    suspend fun mediaItem(auth: Authentication, @Argument id: String): MediaView? = orNull { view(media.get(auth.projectContext(), uuid(id))) }

    @QueryMapping
    suspend fun mediaFolders(auth: Authentication) = media.folders(auth.projectContext())

    @MutationMapping
    suspend fun startMediaUpload(auth: Authentication, @Valid @Argument input: StartUploadRequest): MediaUploadView =
        media.startUpload(auth.projectContext(), input.fileName, input.mimeType, input.size, input.folder, input.title)
            .let { MediaUploadView(view(it.asset), "PUT", it.uploadUrl.toString(), it.headers, it.expiresAt) }

    @MutationMapping
    suspend fun completeMediaUpload(auth: Authentication, @Argument id: String) = view(media.completeUpload(auth.projectContext(), uuid(id)))

    @MutationMapping
    suspend fun updateMedia(auth: Authentication, @Argument id: String, @Argument folder: String?, @Argument title: String?, @Argument alt: Any?): MediaView {
        val texts = alt?.let { raw -> (raw as? Map<*, *> ?: throw InvalidInputException("alt must be an object")).entries.associate { it.key.toString() to it.value?.toString().orEmpty() } }
        return view(media.update(auth.projectContext(), uuid(id), folder, title, texts))
    }

    @MutationMapping
    suspend fun deleteMedia(auth: Authentication, @Argument id: String): Boolean { media.delete(auth.projectContext(), uuid(id)); return true }

    // ------------------------------------------------------------------ Ajustes
    @QueryMapping
    suspend fun settings(auth: Authentication, @Argument section: String?): Any {
        val all = settings.all(auth.projectContext().also { it.require(Abilities.TYPES_READ) })
        return if (section == null) all else all[section.lowercase()].orEmpty()
    }

    @MutationMapping
    suspend fun updateSettings(auth: Authentication, @Argument section: String, @Argument values: Any?): Any {
        @Suppress("UNCHECKED_CAST")
        val data = values as? Map<String, Any?> ?: throw InvalidInputException("values must be an object")
        return settings.update(auth.projectContext(), section, data)
    }

    // ------------------------------------------------------------------ Sesión y proyectos
    @QueryMapping
    suspend fun session(auth: Authentication): SessionView {
        val u = auth.panelUser(); val ctx = (auth as? ProjectAuthentication)?.context
        return SessionView(u.subject, u.name, u.email, u.organizationId.toString(), u.role, u.canManage, ctx?.projectId?.toString(), ctx?.abilities.orEmpty().sorted())
    }

    @QueryMapping
    suspend fun projects(auth: Authentication) = workspace.projects(auth.panelUser())

    @MutationMapping
    suspend fun createProject(auth: Authentication, @Valid @Argument input: CreateProjectRequest) =
        workspace.createProject(auth.panelUser(), input.name, input.slug, input.defaultLocale, input.locales)

    @MutationMapping
    suspend fun updateProject(auth: Authentication, @Argument id: String, @Valid @Argument input: UpdateProjectRequest) =
        workspace.updateProject(auth.panelUser(), uuid(id), input.name, input.defaultLocale, input.locales)

    @QueryMapping
    suspend fun apiKeys(auth: Authentication) = workspace.apiKeys(auth.projectContext())

    @MutationMapping
    suspend fun revokeApiKey(auth: Authentication, @Argument id: String): Boolean { workspace.revokeApiKey(auth.projectContext(), uuid(id)); return true }

    // ------------------------------------------------------------------ Webhooks
    @QueryMapping
    suspend fun webhooks(auth: Authentication) = webhooks.list(auth.projectContext())

    @QueryMapping
    suspend fun webhook(auth: Authentication, @Argument id: String) = orNull { webhooks.get(auth.projectContext(), uuid(id)) }

    @QueryMapping
    fun webhookEvents(): List<String> = WebhookEvents.CATALOG.toList()

    @QueryMapping
    suspend fun webhookDeliveries(auth: Authentication, @Argument id: String, @Argument limit: Int?) = webhooks.deliveries(auth.projectContext(), uuid(id), limit ?: 50)

    @MutationMapping
    suspend fun createWebhook(auth: Authentication, @Valid @Argument input: CreateWebhookRequest) =
        webhooks.create(auth.projectContext(), input.name, input.url, input.events, input.environment, input.kind).let { WebhookSecretView(it.webhook, it.secret) }

    @MutationMapping
    suspend fun updateWebhook(auth: Authentication, @Argument id: String, @Valid @Argument input: UpdateWebhookRequest) =
        webhooks.update(auth.projectContext(), uuid(id), input.name, input.url, input.events, input.active)

    @MutationMapping
    suspend fun rotateWebhookSecret(auth: Authentication, @Argument id: String) =
        webhooks.rotateSecret(auth.projectContext(), uuid(id)).let { WebhookSecretView(it.webhook, it.secret) }

    @MutationMapping
    suspend fun testWebhook(auth: Authentication, @Argument id: String) = webhooks.test(auth.projectContext(), uuid(id))

    @MutationMapping
    suspend fun deleteWebhook(auth: Authentication, @Argument id: String): Boolean { webhooks.delete(auth.projectContext(), uuid(id)); return true }

    // ------------------------------------------------------------------ Copias, recomendaciones, SEO y consumo de IA
    @QueryMapping
    suspend fun backups(auth: Authentication) = backups.list(auth.projectContext())

    @MutationMapping
    suspend fun runBackup(auth: Authentication) = backups.run(auth.projectContext())

    @MutationMapping
    suspend fun deleteBackup(auth: Authentication, @Argument id: String): Boolean { backups.delete(auth.projectContext(), uuid(id)); return true }

    @QueryMapping
    suspend fun insights(auth: Authentication) = insights.list(auth.projectContext().also { it.require(Abilities.ENTRIES_READ) })

    @MutationMapping
    suspend fun detectInsights(auth: Authentication) = insights.detect(auth.projectContext().also { it.require(Abilities.ENTRIES_READ) })

    @QueryMapping
    suspend fun seoChecks(auth: Authentication) = seo.list(auth.projectContext().also { it.require(Abilities.ENTRIES_READ) })

    @QueryMapping
    suspend fun seoCheck(auth: Authentication, @Argument id: String) = orNull { seo.get(auth.projectContext().also { it.require(Abilities.ENTRIES_READ) }, uuid(id)) }

    @QueryMapping
    suspend fun aiCredits(auth: Authentication) = ai.credits(auth.projectContext())
}
