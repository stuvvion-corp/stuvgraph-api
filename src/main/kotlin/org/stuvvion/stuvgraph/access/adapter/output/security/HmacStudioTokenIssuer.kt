package org.stuvvion.stuvgraph.access.adapter.output.security

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.Date
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.stuvvion.stuvgraph.access.application.IssuedToken
import org.stuvvion.stuvgraph.access.application.SsoIdentity
import org.stuvvion.stuvgraph.access.application.StudioTokenIssuer

/**
 * Sesión de Studio: JWT HS256 con los mismos claims que el de cliente de Management (`sub`, `org_id`, `role`) y
 * issuer propio. La clave se deriva de STUVGRAPH_ENCRYPTION_KEY (HMAC con etiqueta fija), así no hay un secreto nuevo.
 */
class HmacStudioTokenIssuer(private val key: SecretKey?, private val ttl: Duration, private val clock: Clock) : StudioTokenIssuer {
    override val enabled: Boolean get() = key != null

    override fun issue(identity: SsoIdentity): IssuedToken {
        val k = key ?: error("studio sessions disabled")
        val now = clock.instant()
        val claims = JWTClaimsSet.Builder()
            .issuer(ISSUER).subject(identity.userId.toString()).audience(AUDIENCE).jwtID(UUID.randomUUID().toString())
            .issueTime(Date.from(now)).notBeforeTime(Date.from(now)).expirationTime(Date.from(now.plus(ttl)))
            .claim("org_id", identity.organizationId.toString())
            .claim("org_slug", identity.organizationSlug)
            .claim("role", identity.role)
            .claim("email", identity.email)
            .claim("name", identity.displayName)
            .claim("actor_type", "TENANT_USER")
            .build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(), claims).apply { sign(MACSigner(k)) }
        return IssuedToken(jwt.serialize(), ttl.seconds)
    }

    companion object {
        const val ISSUER = "stuvgraph-studio"
        const val AUDIENCE = "stuvgraph-api"
        private const val SESSION_LABEL = "stuvgraph-studio-session-v1"
        const val PREVIEW_LABEL = "stuvgraph-preview-v1"

        /** Clave HS256 derivada de la clave de cifrado (Base64, 32 bytes). Vacía = SSO de Studio desactivado. */
        fun deriveKey(encryptionKey: String, label: String = SESSION_LABEL): SecretKey? {
            if (encryptionKey.isBlank()) return null
            val master = Base64.getDecoder().decode(encryptionKey.trim())
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(master, "HmacSHA256")) }
            return SecretKeySpec(mac.doFinal(label.toByteArray()), "HmacSHA256")
        }
    }
}
