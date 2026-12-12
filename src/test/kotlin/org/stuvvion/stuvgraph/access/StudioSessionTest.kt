package org.stuvvion.stuvgraph.access

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.stuvvion.stuvgraph.access.adapter.output.management.ManagementLaunchCodeValidator
import org.stuvvion.stuvgraph.access.adapter.output.security.HmacStudioTokenIssuer
import org.stuvvion.stuvgraph.access.application.SsoIdentity
import org.stuvvion.stuvgraph.access.application.StudioSessionService
import org.stuvvion.stuvgraph.config.SecurityConfig
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException

class StudioSessionTest {
    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val identity = SsoIdentity(UUID.randomUUID(), "ana@acme.test", "Ana", "OWNER", UUID.randomUUID(), "acme", "Acme")
    private val issuer = HmacStudioTokenIssuer(HmacStudioTokenIssuer.deriveKey(key), Duration.ofHours(8), Clock.systemUTC())
    private val decoder = SecurityConfig().tenantJwtDecoder("http://127.0.0.1:9/jwks", "stuvvion-management-tenant", key)

    @Test
    fun `la sesion de Studio se valida con los mismos claims que el JWT de Management`() = runBlocking<Unit> {
        val token = issuer.issue(identity)
        assertEquals(8 * 3600L, token.expiresInSeconds)
        val jwt = decoder.decode(token.token).awaitSingle()
        assertEquals(identity.userId.toString(), jwt.subject)
        assertEquals(identity.organizationId.toString(), jwt.getClaimAsString("org_id"))
        assertEquals("OWNER", jwt.getClaimAsString("role"))
    }

    @Test
    fun `una firma con otra clave o un token caducado se rechazan`() = runBlocking<Unit> {
        val other = HmacStudioTokenIssuer(HmacStudioTokenIssuer.deriveKey(Base64.getEncoder().encodeToString(ByteArray(32) { 7 })), Duration.ofHours(8), Clock.systemUTC())
        assertThrows<Exception> { decoder.decode(other.issue(identity).token).awaitSingle() }
        val old = HmacStudioTokenIssuer(HmacStudioTokenIssuer.deriveKey(key), Duration.ofMinutes(1), Clock.fixed(Instant.parse("2020-01-01T00:00:00Z"), ZoneOffset.UTC))
        assertThrows<Exception> { decoder.decode(old.issue(identity).token).awaitSingle() }
    }

    @Test
    fun `canje de codigo`() = runBlocking<Unit> {
        val good = "a".repeat(43)
        val service = StudioSessionService({ code -> if (code == good) identity else null }, issuer)
        assertNull(service.exchange("corto"))
        assertNull(service.exchange("b".repeat(43)))
        assertTrue(service.exchange(good)!!.token.token.count { it == '.' } == 2)
        val disabled = StudioSessionService({ identity }, HmacStudioTokenIssuer(null, Duration.ofHours(1), Clock.systemUTC()))
        assertThrows<UpstreamUnavailableException> { disabled.exchange(good) }
    }

    @Test
    fun `respuesta de Management`() {
        val body = mapOf(
            "userId" to identity.userId.toString(), "email" to "ana@acme.test", "displayName" to "Ana", "role" to "EDITOR", "emailVerified" to true,
            "organizationId" to identity.organizationId.toString(), "organizationSlug" to "acme", "organizationName" to "Acme",
        )
        assertEquals("EDITOR", ManagementLaunchCodeValidator.map(body)!!.role)
        assertNull(ManagementLaunchCodeValidator.map(body + ("emailVerified" to false)))
        assertNull(ManagementLaunchCodeValidator.map(body - "organizationId"))
    }
}
