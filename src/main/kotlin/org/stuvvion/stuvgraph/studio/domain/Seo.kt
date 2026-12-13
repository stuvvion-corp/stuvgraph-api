package org.stuvvion.stuvgraph.studio.domain

/** Resultado de una comprobación SEO individual. */
data class SeoCheckItem(val key: String, val label: String, val status: String, val message: String, val weight: Int)

data class SeoReport(val score: Int, val checks: List<SeoCheckItem>, val stats: Map<String, Any?>)

/** Lo que se analiza: un documento HTML completo o los campos de una entrada. */
data class SeoInput(
    val title: String?,
    val description: String?,
    val html: String?,
    val keyword: String? = null,
    val slug: String? = null,
    val url: String? = null,
)

/**
 * Analizador SEO sin dependencias (herramientas SEO del panel): título, descripción, encabezados, longitud, palabra
 * clave, imágenes sin alt, enlaces, slug y datos estructurados. Puntuación 0–100 ponderada.
 */
object SeoAnalyzer {
    private val TAG = Regex("<[^>]+>")
    private val SCRIPT = Regex("(?is)<(script|style|noscript)[^>]*>.*?</\\1>")
    private val WS = Regex("\\s+")

    fun stripTags(html: String) = WS.replace(TAG.replace(SCRIPT.replace(html, " "), " "), " ").trim()
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")

    fun meta(html: String, name: String): String? {
        val re = Regex("(?is)<meta\\s+[^>]*(?:name|property)=[\"']${Regex.escape(name)}[\"'][^>]*>")
        val tag = re.find(html)?.value ?: return null
        return Regex("(?is)content=[\"']([^\"']*)[\"']").find(tag)?.groupValues?.get(1)?.trim()
    }

    fun titleOf(html: String) = Regex("(?is)<title[^>]*>(.*?)</title>").find(html)?.groupValues?.get(1)?.let { stripTags(it) }

    fun analyze(input: SeoInput): SeoReport {
        val html = input.html.orEmpty()
        val title = (input.title ?: titleOf(html)).orEmpty().trim()
        val description = (input.description ?: meta(html, "description")).orEmpty().trim()
        val text = stripTags(html)
        val words = text.split(' ').filter { it.isNotBlank() }
        val h1 = Regex("(?is)<h1[^>]*>(.*?)</h1>").findAll(html).map { stripTags(it.groupValues[1]) }.toList()
        val h2 = Regex("(?is)<h2[\\s>]").findAll(html).count()
        val images = Regex("(?is)<img\\b[^>]*>").findAll(html).map { it.value }.toList()
        val noAlt = images.count { !Regex("(?is)\\balt=[\"'][^\"']+[\"']").containsMatchIn(it) }
        val links = Regex("(?is)<a\\b[^>]*href=[\"']([^\"']+)[\"']").findAll(html).map { it.groupValues[1] }.toList()
        val external = links.count { it.startsWith("http") && (input.url == null || !it.startsWith(origin(input.url))) }
        val keyword = input.keyword?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val density = if (keyword != null && words.isNotEmpty()) {
            val hits = Regex("\\b${Regex.escape(keyword)}\\b").findAll(text.lowercase()).count()
            hits * 100.0 / words.size
        } else null

        val c = mutableListOf<SeoCheckItem>()
        fun add(key: String, label: String, ok: Boolean, warn: Boolean, okMsg: String, badMsg: String, weight: Int) =
            c.add(SeoCheckItem(key, label, if (ok) "pass" else if (warn) "warning" else "fail", if (ok) okMsg else badMsg, weight))

        add("title", "Título", title.length in 30..60, title.isNotEmpty(), "Longitud correcta (${title.length} caracteres).",
            if (title.isEmpty()) "Falta el título." else "El título tiene ${title.length} caracteres; lo ideal son 30–60.", 15)
        add("description", "Meta descripción", description.length in 70..160, description.isNotEmpty(), "Longitud correcta (${description.length} caracteres).",
            if (description.isEmpty()) "Falta la meta descripción." else "Tiene ${description.length} caracteres; lo ideal son 70–160.", 15)
        if (input.html != null) {
            add("h1", "Encabezado H1", h1.size == 1, h1.size > 1, "Un único H1.", if (h1.isEmpty()) "No hay H1." else "Hay ${h1.size} H1; usa solo uno.", 10)
            add("headings", "Subtítulos", h2 > 0 || words.size < 300, false, "El texto está estructurado con H2.", "Añade subtítulos H2 para estructurar el contenido.", 5)
            add("length", "Longitud del contenido", words.size >= 300, words.size >= 150, "${words.size} palabras.", "Solo ${words.size} palabras; apunta a 300 o más.", 15)
            add("images", "Texto alternativo", noAlt == 0, false, if (images.isEmpty()) "Sin imágenes." else "Todas las imágenes tienen alt.", "$noAlt de ${images.size} imágenes sin texto alternativo.", 10)
            add("links", "Enlaces", links.isNotEmpty(), false, "${links.size} enlaces (${external} externos).", "No hay enlaces; añade enlaces internos o externos relevantes.", 5)
        }
        if (input.url != null || input.html?.contains("<head", true) == true) {
            add("canonical", "URL canónica", Regex("(?is)<link[^>]+rel=[\"']canonical[\"']").containsMatchIn(html), false, "Tiene etiqueta canonical.", "Falta <link rel=\"canonical\">.", 5)
            add("og", "Open Graph", meta(html, "og:title") != null && meta(html, "og:image") != null, meta(html, "og:title") != null, "Tiene og:title y og:image.", "Faltan etiquetas Open Graph (og:title, og:image).", 5)
            add("schema", "Datos estructurados", html.contains("application/ld+json", true), false, "Incluye JSON-LD.", "No hay datos estructurados (JSON-LD).", 5)
            add("lang", "Idioma", Regex("(?is)<html[^>]+lang=").containsMatchIn(html), false, "Declara el idioma.", "Falta el atributo lang en <html>.", 3)
            add("viewport", "Móvil", meta(html, "viewport") != null, false, "Tiene meta viewport.", "Falta la meta viewport.", 2)
        }
        input.slug?.let { s -> add("slug", "Slug", Regex("^[a-z0-9]+(-[a-z0-9]+)*$").matches(s) && s.length <= 75, s.isNotEmpty(), "Slug limpio.", "Usa minúsculas, guiones y menos de 75 caracteres.", 5) }
        if (keyword != null) {
            add("keyword_title", "Palabra clave en el título", title.lowercase().contains(keyword), false, "El título incluye la palabra clave.", "El título no incluye \"$keyword\".", 5)
            add("keyword_density", "Densidad de la palabra clave", density != null && density in 0.5..2.5, density != null && density > 0, "Densidad ${"%.1f".format(density ?: 0.0)} %.", "Densidad ${"%.1f".format(density ?: 0.0)} %; lo ideal es 0,5–2,5 %.", 5)
        }
        val total = c.sumOf { it.weight }.coerceAtLeast(1)
        val got = c.sumOf { if (it.status == "pass") it.weight else if (it.status == "warning") it.weight / 2 else 0 }
        return SeoReport((got * 100) / total, c, mapOf(
            "title" to title, "description" to description, "words" to words.size, "h1" to h1, "images" to images.size,
            "imagesWithoutAlt" to noAlt, "links" to links.size, "externalLinks" to external, "keywordDensity" to density,
        ))
    }

    private fun origin(url: String) = Regex("^(https?://[^/]+)").find(url)?.value ?: url
}

