package org.stuvvion.stuvgraph.importer.domain

import java.time.Instant
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType

/** Plan de contenido de un equipo: tipos y entradas listos para escribir, más avisos para el informe. */
data class ContentPlan(val types: List<TypeDraft>, val entries: List<EntryDraft>, val warnings: List<String>, val locales: List<String>)

/**
 * Convierte el modelo de campos dinámicos del PHP en tipos de StuvGraph 2:
 * - cada grupo (`cpts`) → componente `<slug>Section`; un repetidor → componente `<slug><Campo>Item` repetible;
 * - `posts`, `pages` → colecciones `post`, `page` con `title`, `content` y `sections` (zona dinámica, por idioma);
 * - grupos standalone o con entradas → colección `<slug>` con `title` y `sections`;
 * - `legals` → `legal`; `categories` → `category` (con referencia a su padre).
 * El JSON que produce `sections` por idioma es el mismo que devolvía `toStructuredData` del PHP.
 */
class LegacyPlanner(private val snapshot: LegacySnapshot, private val now: Instant) {

    private val fieldsByGroup = snapshot.fields.groupBy { it.groupId }
    private val valuesBySection = snapshot.values.groupBy { it.sectionId }
    private val sectionsByOwner = snapshot.sections.groupBy { it.ownerRef }

