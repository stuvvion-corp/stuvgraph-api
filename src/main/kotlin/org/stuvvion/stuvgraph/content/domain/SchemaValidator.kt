package org.stuvvion.stuvgraph.content.domain

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Valida definiciones de campos (al crear/editar un tipo) y valores (al guardar una entrada). Puro: sin E/S.
 * Los errores se devuelven como `ruta → mensaje` para que REST (422) y GraphQL los expongan igual.
 */
object SchemaValidator {
    private val SLUG = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    private val COLOR = Regex("^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
    private const val MAX_DEPTH = 6

    fun validateDefinitions(fields: List<FieldDefinition>, componentApiIds: Set<String>, typeApiIds: Set<String>): Map<String, String> {
        val errors = linkedMapOf<String, String>()
        val seen = mutableSetOf<String>()
        fields.forEachIndexed { i, f ->
            val p = "fields[$i]"
            if (!FieldDefinition.NAME.matches(f.name)) errors["$p.name"] = "must match ${FieldDefinition.NAME.pattern}"
            if (!seen.add(f.name)) errors["$p.name"] = "duplicated field ${f.name}"
            f.validation?.pattern?.let { runCatching { Regex(it) }.onFailure { _ -> errors["$p.validation.pattern"] = "invalid regex" } }
            when (f.type) {
                FieldType.ENUM -> if (f.validation?.options.isNullOrEmpty()) errors["$p.validation.options"] = "enum needs options"
                FieldType.REFERENCE -> {
                    val refs = f.references.orEmpty()
                    if (refs.isEmpty()) errors["$p.references"] = "reference needs target types"
                    refs.filterNot { it in typeApiIds }.forEach { errors["$p.references"] = "unknown content type $it" }
                }
                FieldType.COMPONENT -> if (f.component == null || f.component !in componentApiIds) errors["$p.component"] = "unknown component ${f.component}"
                FieldType.DYNAMIC_ZONE -> {
                    val c = f.components.orEmpty()
                    if (c.isEmpty()) errors["$p.components"] = "dynamic zone needs components"
                    c.filterNot { it in componentApiIds }.forEach { errors["$p.components"] = "unknown component $it" }
                }
                else -> Unit
            }
        }
        return errors
    }

    /**
     * @param values valores de un idioma.
     * @param components definiciones de los componentes del proyecto por apiId (para COMPONENT y DYNAMIC_ZONE).
     * @param requireAll true en el idioma por defecto (exige `required`); false en traducciones (parciales).
     */
    fun validateValues(
        fields: List<FieldDefinition>,
        values: Map<String, Any?>,
        components: Map<String, List<FieldDefinition>>,
        requireAll: Boolean,
        path: String = "",
        depth: Int = 0,
    ): Map<String, String> {
        val errors = linkedMapOf<String, String>()
        if (depth > MAX_DEPTH) { errors[path.ifEmpty { "data" }] = "nesting too deep"; return errors }
        val known = fields.associateBy { it.name }
        values.keys.filterNot { it in known || it == "__component" }.forEach { errors[p(path, it)] = "unknown field" }
        for (f in fields) {
            val v = values[f.name]
            val fp = p(path, f.name)
            if (v == null || (v is String && v.isEmpty())) {
                if (f.required && requireAll) errors[fp] = "required"
                continue
            }
            checkValue(f, v, fp, components, depth)?.let { errors.putAll(it) }
        }
        return errors
    }

    private fun p(base: String, name: String) = if (base.isEmpty()) name else "$base.$name"

    private fun checkValue(f: FieldDefinition, v: Any, path: String, components: Map<String, List<FieldDefinition>>, depth: Int): Map<String, String>? {
        fun err(msg: String) = mapOf(path to msg)
        val rule = f.validation
        return when (f.type) {
            FieldType.TEXT, FieldType.RICH_TEXT, FieldType.MARKDOWN -> {
                if (v !is String) return err("must be a string")
                when {
                    rule?.minLength != null && v.length < rule.minLength -> err("min length ${rule.minLength}")
                    rule?.maxLength != null && v.length > rule.maxLength -> err("max length ${rule.maxLength}")
                    rule?.pattern != null && !Regex(rule.pattern).matches(v) -> err("does not match pattern")
                    else -> null
                }
            }
            FieldType.SLUG -> if (v is String && SLUG.matches(v)) null else err("invalid slug")
            FieldType.EMAIL -> if (v is String && EMAIL.matches(v)) null else err("invalid email")
            FieldType.URL -> if (v is String && (v.startsWith("https://") || v.startsWith("http://") || v.startsWith("/"))) null else err("invalid url")
            FieldType.COLOR -> if (v is String && COLOR.matches(v)) null else err("invalid color")
            FieldType.INTEGER -> if (v is Int || v is Long || (v is Number && v.toDouble() % 1.0 == 0.0)) range(v as Number, rule, path) else err("must be an integer")
            FieldType.NUMBER -> if (v is Number) range(v, rule, path) else err("must be a number")
            FieldType.BOOLEAN -> if (v is Boolean) null else err("must be a boolean")
            FieldType.DATE -> if (v is String && runCatching { LocalDate.parse(v) }.isSuccess) null else err("must be YYYY-MM-DD")
            FieldType.DATETIME -> if (v is String && runCatching { Instant.parse(v) }.isSuccess) null else err("must be ISO-8601 instant")
            FieldType.ENUM -> if (v is String && v in rule?.options.orEmpty()) null else err("must be one of ${rule?.options}")
            FieldType.JSON -> null
            FieldType.MEDIA -> if (isUuid(v) || (v is List<*> && v.all(::isUuid))) null else err("must be a media id or list of ids")
            FieldType.LOCATION -> {
                val m = v as? Map<*, *> ?: return err("must be {lat, lng}")
                val lat = (m["lat"] as? Number)?.toDouble(); val lng = (m["lng"] as? Number)?.toDouble()
                if (lat != null && lng != null && lat in -90.0..90.0 && lng in -180.0..180.0) null else err("must be {lat, lng}")
            }
            FieldType.REFERENCE -> when {
                f.many -> if (v is List<*> && v.all(::isUuid)) null else err("must be a list of entry ids")
                else -> if (isUuid(v)) null else err("must be an entry id")
            }
            FieldType.COMPONENT -> {
                val defs = components[f.component] ?: return err("unknown component")
                val items = if (f.repeatable) (v as? List<*> ?: return err("must be a list")) else listOf(v)
                items.withIndex().flatMap { (i, item) ->
                    @Suppress("UNCHECKED_CAST")
                    val map = item as? Map<String, Any?> ?: return err("must be an object")
                    validateValues(defs, map, components, true, if (f.repeatable) "$path[$i]" else path, depth + 1).entries
                }.associate { it.key to it.value }.ifEmpty { null }
            }
            FieldType.DYNAMIC_ZONE -> {
                val blocks = v as? List<*> ?: return err("must be a list of blocks")
                blocks.withIndex().flatMap { (i, item) ->
                    @Suppress("UNCHECKED_CAST")
                    val map = item as? Map<String, Any?> ?: return err("block $i must be an object")
                    val name = map["__component"] as? String
                    if (name == null || name !in f.components.orEmpty()) return mapOf("$path[$i].__component" to "not allowed here")
                    validateValues(components[name].orEmpty(), map, components, true, "$path[$i]", depth + 1).entries
                }.associate { it.key to it.value }.ifEmpty { null }
            }
        }
    }

    private fun range(n: Number, rule: FieldValidation?, path: String): Map<String, String>? {
        val d = n.toDouble()
        return when {
            rule?.min != null && d < rule.min -> mapOf(path to "min ${rule.min}")
            rule?.max != null && d > rule.max -> mapOf(path to "max ${rule.max}")
            else -> null
        }
    }

    private fun isUuid(v: Any?) = v is String && runCatching { UUID.fromString(v) }.isSuccess

    /** Ids de entradas referenciadas por campo (para `entry_references`). */
    fun references(fields: List<FieldDefinition>, values: Map<String, Any?>): Map<String, List<UUID>> =
        fields.filter { it.type == FieldType.REFERENCE }.associate { f ->
            val v = values[f.name]
            f.name to when (v) {
                is String -> listOfNotNull(runCatching { UUID.fromString(v) }.getOrNull())
                is List<*> -> v.mapNotNull { (it as? String)?.let { s -> runCatching { UUID.fromString(s) }.getOrNull() } }
                else -> emptyList()
            }
        }.filterValues { it.isNotEmpty() }
}
