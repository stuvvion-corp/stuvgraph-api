package org.stuvvion.stuvgraph.studio.domain

import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

/**
 * Ajustes del proyecto por sección (los mismos grupos que tenía el panel del CMS). Las claves que parecen secretos se
 * separan para guardarlas cifradas: nunca se devuelven, solo se indica `<clave>_configured: true`.
 */
object SettingsPolicy {
    val SECTIONS = setOf("general", "localization", "seo", "email", "storage", "advanced", "integrations", "security", "backups", "plugins", "api")
    private val SECRET = Regex("(?i)(password|secret|token|api_?key|private_?key|access_?key|credentials)")
    private const val MAX_BYTES = 64_000

    fun section(name: String): String {
        val s = name.lowercase()
        if (s !in SECTIONS) throw InvalidInputException("unknown settings section $name", mapOf("section" to "unknown"))
        return s
    }

    fun isSecret(key: String) = SECRET.containsMatchIn(key) && !key.endsWith("_configured") && !key.endsWith("_enabled")

    /** Separa valores públicos y secretos. Un secreto vacío o nulo conserva el actual (los formularios no lo reenvían). */
    fun split(data: Map<String, Any?>): Pair<Map<String, Any?>, Map<String, String>> {
        if (size(data) > MAX_BYTES) throw InvalidInputException("settings too large", mapOf("data" to "max 64 KB"))
        val public = linkedMapOf<String, Any?>()
        val secrets = linkedMapOf<String, String>()
        data.forEach { (k, v) ->
            if (!Regex("^[A-Za-z0-9_.-]{1,64}$").matches(k)) throw InvalidInputException("invalid key", mapOf(k to "invalid key"))
            if (isSecret(k)) {
                val text = when (v) { null -> ""; is String -> v; else -> v.toString() }
                if (text.isNotEmpty()) secrets[k] = text
            } else public[k] = v
        }
        return public to secrets
    }

    /** Vista pública: valores normales + marca de qué secretos existen. */
    fun view(public: Map<String, Any?>, secretKeys: Set<String>): Map<String, Any?> =
        public + secretKeys.associate { "${it}_configured" to true } + secretKeys.associateWith { "" }

    private fun size(v: Any?): Int = when (v) {
        null -> 4
        is String -> v.length + 2
        is Map<*, *> -> v.entries.sumOf { (k, x) -> k.toString().length + 3 + size(x) } + 2
        is Collection<*> -> v.sumOf { size(it) + 1 } + 2
        else -> v.toString().length
    }
}