    fun plan(team: LegacyTeam): ContentPlan {
        val warnings = mutableListOf<String>()
        val groups = snapshot.groups.filter { it.teamId == team.id }
        val groupIds = groups.map { it.id }.toSet()
        val components = linkedMapOf<Long, TypeDraft>()      // grupo → componente
        val fieldNames = hashMapOf<Long, String>()            // cpt_definitions.id → nombre nuevo
        val extraComponents = mutableListOf<TypeDraft>()

        for (g in groups.sortedBy { it.order }) {
            val apiId = LegacyMapping.apiId(g.slug, "Section")
            val top = fieldsByGroup[g.id].orEmpty().filter { it.parentId == null }.sortedBy { it.order }
            val used = hashSetOf<String>()
            val legacyFields = linkedMapOf<String, Any?>()
            val fieldsMeta = linkedMapOf<String, Any?>()
            val defs = top.map { f ->
                val name = unique(LegacyMapping.fieldName(f.name), used).also { fieldNames[f.id] = it }
                fieldsMeta[name] = editorMeta(f)
                if (f.type.equals("repeater", true)) {
                    val itemApi = LegacyMapping.apiId(g.slug, LegacyMapping.pascal(f.name) + "Item")
                    val subUsed = hashSetOf<String>()
                    val subLegacy = linkedMapOf<String, Any?>()
                    val subMeta = linkedMapOf<String, Any?>()
                    val subs = fieldsByGroup[g.id].orEmpty().filter { it.parentId == f.id }.sortedBy { it.order }.map { s ->
                        val sn = unique(LegacyMapping.fieldName(s.name), subUsed).also { fieldNames[s.id] = it }
                        subLegacy[sn] = mapOf("name" to s.name, "type" to s.type)
                        subMeta[sn] = editorMeta(s)
                        def(sn, s)
                    }
                    extraComponents += TypeDraft(itemApi, "${g.title} · ${f.label}", null, ContentKind.COMPONENT, subs, legacy = mapOf("fields" to subLegacy),
                        meta = mapOf("item" to true, "fields" to subMeta))
                    legacyFields[name] = mapOf("name" to f.name, "type" to f.type, "item" to itemApi)
                    FieldDefinition(name = name, label = f.label, type = FieldType.COMPONENT, component = itemApi, repeatable = true, localized = false, description = f.instructions)
                } else {
                    legacyFields[name] = mapOf("name" to f.name, "type" to f.type)
                    def(name, f)
                }
            }
            components[g.id] = TypeDraft(apiId, g.title, g.description, ContentKind.COMPONENT, defs, g.active, g.order,
                legacy = mapOf("cptId" to g.id, "slug" to g.slug, "title" to g.title, "fields" to legacyFields),
                meta = mapOf(
                    "group" to mapOf("slug" to g.slug, "contentType" to g.contentType, "standalone" to g.standalone, "label" to g.standaloneLabel, "icon" to g.standaloneIcon),
                    "fields" to fieldsMeta,
                ))
        }
        val allComponents = components.values.map { it.apiId }

        fun sectionsField() = FieldDefinition(name = "sections", label = "Secciones", type = FieldType.DYNAMIC_ZONE, localized = true, components = allComponents)
        val types = mutableListOf<TypeDraft>()
        types += extraComponents
        types += components.values
        val docFields = listOf(
            FieldDefinition(name = "title", label = "Título", type = FieldType.TEXT, required = true, localized = true),
            FieldDefinition(name = "content", label = "Contenido", type = FieldType.RICH_TEXT, localized = true),
            sectionsField(),
        )
        types += TypeDraft("post", "Posts", null, ContentKind.COLLECTION, docFields, meta = mapOf("system" to true))
        types += TypeDraft("page", "Páginas", null, ContentKind.COLLECTION, docFields, meta = mapOf("system" to true))
        types += TypeDraft("legal", "Legales", null, ContentKind.COLLECTION, listOf(
            FieldDefinition(name = "title", label = "Título", type = FieldType.TEXT, required = true),
            FieldDefinition(name = "content", label = "Contenido", type = FieldType.RICH_TEXT),
        ), meta = mapOf("system" to true))
        types += TypeDraft("category", "Categorías", null, ContentKind.COLLECTION, listOf(
            FieldDefinition(name = "name", label = "Nombre", type = FieldType.TEXT, required = true),
            FieldDefinition(name = "description", label = "Descripción", type = FieldType.RICH_TEXT),
            FieldDefinition(name = "position", label = "Posición", type = FieldType.INTEGER),
            FieldDefinition(name = "enabled", label = "Activa", type = FieldType.BOOLEAN),
            FieldDefinition(name = "parent", label = "Categoría padre", type = FieldType.REFERENCE, references = listOf("category")),
            FieldDefinition(name = "metadata", label = "Metadatos", type = FieldType.JSON),
        ), meta = mapOf("system" to true))

        val entryGroups = snapshot.cptEntries.filter { it.teamId == team.id }.map { it.groupId }.toSet()
        val collections = hashMapOf<Long, String>()
        val takenApi = types.map { it.apiId }.toHashSet()
        for (g in groups.filter { it.standalone || it.id in entryGroups }) {
            var api = LegacyMapping.apiId(g.slug)
            if (api in LegacyMapping.RESERVED || api in takenApi) api = LegacyMapping.apiId("cpt-" + g.slug)
            takenApi += api; collections[g.id] = api
            types += TypeDraft(api, g.title, g.description, ContentKind.COLLECTION, listOf(
                FieldDefinition(name = "title", label = "Título", type = FieldType.TEXT, required = true),
                sectionsField(),
            ), g.active, g.order, legacy = mapOf("cptId" to g.id, "slug" to g.slug, "title" to g.title, "entries" to true),
                meta = mapOf("module" to mapOf("group" to components.getValue(g.id).apiId)))
        }

        // ---- Entradas
        val entries = mutableListOf<EntryDraft>()
        // Idiomas: los activos del equipo más cualquiera que aparezca en el contenido (no se pierde ninguna traducción).
        val docs = snapshot.documents.filter { it.teamId == team.id }
        val teamSections = snapshot.sections.filter { it.groupId in groupIds }.map { it.id }.toSet()
        val seen = docs.flatMap { it.title.keys + it.content.keys } +
            snapshot.values.filter { it.sectionId in teamSections }.mapNotNull { it.locale }
        val locales = (listOf(team.defaultLocale) + team.locales + seen.filter { Regex("^[a-z]{2}(-[A-Z]{2})?$").matches(it) }).distinct()
        fun sectionsFor(ref: String): Map<String, List<Map<String, Any?>>> {
            val secs = sectionsByOwner[ref].orEmpty().filter { it.groupId in groupIds }.sortedWith(compareBy({ it.order }, { it.id }))
            val linked = secs.count { it.linkedEntryId != null }
            if (linked > 0) warnings += "$ref: $linked secciones enlazadas a una entrada (cpt_entry_id) — el enlace no se migra"
            val dropped = sectionsByOwner[ref].orEmpty().count { it.groupId !in groupIds }
            if (dropped > 0) warnings += "$ref: $dropped secciones de grupos de otro equipo o borrados — omitidas"
            if (secs.isEmpty()) return emptyMap()
            return locales.associateWith { loc -> secs.map { block(it, components.getValue(it.groupId).apiId, loc, team.defaultLocale, fieldNames) } }
        }

        val slugs = hashMapOf<String, HashSet<String>>()
        fun slugFor(type: String, raw: String?, id: Long): String? {
            val s = LegacyMapping.slug(raw) ?: return null
            val set = slugs.getOrPut(type) { hashSetOf() }
            return if (set.add(s)) s else "$s-$id".take(200).also { set += it; warnings += "$type:$id slug duplicado '$s' → '$it'" }
        }

        for (d in snapshot.documents.filter { it.teamId == team.id }.sortedBy { it.id }) {
            val type = if (d.table == "pages") "page" else "post"
            val ref = LegacyMapping.legacyRef(d.table, d.id)
            val sections = sectionsFor(ref)
            val title = d.title.mapKeys { (k, _) -> k.ifEmpty { team.defaultLocale } }
            val content = d.content.mapKeys { (k, _) -> k.ifEmpty { team.defaultLocale } }
            val data = linkedMapOf<String, Map<String, Any?>>()
            for (loc in locales) {
                val v = linkedMapOf<String, Any?>()
                (title[loc]?.takeIf { it.isNotBlank() } ?: if (loc == team.defaultLocale) (title.values.firstOrNull { it.isNotBlank() } ?: d.slug ?: "(sin título)") else null)?.let { v["title"] = it }
                content[loc]?.takeIf { it.isNotEmpty() }?.let { v["content"] = it }
                sections[loc]?.let { v["sections"] = it }
                if (v.isNotEmpty() || loc == team.defaultLocale) data[loc] = v
            }
            val (st, pAt, pubAt) = LegacyMapping.status(d.status, d.publishedAt, now)
            entries += EntryDraft(ref, type, slugFor(type, d.slug, d.id), st, data, d.seo, pAt, pubAt, d.createdAt, d.updatedAt)
        }

        for (e in snapshot.cptEntries.filter { it.teamId == team.id }.sortedBy { it.id }) {
            val type = collections[e.groupId] ?: run { warnings += "cpt_entries:${e.id}: grupo ${e.groupId} no encontrado — omitida"; null } ?: continue
            val ref = LegacyMapping.legacyRef("cpt_entries", e.id)
            val sections = sectionsFor(ref)
            val data = linkedMapOf<String, Map<String, Any?>>()
            for (loc in locales) {
                val v = linkedMapOf<String, Any?>()
                if (loc == team.defaultLocale) v["title"] = e.title.ifBlank { e.slug ?: "(sin título)" }
                sections[loc]?.let { v["sections"] = it }
                if (v.isNotEmpty()) data[loc] = v
            }
            val (st, pAt, pubAt) = LegacyMapping.status(e.status, null, now)
            entries += EntryDraft(ref, type, slugFor(type, e.slug, e.id), st, data, null, pAt, pubAt.takeIf { st == EntryStatus.PUBLISHED }?.let { e.updatedAt ?: it }, e.createdAt, e.updatedAt)
        }

        for (l in snapshot.legals.filter { it.teamId == team.id }.sortedBy { it.id }) {
            val v = linkedMapOf<String, Any?>("title" to l.title.ifBlank { l.slug ?: "(sin título)" })
            l.content?.takeIf { it.isNotEmpty() }?.let { v["content"] = it }
            entries += EntryDraft(
                LegacyMapping.legacyRef("legals", l.id), "legal", slugFor("legal", l.slug, l.id),
                if (l.enabled) EntryStatus.PUBLISHED else EntryStatus.DRAFT, mapOf(team.defaultLocale to v), null, null,
                if (l.enabled) (l.updatedAt ?: now) else null, l.createdAt, l.updatedAt,
            )
        }

        for (c in snapshot.categories.filter { it.teamId == team.id }.sortedBy { it.id }) {
            val v = linkedMapOf<String, Any?>("name" to c.name.ifBlank { c.slug ?: "(sin nombre)" }, "position" to c.position, "enabled" to c.enabled)
            c.description?.takeIf { it.isNotEmpty() }?.let { v["description"] = it }
            c.metadata?.let { v["metadata"] = it }
            entries += EntryDraft(
                LegacyMapping.legacyRef("categories", c.id), "category", slugFor("category", c.slug, c.id),
                if (c.enabled) EntryStatus.PUBLISHED else EntryStatus.DRAFT,
                mapOf(team.defaultLocale to v), null, null, if (c.enabled) (c.updatedAt ?: now) else null, c.createdAt, c.updatedAt,
                pendingReferences = c.parentId?.let { mapOf("parent" to LegacyMapping.legacyRef("categories", it)) }.orEmpty(),
            )
        }
        return ContentPlan(types, entries, warnings, locales)
    }

