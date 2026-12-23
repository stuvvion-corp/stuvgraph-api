package org.stuvvion.stuvgraph.ai.domain

import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType

/**
 * Textos traducibles de una entrada, incluidos los de sus bloques y componentes. Cada uno se identifica por su ruta
 * (`title`, `sections.0.items.2.label`), que es la misma al leerlos y al poner la traducción.
 */
class EntryTexts(private val type: ContentType, components: Collection<ContentType>) {
    private val components = components.associateBy { it.apiId }

    fun collect(values: Map<String, Any?>): Map<String, String> {
        val out = linkedMapOf<String, String>()
        rebuild(values) { path, text -> out[path] = text; text }
        return out
    }

    /** Valores del idioma de destino: los textos traducidos y, de lo demás que varía por idioma, una copia del original. */
    fun translated(source: Map<String, Any?>, texts: Map<String, String>): Map<String, Any?> = rebuild(source) { path, text -> texts[path] ?: text }

    private fun rebuild(values: Map<String, Any?>, visit: (String, String) -> String): Map<String, Any?> =
        type.fields.filter { it.localized && values[it.name] != null }.associate { it.name to value(it, values[it.name], it.name, visit) }

    private fun value(f: FieldDefinition, v: Any?, path: String, visit: (String, String) -> String): Any? = when {
        f.type in TEXT -> (v as? String)?.let { if (it.isBlank()) it else visit(path, it) } ?: v
        f.type == FieldType.COMPONENT -> if (v is List<*>) v.mapIndexed { i, item -> block(f.component, item, "$path.$i", visit) } else block(f.component, v, path, visit)
        f.type == FieldType.DYNAMIC_ZONE -> (v as? List<*>)?.mapIndexed { i, item -> block((item as? Map<*, *>)?.get("__component") as? String, item, "$path.$i", visit) } ?: v
        else -> v
    }

    private fun block(apiId: String?, v: Any?, path: String, visit: (String, String) -> String): Any? {
        val component = components[apiId] ?: return v
        @Suppress("UNCHECKED_CAST") val map = v as? Map<String, Any?> ?: return v
        return map.mapValues { (name, x) -> component.field(name)?.takeIf { it.type !in TEXT || translatable(component, it) }?.let { value(it, x, "$path.$name", visit) } ?: x }
    }

    companion object {
        private val TEXT = setOf(FieldType.TEXT, FieldType.RICH_TEXT, FieldType.MARKDOWN)
        private val WIDGETS = setOf(null, "text", "textarea", "wysiwyg")

        /** El panel guarda en `meta` si el texto se traduce y su editor: un enlace o un color también son TEXT para la API. */
        private fun translatable(owner: ContentType, f: FieldDefinition): Boolean {
            val editor = (owner.meta["fields"] as? Map<*, *>)?.get(f.name) as? Map<*, *>
            return (editor?.get("ui") as? String) in WIDGETS && (editor?.get("translatable") as? Boolean ?: true)
        }
    }
}

/** Parte textos largos por bloques completos: un modelo pequeño corta o resume lo que no cabe en una respuesta. */
object TextChunks {
    const val SIZE = 3_000
    private val TAG = Regex("<(/?)([a-zA-Z][a-zA-Z0-9]*)[^>]*?(/?)>")
    private val VOID = setOf("br", "img", "hr", "input", "source", "wbr", "col", "embed")

    fun split(text: String, size: Int = SIZE): List<String> {
        if (text.length <= size) return listOf(text)
        val blocks = if (TextFormat.of(text) == TextFormat.HTML) htmlBlocks(text) else text.split(Regex("(?<=\\n\\n)"))
        val out = mutableListOf(StringBuilder())
        for (b in blocks) {
            if (out.last().isNotEmpty() && out.last().length + b.length > size) out += StringBuilder()
            out.last().append(b)
        }
        return out.map { it.toString() }.filter { it.isNotEmpty() }
    }

    /** Corta solo donde no queda ninguna etiqueta abierta. */
    private fun htmlBlocks(html: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0; var start = 0
        for (m in TAG.findAll(html)) {
            val (close, name, self) = m.destructured
            if (self.isNotEmpty() || name.lowercase() in VOID) continue
            depth = (depth + if (close.isEmpty()) 1 else -1).coerceAtLeast(0)
            if (depth == 0 && close.isNotEmpty()) { out += html.substring(start, m.range.last + 1); start = m.range.last + 1 }
        }
        if (start < html.length) out += html.substring(start)
        return out
    }
}
