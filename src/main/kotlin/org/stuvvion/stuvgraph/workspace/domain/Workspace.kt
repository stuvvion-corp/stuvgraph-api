package org.stuvvion.stuvgraph.workspace.domain

import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

data class Project(val id: UUID, val organizationId: UUID, val name: String, val slug: String, val defaultLocale: String, val locales: List<String>, val createdAt: Instant)

/** Clave API sin el token (el token solo se muestra al crearla). */
data class ApiKeyView(
    val id: UUID, val name: String, val environment: String, val prefix: String, val abilities: List<String>,
    val expiresAt: Instant?, val lastUsedAt: Instant?, val revokedAt: Instant?, val createdAt: Instant,
)

object WorkspaceRules {
    private val LOCALE = Regex("^[a-z]{2}(-[A-Z]{2})?$")
    private val SLUG = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    private val ABILITY = Regex("^(\\*|[a-z-]+:(\\*|[a-z-]+))$")
    const val API_KEYS_MANAGE = "api-keys:manage"

    /** Habilidades que se pueden dar a una clave (las mismas que comprueba la API). */
    val GRANTABLE = setOf(
        "*", "entries:read", "entries:create", "entries:update", "entries:delete", "entries:publish", "entries:*",
        "content-types:read", "content-types:create", "drafts:read", "media:read", "media:upload", "media:update", "media:delete", "media:*",
        "ai:use", "webhooks:manage",
    )

    fun locales(defaultLocale: String, locales: List<String>): Pair<String, List<String>> {
        val d = defaultLocale.trim()
        val all = (listOf(d) + locales.map { it.trim() }).filter { it.isNotEmpty() }.distinct()
        val bad = all.filterNot { LOCALE.matches(it) }
        if (bad.isNotEmpty()) throw InvalidInputException("invalid locales", mapOf("locales" to "use codes like es or es-MX: ${bad.joinToString()}"))
        if (all.size > 20) throw InvalidInputException("too many locales", mapOf("locales" to "max 20"))
        return d to all
    }

    fun name(raw: String): String = raw.trim().takeIf { it.length in 1..120 } ?: throw InvalidInputException("invalid name", mapOf("name" to "1-120 characters"))

    fun slug(raw: String?, name: String): String {
        val s = (raw?.takeIf { it.isNotBlank() } ?: name).lowercase().let { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFD) }
            .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60).trim('-')
        if (!SLUG.matches(s)) throw InvalidInputException("invalid slug", mapOf("slug" to "lowercase words separated by -"))
        return s
    }

    fun abilities(raw: List<String>): List<String> {
        val a = raw.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (a.isEmpty()) throw InvalidInputException("abilities required", mapOf("abilities" to "required"))
        val bad = a.filterNot { ABILITY.matches(it) && it in GRANTABLE }
        if (bad.isNotEmpty()) throw InvalidInputException("unknown abilities", mapOf("abilities" to bad.joinToString()))
        return a
    }
}
