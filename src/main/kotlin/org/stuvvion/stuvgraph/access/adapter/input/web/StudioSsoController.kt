package org.stuvvion.stuvgraph.access.adapter.input.web

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.application.StudioSessionService

/**
 * Entrada de Studio desde Manager: canjea el código de acceso (`?code=` en studio.<dominio>/sso) por una sesión del panel.
 * Público (sin Authorization). Nginx limita la frecuencia; el código es de un solo uso y caduca en 60 s.
 */
@RestController
@RequestMapping("/api/v1/sso")
class StudioSsoController(private val sessions: StudioSessionService) {

    data class ExchangeRequest(val code: String? = null)

    @PostMapping("/exchange")
    suspend fun exchange(@RequestBody body: ExchangeRequest): ResponseEntity<Any> {
        val s = sessions.exchange(body.code.orEmpty())
            ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(mapOf("code" to "invalid_code", "message" to "El enlace de acceso no es válido o caducó. Vuelve a abrir StuvGraph desde Manager."))
        return ResponseEntity.ok(
            mapOf(
                "accessToken" to s.token.token, "tokenType" to "Bearer", "expiresIn" to s.token.expiresInSeconds,
                "user" to mapOf(
                    "id" to s.identity.userId, "email" to s.identity.email, "displayName" to s.identity.displayName, "role" to s.identity.role,
                    "organizationId" to s.identity.organizationId, "organizationSlug" to s.identity.organizationSlug, "organizationName" to s.identity.organizationName,
                ),
            ),
        )
    }
}
