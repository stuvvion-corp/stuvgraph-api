package org.stuvvion.stuvgraph.access.application

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Permiso temporal para ver UNA entrada sin publicar. No autentica: solo amplía lo que ve una clave del mismo proyecto. */
data class PreviewGrant(val projectId: UUID, val entryId: UUID)
data class PreviewToken(val token: String, val expiresAt: Instant)

interface PreviewTokens {
    val enabled: Boolean
    fun issue(grant: PreviewGrant, ttl: Duration): PreviewToken
    /** `null` si la firma no es válida o caducó. */
    fun verify(token: String): PreviewGrant?
}
