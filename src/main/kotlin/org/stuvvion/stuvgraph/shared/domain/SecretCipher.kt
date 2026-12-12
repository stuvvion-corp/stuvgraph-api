package org.stuvvion.stuvgraph.shared.domain

/** Cifrado simétrico para secretos que deben guardarse en la BD (p. ej. secretos de webhooks). */
interface SecretCipher {
    fun encrypt(plain: String): String
    fun decrypt(encrypted: String): String
}