    /** Lo que el editor necesita de cada campo y no cabe en su definición (mismas claves que guarda el panel). */
    private fun editorMeta(f: LegacyField): Map<String, Any?> = linkedMapOf(
        "ui" to f.type.lowercase(), "options" to f.options, "settings" to f.settings, "default" to f.defaultValue,
        "translatable" to f.translatable, "required" to f.required,
    ).filterValues { it != null }

    private fun def(name: String, f: LegacyField): FieldDefinition {
        val t = LegacyMapping.fieldType(f.type)
        // Los campos de componentes no se exigen: los datos heredados pueden tener huecos por idioma.
        return FieldDefinition(name = name, label = f.label.ifBlank { name }, type = t, localized = false, description = f.instructions)
    }

    private fun unique(base: String, used: MutableSet<String>): String {
        var n = base; var i = 2
        while (!used.add(n)) n = (base.take(60) + "_" + i++)
        return n
    }

    /** Un bloque de la zona dinámica para un idioma: valor traducible del idioma o, si no hay, el compartido. */
    private fun block(section: LegacySection, componentApi: String, locale: String, defaultLocale: String, names: Map<Long, String>): Map<String, Any?> {
        val values = valuesBySection[section.id].orEmpty()
        val fields = fieldsByGroup[section.groupId].orEmpty()
        val out = linkedMapOf<String, Any?>("__component" to componentApi)
        fun pick(f: LegacyField, row: Int): Any? {
            val candidates = values.filter { it.fieldId == f.id && it.rowIndex == row }
            val raw = if (f.translatable) candidates.firstOrNull { it.locale == locale }?.value else candidates.firstOrNull { it.locale == null }?.value
                ?: candidates.firstOrNull { it.locale == defaultLocale }?.value
            return LegacyMapping.value(raw, f.type)
        }
        for (f in fields.filter { it.parentId == null }.sortedBy { it.order }) {
            val name = names[f.id] ?: continue
            if (f.type.equals("repeater", true)) {
                val subs = fields.filter { it.parentId == f.id }.sortedBy { it.order }
                val count = subs.maxOfOrNull { s -> (values.filter { it.fieldId == s.id }.maxOfOrNull { it.rowIndex } ?: -1) + 1 } ?: 0
                if (count == 0) continue
                out[name] = (0 until count).map { row -> subs.mapNotNull { s -> pick(s, row)?.let { names.getValue(s.id) to it } }.toMap() }
            } else pick(f, 0)?.let { out[name] = it }
        }
        return out
    }
}
