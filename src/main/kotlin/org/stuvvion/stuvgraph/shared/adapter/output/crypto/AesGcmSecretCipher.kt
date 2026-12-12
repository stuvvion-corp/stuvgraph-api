package org.stuvvion.stuvgraph.shared.adapter.output.crypto

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.stuvvion.stuvgraph.shared.domain.SecretCipher
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException

/**
 * AES-256-GCM. Formato guardado: `v1:<base64url(iv 12 bytes || ciphertext+tag)>`. La clave (32 bytes en base64) llega por
 * entorno (`STUVGRAPH_ENCRYPTION_KEY`) y nunca se guarda en la BD; sin clave, las operaciones que la necesitan responden 503.
 */
class AesGcmSecretCipher(base64Key: String?, private val random: SecureRandom = SecureRandom()) : SecretCipher {
    private val key: SecretKeySpec? = base64Key?.trim()?.takeIf { it.isNotEmpty() }?.let {
        val bytes = Base64.getDecoder().decode(it)
        require(bytes.size == 32) { "STUVGRAPH_ENCRYPTION_KEY must be 32 bytes (base64)" }
        SecretKeySpec(bytes, "AES")
    }

    val configured: Boolean get() = key != null

    override fun encrypt(plain: String): String {
        val k = key ?: throw UpstreamUnavailableException("encryption key not configured")
        val iv = ByteArray(12).also(random::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, iv)) }
        return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(iv + c.doFinal(plain.toByteArray()))
    }

    override fun decrypt(encrypted: String): String {
        val k = key ?: throw UpstreamUnavailableException("encryption key not configured")
        require(encrypted.startsWith("v1:")) { "unknown secret format" }
        val raw = Base64.getUrlDecoder().decode(encrypted.removePrefix("v1:"))
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, raw, 0, 12)) }
        return String(c.doFinal(raw, 12, raw.size - 12))
    }
}
