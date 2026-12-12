package org.stuvvion.stuvgraph.access.application

import java.util.UUID
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException

/** Persona que Management confirma al canjear un código de acceso de un solo uso (Manager → "Abrir" StuvGraph). */
data class SsoIdentity(
    val userId: UUID,
    val email: String,
    val displayName: String,
    val role: String,
    val organizationId: UUID,
    val organizationSlug: String,
    val organizationName: String,
)

/** Canjea en Management el código de acceso emitido para esta app. `null` = código inválido, usado o caducado. */
fun interface LaunchCodeValidator {
    suspend fun validate(code: String): SsoIdentity?
}

data class IssuedToken(val token: String, val expiresInSeconds: Long)

/** Firma la sesión del panel (Studio) para una identidad validada por Management. */
interface StudioTokenIssuer {
    val enabled: Boolean
    fun issue(identity: SsoIdentity): IssuedToken
}

data class StudioSession(val token: IssuedToken, val identity: SsoIdentity)

class StudioSessionService(private val validator: LaunchCodeValidator, private val issuer: StudioTokenIssuer) {

    suspend fun exchange(code: String): StudioSession? {
        if (!issuer.enabled) throw UpstreamUnavailableException("sso is not configured")
        if (!CODE.matches(code)) return null
        val identity = validator.validate(code) ?: return null
        return StudioSession(issuer.issue(identity), identity)
    }

    private companion object {
        val CODE = Regex("^[A-Za-z0-9_-]{16,200}$")
    }
}
