package org.stuvvion.stuvgraph.content.application

import java.net.URI
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.access.application.PreviewGrant
import org.stuvvion.stuvgraph.access.application.PreviewTokens
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException

/** `url` es null si el proyecto aún no configuró la dirección de vista previa de su sitio. */
data class PreviewLink(val token: String, val url: String?, val expiresAt: Instant)

/** Dirección del sitio del cliente (ajuste `general.preview_url`), p. ej. `https://sitio.com/preview?token={token}&slug={slug}`. */
fun interface PreviewUrlTemplate {
    suspend fun of(projectId: UUID): String?
}

class PreviewService(
    private val content: ContentService,
    private val projects: ProjectRepository,
    private val tokens: PreviewTokens,
    private val template: PreviewUrlTemplate,
    private val ttl: Duration = Duration.ofHours(1),
) {
    suspend fun create(ctx: ProjectContext, type: String, idOrSlug: String, locale: String?): PreviewLink {
        ctx.require(Abilities.DRAFTS_READ)
        if (!tokens.enabled) throw UpstreamUnavailableException("previews are not configured")
        val project = projects.find(ctx.projectId) ?: throw NotFoundException("project")
        val lang = locale?.takeIf { it.isNotBlank() } ?: project.defaultLocale
        if (lang != project.defaultLocale && lang !in project.locales) throw InvalidInputException("locale $lang is not active in this project", mapOf("locale" to "not active"))
        val entry = content.getEntry(ctx, type, idOrSlug)
        val token = tokens.issue(PreviewGrant(ctx.projectId, entry.id), ttl)
        val values = mapOf("token" to token.token, "type" to type, "id" to entry.id.toString(), "slug" to entry.slug.orEmpty(), "locale" to lang)
        return PreviewLink(token.token, template.of(ctx.projectId)?.trim()?.takeIf { it.isNotEmpty() }?.let { url(it, values) }, token.expiresAt)
    }

    private fun url(template: String, values: Map<String, String>): String {
        val url = PLACEHOLDER.replace(template) { m -> values[m.groupValues[1]]?.let { URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20") } ?: m.value }
        val uri = runCatching { URI(url) }.getOrNull()
        val web = uri?.host != null && (uri.scheme == "https" || (uri.scheme == "http" && uri.host in LOCAL))
        if (!web || "{token}" !in template) throw InvalidInputException("invalid preview URL in project settings", mapOf("preview_url" to "must be an https address that includes {token}"))
        return url
    }

    private companion object {
        val PLACEHOLDER = Regex("\\{(token|type|id|slug|locale)}")
        val LOCAL = setOf("localhost", "127.0.0.1")
    }
}
