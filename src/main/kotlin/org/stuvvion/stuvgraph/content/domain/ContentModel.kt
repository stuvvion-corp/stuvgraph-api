package org.stuvvion.stuvgraph.content.domain

import java.time.Instant
import java.util.UUID

enum class ContentKind { COLLECTION, SINGLE, COMPONENT }

/** Tipos de campo del motor de esquema. Cubre lo que el CMS PHP tenía (7) y lo que exigen Strapi/Hygraph. */
enum class FieldType {
    TEXT, RICH_TEXT, MARKDOWN, SLUG, EMAIL, URL, COLOR,
    INTEGER, NUMBER, BOOLEAN, DATE, DATETIME,
    ENUM, JSON, MEDIA, LOCATION,
    /** Relación con entradas de otros tipos (1:N si `many=false`, N:M si `many=true`). */
    REFERENCE,
    /** Grupo de campos anidado definido por un tipo de kind COMPONENT; `repeatable` lo convierte en lista. */
    COMPONENT,
    /** Lista ordenada de bloques; cada bloque es uno de los componentes permitidos (`__component`). */
    DYNAMIC_ZONE,
}

data class FieldValidation(
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val min: Double? = null,
    val max: Double? = null,
    val pattern: String? = null,
    val options: List<String>? = null,
)

data class FieldDefinition(
    val name: String,
    val label: String = name,
    val type: FieldType,
    val required: Boolean = false,
    val localized: Boolean = false,
    val unique: Boolean = false,
    val description: String? = null,
    val validation: FieldValidation? = null,
    /** REFERENCE: apiIds de los tipos destino. */
    val references: List<String>? = null,
    val many: Boolean = false,
    /** COMPONENT: apiId del componente. DYNAMIC_ZONE: componentes permitidos. */
    val component: String? = null,
    val components: List<String>? = null,
    val repeatable: Boolean = false,
) {
    companion object { val NAME = Regex("^[a-z][a-zA-Z0-9_]{0,63}$") }
}

data class ContentType(
    val id: UUID,
    val projectId: UUID,
    val apiId: String,
    val name: String,
    val description: String?,
    val kind: ContentKind,
    val fields: List<FieldDefinition>,
    val active: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** Metadatos del editor (p. ej. grupo de campos: dónde se usa, icono, widget de cada campo). No afectan a la validación. */
    val meta: Map<String, Any?> = emptyMap(),
    val sortOrder: Int = 0,
    /** Lo publicado de este tipo se puede leer sin credencial (`/api/v1/public/content`). */
    val publicRead: Boolean = false,
) {
    fun field(name: String): FieldDefinition? = fields.firstOrNull { it.name == name }

    companion object { val API_ID = Regex("^[a-z][a-zA-Z0-9]{0,63}$") }
}

enum class EntryStatus { DRAFT, IN_REVIEW, SCHEDULED, PUBLISHED, ARCHIVED }

/** `data` = idioma → (campo → valor). */
typealias LocalizedData = Map<String, Map<String, Any?>>

data class Entry(
    val id: UUID,
    val projectId: UUID,
    val contentTypeId: UUID,
    val contentTypeApiId: String,
    val slug: String?,
    val status: EntryStatus,
    val data: LocalizedData,
    val seo: Map<String, Any?>?,
    val version: Int,
    val publishAt: Instant?,
    val publishedAt: Instant?,
    val createdBy: String?,
    val updatedBy: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    /**
     * Versión que ven los lectores mientras hay cambios sin publicar sobre contenido publicado. null = lo que hay en [data]
     * es lo publicado (o la entrada no está publicada).
     */
    val liveVersion: Int? = null,
) {
    val hasPendingChanges: Boolean get() = liveVersion != null

    /** Valores de un idioma con caída al idioma por defecto campo a campo. */
    fun valuesFor(locale: String, defaultLocale: String): Map<String, Any?> {
        val base = data[defaultLocale].orEmpty()
        val loc = if (locale == defaultLocale) emptyMap() else data[locale].orEmpty()
        return base + loc
    }
}

data class EntryVersion(val version: Int, val status: EntryStatus, val data: LocalizedData, val seo: Map<String, Any?>?, val author: String?, val createdAt: Instant)
