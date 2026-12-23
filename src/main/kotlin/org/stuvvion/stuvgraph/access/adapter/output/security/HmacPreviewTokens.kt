package org.stuvvion.stuvgraph.access.adapter.output.security

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.UUID
import javax.crypto.SecretKey
import org.stuvvion.stuvgraph.access.application.PreviewGrant
import org.stuvvion.stuvgraph.access.application.PreviewToken
import org.stuvvion.stuvgraph.access.application.PreviewTokens

/** Clave propia ([HmacStudioTokenIssuer.PREVIEW_LABEL]): un enlace de vista previa nunca vale como sesión de Studio, ni al revés. */
class HmacPreviewTokens(private val key: SecretKey?, private val clock: Clock) : PreviewTokens {
    override val enabled: Boolean get() = key != null

    override fun issue(grant: PreviewGrant, ttl: Duration): PreviewToken {
        val expires = clock.instant().plus(ttl).truncatedTo(ChronoUnit.SECONDS)
        val claims = JWTClaimsSet.Builder().issuer(ISSUER).subject(grant.entryId.toString()).claim("project_id", grant.projectId.toString()).expirationTime(Date.from(expires)).build()
        val jwt = SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(MACSigner(key ?: error("previews disabled"))) }
        return PreviewToken(jwt.serialize(), expires)
    }

    override fun verify(token: String): PreviewGrant? {
        val k = key ?: return null
        return runCatching {
            val jwt = SignedJWT.parse(token)
            val c = jwt.jwtClaimsSet
            if (jwt.header.algorithm != JWSAlgorithm.HS256 || !jwt.verify(MACVerifier(k)) || c.issuer != ISSUER || !c.expirationTime.toInstant().isAfter(clock.instant())) null
            else PreviewGrant(UUID.fromString(c.getStringClaim("project_id")), UUID.fromString(c.subject))
        }.getOrNull()
    }

    private companion object { const val ISSUER = "stuvgraph-preview" }
}
