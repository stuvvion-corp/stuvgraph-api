package org.stuvvion.stuvgraph.content.domain

/** Definición de un tipo para sembrar (estructura base o plantillas). */
data class TypeSeed(
    val apiId: String,
    val name: String,
    val description: String?,
    val kind: ContentKind,
    val fields: List<FieldDefinition>,
    val meta: Map<String, Any?> = emptyMap(),
    val sortOrder: Int = 0,
)

/**
 * Estructura base de todo proyecto: los módulos fijos del panel (Posts, Páginas, Legales y Categorías) con los mismos
 * apiId y campos que usa el importador, para que el contenido migrado y el nuevo se editen en las mismas pantallas.
 * Las secciones (zona dinámica `sections`) se añaden cuando el proyecto define grupos de campos.
 */
object BaseStructure {
    private val doc = listOf(
        FieldDefinition(name = "title", label = "Título", type = FieldType.TEXT, required = true, localized = true),
        FieldDefinition(name = "content", label = "Contenido", type = FieldType.RICH_TEXT, localized = true),
    )

    val TYPES: List<TypeSeed> = listOf(
        TypeSeed("category", "Categorías", null, ContentKind.COLLECTION, listOf(
            FieldDefinition(name = "name", label = "Nombre", type = FieldType.TEXT, required = true),
            FieldDefinition(name = "description", label = "Descripción", type = FieldType.RICH_TEXT),
            FieldDefinition(name = "position", label = "Posición", type = FieldType.INTEGER),
            FieldDefinition(name = "enabled", label = "Activa", type = FieldType.BOOLEAN),
            FieldDefinition(name = "parent", label = "Categoría padre", type = FieldType.REFERENCE, references = listOf("category")),
            FieldDefinition(name = "metadata", label = "Metadatos", type = FieldType.JSON),
        ), mapOf("system" to true), 1),
        TypeSeed("post", "Posts", null, ContentKind.COLLECTION, doc, mapOf("system" to true), 2),
        TypeSeed("page", "Páginas", null, ContentKind.COLLECTION, doc, mapOf("system" to true), 3),
        TypeSeed("legal", "Legales", null, ContentKind.COLLECTION, listOf(
            FieldDefinition(name = "title", label = "Título", type = FieldType.TEXT, required = true),
            FieldDefinition(name = "content", label = "Contenido", type = FieldType.RICH_TEXT),
        ), mapOf("system" to true), 4),
    )

    val API_IDS: Set<String> = TYPES.map { it.apiId }.toSet()
}

/** Tamaño aproximado de un valor JSON (para limitar metadatos sin depender del serializador). */
object JsonSize {
    fun of(v: Any?): Int = when (v) {
        null -> 4
        is String -> v.length + 2
        is Map<*, *> -> v.entries.sumOf { (k, x) -> k.toString().length + 3 + of(x) } + 2
        is Collection<*> -> v.sumOf { of(it) + 1 } + 2
        else -> v.toString().length
    }
}
