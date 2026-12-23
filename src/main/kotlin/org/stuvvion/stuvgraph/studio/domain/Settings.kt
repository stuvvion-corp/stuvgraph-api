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

/**
 * Plugins del editor: páginas de terceros que Studio muestra en un marco aislado (sin acceso a la sesión ni al panel).
 * Los que no tienen `url` vienen del CMS anterior y solo se listan.
 */
object PluginRules {
    private const val MAX = 20
    private val SLUG = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    private val LOCAL = Regex("^http://localhost(:\\d+)?(/.*)?$")

    fun check(items: Any?) {
        val list = items as? List<*> ?: throw InvalidInputException("invalid plugins", mapOf("items" to "must be a list"))
        if (list.size > MAX) throw InvalidInputException("too many plugins", mapOf("items" to "max $MAX"))
        val errors = linkedMapOf<String, String>()
        val seen = mutableSetOf<String>()
        list.forEachIndexed { i, raw ->
            val p = raw as? Map<*, *> ?: return@forEachIndexed run { errors["items.$i"] = "must be an object" }
            val slug = p["slug"] as? String
            if (slug == null || slug.length > 60 || !SLUG.matches(slug)) errors["items.$i.slug"] = "lowercase words separated by -"
            else if (!seen.add(slug)) errors["items.$i.slug"] = "already used"
            if ((p["name"] as? String)?.trim()?.length !in 1..80) errors["items.$i.name"] = "1-80 characters"
            val url = p["url"] as? String ?: return@forEachIndexed
            val uri = runCatching { java.net.URI(url) }.getOrNull()
            // localhost, para quien está desarrollando el suyo: lo abre su propio navegador.
            val safe = uri != null && uri.userInfo == null && !uri.host.isNullOrBlank() && (uri.scheme == "https" || LOCAL.matches(url))
            if (!safe || url.length > 2048) errors["items.$i.url"] = "https address"
        }
        if (errors.isNotEmpty()) throw InvalidInputException("invalid plugins", errors)
    }
}

/** Conexión con una tienda de StuvCommerce, dentro de la sección de integraciones. La clave de tienda es pública: solo lee el catálogo a la venta. */
object CommerceSettings {
    const val SECTION = "integrations"
    const val ENABLED = "stuvcommerce_enabled"
    const val STORE_KEY = "stuvcommerce_store_key"
    private val KEY = Regex("^sck_[A-Za-z0-9_-]{20,96}$")

    fun check(data: Map<String, Any?>) {
        val key = data[STORE_KEY]
        if (key != null && key != "" && !(key is String && KEY.matches(key))) throw InvalidInputException("invalid store key", mapOf(STORE_KEY to "a StuvCommerce store key starts with sck_"))
    }
}
