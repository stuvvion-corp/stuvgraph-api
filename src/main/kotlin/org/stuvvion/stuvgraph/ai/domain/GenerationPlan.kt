package org.stuvvion.stuvgraph.ai.domain

import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.content.domain.SchemaValidator

/**
 * Qué puede escribir la IA en un tipo de contenido y cómo se lo cuenta al modelo. Imágenes, referencias y ajustes los pone
 * la persona; un componente que exige alguno de ellos no se ofrece.
 */
class GenerationPlan(private val type: ContentType, all: Collection<ContentType>) {
    private val components = all.filter { it.kind == ContentKind.COMPONENT }.associateBy { it.apiId }
    private val writable = type.fields.filter { generable(it, 0) }

    val isEmpty: Boolean get() = writable.isEmpty()
    val hasBlocks: Boolean get() = writable.any { it.type == FieldType.DYNAMIC_ZONE }

    val spec: String get() = writable.joinToString("; ") { "\"${it.name}\": ${describe(it)}" } + blocksSpec()

    private fun blocksSpec(): String {
        val zones = writable.filter { it.type == FieldType.DYNAMIC_ZONE }
        if (zones.isEmpty()) return ""
        val offered = zones.flatMap(::blocksOf).distinctBy { it.apiId }
        return "\nBloques disponibles (usa entre 3 y 8, los que mejor cuenten la página, en el orden en que se leen; no repitas en ellos el texto de otros campos):\n" +
            offered.joinToString("\n") { c -> "- {\"__component\": \"${c.apiId}\", ${c.fields.filter { f -> generable(f, 1) }.joinToString(", ") { "\"${it.name}\": ${describe(it)}" }}} (${c.name}${c.description?.let { ": $it" } ?: ""})" }
    }

    private fun describe(f: FieldDefinition): String = when (f.type) {
        FieldType.DYNAMIC_ZONE -> "lista de bloques"
        FieldType.COMPONENT -> components.getValue(f.component!!).let { c ->
            val item = "{" + c.fields.filter { generable(it, 1) }.joinToString(", ") { "\"${it.name}\": ${describe(it)}" } + "}"
            if (f.repeatable) "lista de 2 a 6 objetos $item" else "objeto $item"
        }
        else -> "${f.type.name.lowercase()} — ${f.label}" + when {
            f.type == FieldType.ENUM -> " (uno de ${f.validation?.options})"
            f.validation?.maxLength != null -> " (máx. ${f.validation.maxLength} caracteres)"
            else -> ""
        }
    }

    private fun blocksOf(zone: FieldDefinition) = zone.components.orEmpty().mapNotNull(components::get).filter { c -> writableComponent(c, 1) }
    private fun writableComponent(c: ContentType, depth: Int) = c.active && c.fields.any { generable(it, depth) } && c.fields.none { it.required && !generable(it, depth) }

    private fun generable(f: FieldDefinition, depth: Int): Boolean = when (f.type) {
        in TEXT, FieldType.ENUM -> plainText(f, depth)
        FieldType.COMPONENT -> depth < MAX_DEPTH && components[f.component]?.let { writableComponent(it, depth + 1) } == true
        FieldType.DYNAMIC_ZONE -> depth == 0 && blocksOf(f).isNotEmpty()
        else -> false
    }

    /** En los componentes del panel, un enlace, un color o una fecha también son TEXT: inventarlos solo daría trabajo. */
    private fun plainText(f: FieldDefinition, depth: Int): Boolean {
        if (depth == 0) return true
        val owner = components.values.firstOrNull { c -> c.fields.any { it === f } } ?: return true
        val ui = ((owner.meta["fields"] as? Map<*, *>)?.get(f.name) as? Map<*, *>)?.get("ui") as? String
        return ui == null || ui in WIDGETS
    }

    /** Se queda con lo que cumple el esquema: el borrador siempre se puede guardar. */
    fun fit(raw: Map<String, Any?>): Map<String, Any?> = writable.mapNotNull { f ->
        val v = clean(f, raw[f.name]) ?: return@mapNotNull null
        (f.name to v).takeIf { SchemaValidator.validateValues(listOf(f), mapOf(f.name to v), definitions, requireAll = false).isEmpty() }
    }.toMap()

    private val definitions = components.mapValues { it.value.fields }

    private fun clean(f: FieldDefinition, v: Any?): Any? = when (f.type) {
        FieldType.DYNAMIC_ZONE -> {
            val allowed = blocksOf(f).associateBy { it.apiId }
            (v as? List<*>)?.mapNotNull { b ->
                val name = (b as? Map<*, *>)?.get("__component") as? String
                allowed[name]?.let { c -> fields(c, b)?.let { mapOf("__component" to name) + it } }
            }?.takeIf { it.isNotEmpty() }
        }
        FieldType.COMPONENT -> components[f.component]?.let { c ->
            if (f.repeatable) (v as? List<*>)?.mapNotNull { fields(c, it) }?.takeIf { it.isNotEmpty() } else fields(c, v)
        }
        // Los modelos se pasan a menudo por unas letras: se corta en la última palabra que cabe.
        FieldType.TEXT -> (v as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { t -> f.validation?.maxLength?.let { max -> if (t.length <= max) t else t.take(max).substringBeforeLast(' ') } ?: t }
        else -> (v as? String)?.takeIf { it.isNotBlank() }
    }

    /** Campos válidos de un componente, o null si le falta algo obligatorio. */
    private fun fields(c: ContentType, v: Any?): Map<String, Any?>? {
        val raw = v as? Map<*, *> ?: return null
        val out = c.fields.filter { generable(it, 1) }.mapNotNull { f -> clean(f, raw[f.name])?.let { f.name to it } }.toMap()
        val valid = out.filter { (name, x) -> SchemaValidator.validateValues(listOf(c.field(name)!!), mapOf(name to x), definitions, requireAll = false).isEmpty() }
        return valid.takeIf { it.isNotEmpty() && c.fields.none { f -> f.required && f.name !in it } }
    }

    private companion object {
        const val MAX_DEPTH = 2
        val TEXT = setOf(FieldType.TEXT, FieldType.RICH_TEXT, FieldType.MARKDOWN)
        val WIDGETS = setOf("text", "textarea", "wysiwyg", "select")
    }
}
