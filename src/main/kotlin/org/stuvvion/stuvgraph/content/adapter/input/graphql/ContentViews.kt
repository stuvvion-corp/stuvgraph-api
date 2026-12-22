package org.stuvvion.stuvgraph.content.adapter.input.graphql

import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType

/** Metadatos SEO tipados. Acepta las claves del CMS PHP (`og_image`) y las del panel (`ogImage`, `metaDescription`). */
class SeoView(private val raw: Map<String, Any?>) {
    private fun text(vararg keys: String) = keys.firstNotNullOfOrNull { k -> raw[k]?.toString()?.takeIf { it.isNotBlank() } }
    val title get() = text("title", "metaTitle", "meta_title")
    val description get() = text("description", "metaDescription", "meta_description")
    val canonical get() = text("canonical", "canonicalUrl", "canonical_url")
    val ogImage get() = text("ogImage", "og_image")
    val noindex get() = (raw["noindex"] ?: raw["noIndex"])?.toString().let { it == "true" || it == "1" }
}

/** Definición de campo tipada: lo que valida la API más lo que usa el editor (`meta.fields[<campo>]`). */
class FieldView(val def: FieldDefinition, owner: ContentType) {
    private val editor: Map<*, *> = ((owner.meta["fields"] as? Map<*, *>)?.get(def.name) as? Map<*, *>).orEmpty()
    val name get() = def.name
    val label get() = def.label
    val type get() = def.type
    val widget get() = editor["ui"]?.toString()
    val required get() = def.required || editor["required"] == true
    val localized get() = def.localized || editor["translatable"] == true
    val unique get() = def.unique
    val many get() = def.many
    val repeatable get() = def.repeatable
    val instructions get() = def.description
    val options: Any? get() = editor["options"] ?: def.validation?.options?.map { mapOf("label" to it, "value" to it) }
    val settings: Any? get() = editor["settings"]
    val defaultValue: Any? get() = editor["default"]
    val validation get() = def.validation
    val references get() = def.references
    val component get() = def.component
    val components get() = def.components
}

/** Un bloque de una zona dinámica. */
class SectionView(val order: Int, raw: Map<*, *>, val locale: String) {
    val component: String = raw["__component"]?.toString().orEmpty()
    val data: Map<String, Any?> = raw.entries.filter { it.key != "__component" }.associate { it.key.toString() to it.value }
}

data class SectionMediaView(val field: String, val row: Int?, val id: String?, val url: String, val mimeType: String?, val alt: String?, val width: Int?, val height: Int?)

/**
 * Archivos de un bloque, localizados sin conocer el sitio que los consume:
 * - objetos heredados del PHP (`{id, url|original_url, mime_type, …}`), cuya URL `/storage/…` se resuelve a la entrega pública;
 * - ids de medios en campos MEDIA, que resuelve quien llama con [mediaIds].
 */
object SectionMedia {
    private val STORAGE = Regex("^(?:https?://[^/]+)?/storage/(\\d+)/(.+)$")

    fun embedded(data: Map<String, Any?>, publicBase: String): List<SectionMediaView> =
        data.flatMap { (field, v) -> items(field, null, v, publicBase, nested = true) }

    private fun items(field: String, row: Int?, v: Any?, base: String, nested: Boolean): List<SectionMediaView> = when (v) {
        is Map<*, *> -> view(field, row, v, base)?.let(::listOf)
            ?: if (nested) v.flatMap { (k, x) -> items("$field.$k", row, x, base, nested = false) } else emptyList()
        is List<*> -> v.flatMapIndexed { i, x ->
            val file = (x as? Map<*, *>)?.let { view(field, i, it, base) }
            if (file != null) listOf(file)
            else if (nested && x is Map<*, *>) x.flatMap { (k, y) -> items("$field.$k", i, y, base, nested = false) } else emptyList()
        }
        else -> emptyList()
    }

    private fun view(field: String, row: Int?, m: Map<*, *>, base: String): SectionMediaView? {
        // Un enlace `{label, url}` no es un archivo: hace falta algún dato propio de un medio.
        val url = (m["original_url"] ?: m["url"]) as? String ?: return null
        val isFile = m["id"] != null || m["mime_type"] != null || m["mimeType"] != null || m["original_url"] != null || STORAGE.matches(url)
        if (!isFile) return null
        val alt = m["alt"] ?: (m["custom_properties"] as? Map<*, *>)?.get("alt")
        return SectionMediaView(field, row, m["id"]?.toString(), publicUrl(url, base), (m["mime_type"] ?: m["mimeType"])?.toString(), alt?.toString(),
            (m["width"] as? Number)?.toInt(), (m["height"] as? Number)?.toInt())
    }

    fun publicUrl(url: String, base: String): String =
        STORAGE.matchEntire(url)?.let { "${base.trimEnd('/')}/api/v1/public/media/legacy/${it.groupValues[1]}/${it.groupValues[2]}" } ?: url

    /** (campo, fila, id) de cada valor de un campo MEDIA, incluidos los de componentes anidados un nivel. */
    fun mediaIds(data: Map<String, Any?>, fields: List<FieldDefinition>, components: Map<String, ContentType>): List<Triple<String, Int?, String>> =
        fields.flatMap { f ->
            val v = data[f.name]
            when (f.type) {
                FieldType.MEDIA -> when (v) {
                    is String -> listOf(Triple(f.name, null, v))
                    is List<*> -> v.mapIndexedNotNull { i, x -> (x as? String)?.let { Triple(f.name, i, it) } }
                    else -> emptyList()
                }
                FieldType.COMPONENT -> {
                    val sub = components[f.component]?.fields.orEmpty().filter { it.type == FieldType.MEDIA }
                    val rows = if (v is List<*>) v.mapIndexed { i, x -> i to x } else listOf(null to v)
                    rows.flatMap { (i, x) -> sub.mapNotNull { s -> ((x as? Map<*, *>)?.get(s.name) as? String)?.let { Triple("${f.name}.${s.name}", i, it) } } }
                }
                else -> emptyList()
            }
        }
}

/** Categoría editorial tipada (como la del CMS PHP). `parentId` es la referencia guardada en la entrada. */
data class CategoryView(val entry: EntryView) {
    val id get() = entry.id
    val name get() = entry.values["name"]?.toString().orEmpty()
    val slug get() = entry.slug
    val description get() = entry.values["description"]?.toString()
    val position get() = (entry.values["position"] as? Number)?.toInt() ?: 0
    val enabled get() = entry.values["enabled"] as? Boolean ?: (entry.status.name == "PUBLISHED")
    val metadata: Any? get() = entry.values["metadata"]
    val parentId get() = entry.values["parent"]?.toString()
    val createdAt get() = entry.createdAt
    val updatedAt get() = entry.updatedAt
}
