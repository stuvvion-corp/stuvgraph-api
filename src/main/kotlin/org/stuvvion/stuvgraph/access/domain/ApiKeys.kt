package org.stuvvion.stuvgraph.access.domain

import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

data class ApiKey(
    val id: UUID,
    val projectId: UUID,
    val organizationId: UUID,
    val environment: String,
    val abilities: Set<String>,
    val expiresAt: Instant?,
    val revokedAt: Instant?,
) {
    fun usableAt(now: Instant): Boolean = revokedAt == null && (expiresAt == null || expiresAt.isAfter(now))

    fun toContext() = ProjectContext(projectId, organizationId, "api-key:$id", abilities, readOnly = environment == "test")
}

object ApiKeyHasher {
    private val FORMAT = Regex("^cms_(live|test)_[A-Za-z0-9]{40}$")

    fun looksValid(plain: String): Boolean = FORMAT.matches(plain)

    /** SHA-256 hex del texto completo: mismo algoritmo que el CMS Laravel, por eso las claves existentes se importan sin rotarlas. */
    fun hash(plain: String): String =
        MessageDigest.getInstance("SHA-256").digest(plain.toByteArray()).joinToString("") { "%02x".format(it) }
}
