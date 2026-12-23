package org.stuvvion.stuvgraph.ai.domain

enum class AiOperation { GENERATE, REWRITE, TRANSLATE, SEO, ALT_TEXT, CONTENT_MODEL, EMBED }

enum class RewriteStyle { SHORTEN, EXPAND, FORMAL, FRIENDLY, PERSUASIVE, FIX_GRAMMAR, SIMPLIFY }

/** Formato del texto largo: los campos `RICH_TEXT` guardan HTML y los `MARKDOWN`, Markdown. */
enum class TextFormat {
    MARKDOWN, HTML;

    companion object {
        private val TAG = Regex("</?(p|h[1-6]|ul|ol|li|blockquote|pre|table|figure|div|strong|em|a|br|img)\\b[^>]*>", RegexOption.IGNORE_CASE)

        /** Al reescribir se conserva el formato de entrada. */
        fun of(text: String) = if (TAG.containsMatchIn(text)) HTML else MARKDOWN
    }
}

data class Usage(val inputTokens: Int, val outputTokens: Int) {
    val total: Int get() = inputTokens + outputTokens
    operator fun plus(o: Usage) = Usage(inputTokens + o.inputTokens, outputTokens + o.outputTokens)
    companion object { val ZERO = Usage(0, 0) }
}

/** Imagen para descripción (alt text). Bytes ya validados (tipo y tamaño) por la capa web. */
class ImageInput(val bytes: ByteArray, val mimeType: String)

data class TextRequest(
    val system: String,
    val user: String,
    val maxTokens: Int,
    val temperature: Double = 0.4,
    val image: ImageInput? = null,
)

data class TextResult(val text: String, val usage: Usage, val model: String)

data class SeoSuggestion(val title: String, val description: String, val slug: String, val keywords: List<String>)

/** Borrador devuelto por la IA. Nada se guarda ni publica sin que el editor lo acepte. */
data class AiDraft<T>(val result: T, val usage: Usage, val model: String, val generationId: java.util.UUID)
