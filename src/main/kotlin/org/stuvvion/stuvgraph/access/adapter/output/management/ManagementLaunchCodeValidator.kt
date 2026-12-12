package org.stuvvion.stuvgraph.access.adapter.output.management

import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.client.awaitBody
import org.stuvvion.stuvgraph.access.application.LaunchCodeValidator
import org.stuvvion.stuvgraph.access.application.SsoIdentity

/**
 * POST /api/v1/tenant/sso/validate con la cuenta de servicio de StuvGraph (scope `tenant:sso:validate`, app_key stuvgraph).
 * El token de servicio llega como función para no acoplar este módulo al de entitlements. El código nunca se registra.
 */
class ManagementLaunchCodeValidator(
    private val web: WebClient,
    private val serviceToken: suspend (forceRefresh: Boolean) -> String,
) : LaunchCodeValidator {
    private val log = LoggerFactory.getLogger(javaClass)

    override suspend fun validate(code: String): SsoIdentity? {
        val body = try {
            call(code, serviceToken(false))
        } catch (e: WebClientResponseException) {
            when (e.statusCode) {
                HttpStatus.UNAUTHORIZED, HttpStatus.BAD_REQUEST -> return null
                HttpStatus.FORBIDDEN -> {
                    log.error("Management rechazó la cuenta de servicio al validar SSO (falta scope tenant:sso:validate o app_key)")
                    throw e
                }
                else -> throw e
            }
        }
        return map(body)
    }

    private suspend fun call(code: String, token: String): Map<String, Any?> =
        web.post().uri("/api/v1/tenant/sso/validate").headers { it.setBearerAuth(token) }
            .bodyValue(mapOf("code" to code)).retrieve().awaitBody()

    internal companion object {
        fun map(b: Map<String, Any?>): SsoIdentity? {
            fun s(k: String) = b[k] as? String
            val user = s("userId")?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
            val org = s("organizationId")?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
            if (b["emailVerified"] == false) return null
            return SsoIdentity(
                userId = user, email = s("email").orEmpty(), displayName = s("displayName").orEmpty(), role = s("role") ?: return null,
                organizationId = org, organizationSlug = s("organizationSlug").orEmpty(), organizationName = s("organizationName").orEmpty(),
            )
        }
    }
}
