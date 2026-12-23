package org.stuvvion.stuvgraph.content.application

import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.access.application.ProjectRef
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.port.ContentEvents
import org.stuvvion.stuvgraph.content.application.port.ContentLimits
import org.stuvvion.stuvgraph.content.application.port.ContentTypeRepository
import org.stuvvion.stuvgraph.content.application.port.EntryQuery
import org.stuvvion.stuvgraph.content.application.port.EntryRepository
import org.stuvvion.stuvgraph.content.application.port.NewEntry
import org.stuvvion.stuvgraph.content.application.port.Page
import org.stuvvion.stuvgraph.content.application.port.PublishGate
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.BaseStructure
import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.JsonSize
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.EntryVersion
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.content.domain.LocalizedData
import org.stuvvion.stuvgraph.content.domain.SchemaValidator
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

data class CreateTypeCommand(
    val apiId: String, val name: String, val description: String? = null, val kind: ContentKind = ContentKind.COLLECTION,
    val fields: List<FieldDefinition> = emptyList(), val meta: Map<String, Any?> = emptyMap(), val sortOrder: Int = 0,
)
data class TypeSettingsCommand(val meta: Map<String, Any?>?, val active: Boolean?, val sortOrder: Int?, val publicRead: Boolean? = null)
data class SaveEntryCommand(val slug: String?, val locale: String?, val values: Map<String, Any?>, val seo: Map<String, Any?>?, val expectedVersion: Int? = null,
    /** Sobre contenido publicado: guarda los cambios sin sacarlos; los lectores siguen viendo la versión publicada. */
    val pending: Boolean = false)
data class ListEntriesCommand(val status: EntryStatus?, val slug: String?, val search: String?, val sort: String?, val page: Int, val size: Int)

/**
 * Casos de uso de contenido. REST y GraphQL llaman SOLO a esta clase: misma validación, autorización y visibilidad
 * en ambas APIs (decisión D-4 del CMS original).
 */
class ContentService(
    private val types: ContentTypeRepository,
    private val entries: EntryRepository,
    private val projects: ProjectRepository,
    private val events: ContentEvents,
    private val limits: ContentLimits,
    private val clock: Clock,
    private val gate: PublishGate = PublishGate.Open,
) {
    companion object { const val MAX_PAGE_SIZE = 100 }

    // ------------------------------------------------------------------ Tipos de contenido

    suspend fun listTypes(ctx: ProjectContext): List<ContentType> {
        if (!ctx.can(Abilities.TYPES_READ)) ctx.require(Abilities.ENTRIES_READ)
        return types.list(ctx.projectId)
    }

    suspend fun getType(ctx: ProjectContext, apiId: String): ContentType {
        if (!ctx.can(Abilities.TYPES_READ)) ctx.require(Abilities.ENTRIES_READ)
        return types.findByApiId(ctx.projectId, apiId) ?: throw NotFoundException("content type $apiId")
    }

    suspend fun createType(ctx: ProjectContext, cmd: CreateTypeCommand): ContentType {
        ctx.require(Abilities.TYPES_WRITE)
        if (!ContentType.API_ID.matches(cmd.apiId)) throw InvalidInputException("invalid apiId", mapOf("apiId" to "must match ${ContentType.API_ID.pattern}"))
        if (types.findByApiId(ctx.projectId, cmd.apiId) != null) throw ConflictException("content type ${cmd.apiId} already exists")
        checkDefinitions(ctx.projectId, cmd.fields, selfApiId = cmd.apiId, selfKind = cmd.kind)
        limits.checkCanCreateType(ctx.projectId, ctx.organizationId)
        checkMeta(cmd.meta)
        return types.insert(ctx.projectId, cmd.apiId, cmd.name, cmd.description, cmd.kind, cmd.fields, cmd.meta, cmd.sortOrder)
    }

    suspend fun updateType(ctx: ProjectContext, apiId: String, name: String, description: String?, fields: List<FieldDefinition>, settings: TypeSettingsCommand? = null): ContentType {
        ctx.require(Abilities.TYPES_WRITE)
        val type = types.findByApiId(ctx.projectId, apiId) ?: throw NotFoundException("content type $apiId")
        checkDefinitions(ctx.projectId, fields, selfApiId = apiId, selfKind = type.kind)
        val updated = types.updateFields(ctx.projectId, type.id, name, description, fields)
        if (settings == null || settings == TypeSettingsCommand(null, null, null)) return updated
        if (settings.publicRead == true && type.kind == ContentKind.COMPONENT) throw InvalidInputException("a component cannot be public", mapOf("publicRead" to "not allowed"))
        settings.meta?.let(::checkMeta)
        return types.updateSettings(ctx.projectId, type.id, settings.meta ?: type.meta, settings.active ?: type.active, settings.sortOrder ?: type.sortOrder, settings.publicRead ?: type.publicRead)
    }

    /**
     * Borra un tipo. Se niega si tiene entradas o si otro tipo lo usa (componente en una zona dinámica o
     * referencia): primero hay que quitarlo de esos campos, como hacía el CMS al borrar un grupo de campos en uso.
     */
    suspend fun deleteType(ctx: ProjectContext, apiId: String) {
        ctx.require(Abilities.TYPES_WRITE)
        val type = types.findByApiId(ctx.projectId, apiId) ?: throw NotFoundException("content type $apiId")
        if (apiId in BaseStructure.API_IDS) throw ConflictException("$apiId is part of the base structure and cannot be deleted")
        val n = types.countEntries(ctx.projectId, type.id)
        if (n > 0) throw ConflictException("content type $apiId has $n entries; delete them first")
        val users = types.list(ctx.projectId).filter { t ->
            t.id != type.id && t.fields.any { f -> f.component == apiId || apiId in f.components.orEmpty() || apiId in f.references.orEmpty() }
        }
        if (users.isNotEmpty()) throw ConflictException("content type $apiId is used by ${users.joinToString { it.apiId }}")
        types.delete(ctx.projectId, type.id)
    }

    /**
     * Estructura base del panel (posts, páginas, legales y categorías, la misma del CMS anterior). Idempotente:
     * crea solo lo que falta, así los proyectos nuevos y los existentes quedan iguales.
     */
    suspend fun bootstrap(ctx: ProjectContext): List<ContentType> {
        ctx.require(Abilities.TYPES_WRITE)
        val existing = types.list(ctx.projectId).map { it.apiId }.toSet()
        BaseStructure.TYPES.filter { it.apiId !in existing }.forEach { t ->
            types.insert(ctx.projectId, t.apiId, t.name, t.description, t.kind, t.fields, t.meta, t.sortOrder)
        }
        return types.list(ctx.projectId)
    }

    private fun checkMeta(meta: Map<String, Any?>) {
        if (JsonSize.of(meta) > 64_000) throw InvalidInputException("meta too large", mapOf("meta" to "max 64 KB"))
    }

    private suspend fun checkDefinitions(projectId: UUID, fields: List<FieldDefinition>, selfApiId: String, selfKind: ContentKind) {
        val all = types.list(projectId)
        val components = all.filter { it.kind == ContentKind.COMPONENT }.map { it.apiId }.toSet() - selfApiId
        val targets = all.filter { it.kind != ContentKind.COMPONENT }.map { it.apiId }.toSet() + (if (selfKind != ContentKind.COMPONENT) setOf(selfApiId) else emptySet())
        val errors = SchemaValidator.validateDefinitions(fields, components, targets)
        if (errors.isNotEmpty()) throw InvalidInputException("invalid field definitions", errors)
    }

    // ------------------------------------------------------------------ Entradas

    suspend fun listEntries(ctx: ProjectContext, typeApiId: String, cmd: ListEntriesCommand): Page<Entry> {
        ctx.require(Abilities.ENTRIES_READ)
        val type = entryType(ctx, typeApiId)
        val visible = visibleStatuses(ctx)
        val statuses = when {
            cmd.status == null -> visible
            visible == null || cmd.status in visible -> setOf(cmd.status)
            else -> return Page(emptyList(), 0, cmd.page, cmd.size)
        }
        val size = cmd.size.coerceIn(1, MAX_PAGE_SIZE)
        val page = entries.search(ctx.projectId, EntryQuery(type.id, statuses, cmd.slug, cmd.search?.take(200), cmd.sort ?: "-updatedAt", cmd.page.coerceAtLeast(1), size,
            ctx.previewEntryId.takeIf { statuses != null && EntryStatus.PUBLISHED in statuses }, liveOnly = !ctx.canReadDrafts))
        return page.copy(items = asSeenBy(ctx, page.items))
    }

    suspend fun getEntry(ctx: ProjectContext, typeApiId: String, idOrSlug: String): Entry {
        ctx.require(Abilities.ENTRIES_READ)
        val type = entryType(ctx, typeApiId)
        val id = runCatching { UUID.fromString(idOrSlug) }.getOrNull()
        val entry = (if (id != null) entries.find(ctx.projectId, id) else entries.findBySlug(ctx.projectId, type.id, idOrSlug))
            ?.takeIf { it.contentTypeId == type.id }
        return entry?.let { visible(ctx, listOf(it)).firstOrNull() } ?: throw NotFoundException("entry $idOrSlug")
    }

    /** Lectura sin credencial: solo tipos con `publicRead` y solo lo publicado. Un tipo privado responde igual que uno que no existe. */
    suspend fun listPublic(project: ProjectRef, typeApiId: String, cmd: ListEntriesCommand): Page<Entry> =
        listEntries(publicContext(project, typeApiId), typeApiId, cmd)

    suspend fun getPublic(project: ProjectRef, typeApiId: String, idOrSlug: String): Entry =
        getEntry(publicContext(project, typeApiId), typeApiId, idOrSlug)

    private suspend fun publicContext(project: ProjectRef, typeApiId: String): ProjectContext {
        if (types.findByApiId(project.id, typeApiId)?.takeIf { it.publicRead && it.active } == null) throw NotFoundException("content type $typeApiId")
        return ProjectContext(project.id, project.organizationId, "public", setOf(Abilities.ENTRIES_READ), readOnly = true)
    }

    /** Lectura por id sin tipo (GraphQL `entry(id)`, referencias, IA). */
    suspend fun getEntryById(ctx: ProjectContext, id: UUID): Entry {
        ctx.require(Abilities.ENTRIES_READ)
        return entries.find(ctx.projectId, id)?.let { visible(ctx, listOf(it)).firstOrNull() } ?: throw NotFoundException("entry $id")
    }

    /** Entradas referenciadas que el llamante puede ver, en el orden pedido. */
    suspend fun resolveReferences(ctx: ProjectContext, ids: List<UUID>): List<Entry> {
        if (ids.isEmpty()) return emptyList()
        val found = visible(ctx, entries.findMany(ctx.projectId, ids)).associateBy { it.id }
        return ids.mapNotNull { found[it] }
    }

    suspend fun createEntry(ctx: ProjectContext, typeApiId: String, cmd: SaveEntryCommand): Entry {
        ctx.require(Abilities.ENTRIES_CREATE)
        val type = entryType(ctx, typeApiId)
        val project = projects.find(ctx.projectId) ?: throw NotFoundException("project")
        val locale = locale(cmd.locale, project.defaultLocale, project.locales)
        if (locale != project.defaultLocale) throw InvalidInputException("create the entry in the default locale ${project.defaultLocale} first")
        if (type.kind == ContentKind.SINGLE && entries.search(ctx.projectId, EntryQuery(type.id, null, null, null, size = 1)).total > 0) {
            throw ConflictException("single type ${type.apiId} already has its entry")
        }
        val data = mapOf(locale to cmd.values)
        validate(ctx.projectId, type, data, project.defaultLocale)
        checkSlug(ctx.projectId, type, cmd.slug, null)
        limits.checkCanCreateEntry(ctx.projectId, ctx.organizationId)
        val entry = entries.insert(ctx.projectId, NewEntry(type.id, cmd.slug, EntryStatus.DRAFT, data, cmd.seo, ctx.actor))
        entries.replaceReferences(ctx.projectId, entry.id, SchemaValidator.references(type.fields, cmd.values))
        entries.snapshot(entry)
        events.entryChanged(entry, "entry.created")
        return entry
    }

    /**
     * Guarda los valores de UN idioma (los demás idiomas no se tocan). Cada guardado crea una versión.
     * Si la entrada está publicada y el guardado es `pending` (o el proyecto exige aprobación), la versión publicada
     * sigue siendo la que ven los lectores hasta que se publiquen los cambios.
     */
    suspend fun updateEntry(ctx: ProjectContext, typeApiId: String, id: UUID, cmd: SaveEntryCommand): Entry {
        ctx.require(Abilities.ENTRIES_UPDATE)
        val type = entryType(ctx, typeApiId)
        val current = entries.find(ctx.projectId, id)?.takeIf { it.contentTypeId == type.id } ?: throw NotFoundException("entry $id")
        val project = projects.find(ctx.projectId) ?: throw NotFoundException("project")
        val locale = locale(cmd.locale, project.defaultLocale, project.locales)
        val data = current.data + (locale to cmd.values)
        validate(ctx.projectId, type, data, project.defaultLocale)
        val slug = cmd.slug ?: current.slug
        checkSlug(ctx.projectId, type, slug, current.id)
        // Editar contenido publicado no lo despublica; un borrador programado vuelve a borrador para revisarlo de nuevo.
        val status = if (current.status == EntryStatus.SCHEDULED) EntryStatus.DRAFT else current.status
        val live = if (status != EntryStatus.PUBLISHED) null
            else current.liveVersion ?: current.version.takeIf { cmd.pending || gate.requiresApproval(ctx.projectId) }
        if (live != null) {
            // El slug decide la dirección pública y no forma parte de la versión: cambiarlo saldría al momento.
            if (slug != current.slug) throw InvalidInputException("publish the pending changes before changing the slug", mapOf("slug" to "cannot change while there are unpublished changes"))
            if (current.liveVersion == null) entries.snapshot(current) // las importadas pueden no tener aún su versión guardada
        }
        val updated = entries.update(ctx.projectId, id, cmd.expectedVersion ?: current.version, slug, status, data, cmd.seo ?: current.seo, null, current.publishedAt, ctx.actor, live)
            ?: throw ConflictException("entry was modified by someone else; reload and retry")
        if (locale == project.defaultLocale) entries.replaceReferences(ctx.projectId, id, SchemaValidator.references(type.fields, cmd.values))
        entries.snapshot(updated)
        events.entryChanged(updated, "entry.updated")
        return updated
    }

    /** Publica ya, o programa si `at` es futuro. */
    suspend fun publish(ctx: ProjectContext, id: UUID, at: Instant?): Entry {
        ctx.require(Abilities.ENTRIES_PUBLISH)
        val current = entries.find(ctx.projectId, id) ?: throw NotFoundException("entry $id")
        gate.check(current)
        val now = clock.instant()
        val scheduled = at != null && at.isAfter(now)
        // Programar cambios sobre algo publicado no lo retira: sigue en línea la versión publicada hasta la fecha.
        val online = scheduled && current.hasPendingChanges
        val updated = entries.update(
            ctx.projectId, id, current.version, current.slug,
            if (scheduled && !online) EntryStatus.SCHEDULED else EntryStatus.PUBLISHED,
            current.data, current.seo, if (scheduled) at else null, if (scheduled) current.publishedAt else now, ctx.actor,
            if (online) current.liveVersion else null,
        ) ?: throw ConflictException("entry was modified by someone else; reload and retry")
        entries.snapshot(updated)
        events.entryChanged(updated, if (scheduled) "entry.scheduled" else "entry.published")
        return updated
    }

    suspend fun changeStatus(ctx: ProjectContext, id: UUID, status: EntryStatus): Entry {
        val needed = if (status == EntryStatus.PUBLISHED || status == EntryStatus.SCHEDULED) Abilities.ENTRIES_PUBLISH else Abilities.ENTRIES_UPDATE
        ctx.require(needed)
        if (status == EntryStatus.PUBLISHED || status == EntryStatus.SCHEDULED) return publish(ctx, id, null)
        val current = entries.find(ctx.projectId, id) ?: throw NotFoundException("entry $id")
        // Con cambios pendientes ya se están revisando esos cambios; pasar la entrada a revisión la retiraría del sitio.
        if (status == EntryStatus.IN_REVIEW && current.hasPendingChanges) return current
        val updated = entries.update(ctx.projectId, id, current.version, current.slug, status, current.data, current.seo, null, current.publishedAt, ctx.actor)
            ?: throw ConflictException("entry was modified by someone else; reload and retry")
        entries.snapshot(updated)
        events.entryChanged(updated, if (current.status == EntryStatus.PUBLISHED || status == EntryStatus.ARCHIVED) "entry.unpublished" else "entry.updated")
        if (status == EntryStatus.IN_REVIEW) events.entryChanged(updated, "entry.review_requested")
        return updated
    }

    /** Descarta los cambios pendientes: la copia de trabajo vuelve a ser lo publicado. */
    suspend fun discardPending(ctx: ProjectContext, id: UUID): Entry {
        ctx.require(Abilities.ENTRIES_UPDATE)
        val current = entries.find(ctx.projectId, id) ?: throw NotFoundException("entry $id")
        val live = current.liveVersion?.let { entries.version(ctx.projectId, id, it) } ?: throw ConflictException("entry has no pending changes")
        val updated = entries.update(ctx.projectId, id, current.version, current.slug, EntryStatus.PUBLISHED, live.data, live.seo, null, current.publishedAt, ctx.actor)
            ?: throw ConflictException("entry was modified by someone else; reload and retry")
        val defaultLocale = projects.find(ctx.projectId)?.defaultLocale
        types.findById(ctx.projectId, updated.contentTypeId)?.let { t ->
            entries.replaceReferences(ctx.projectId, id, SchemaValidator.references(t.fields, updated.data[defaultLocale].orEmpty()))
        }
        entries.snapshot(updated)
        events.entryChanged(updated, "entry.updated")
        return updated
    }

    suspend fun versions(ctx: ProjectContext, id: UUID): List<EntryVersion> {
        ctx.require(Abilities.ENTRIES_READ); ctx.require(Abilities.DRAFTS_READ)
        entries.find(ctx.projectId, id) ?: throw NotFoundException("entry $id")
        return entries.versions(ctx.projectId, id)
    }

    /** Restaura una versión anterior como borrador nuevo (no se reescribe el historial). Si está publicada, como cambios pendientes: no se retira del sitio. */
    suspend fun restore(ctx: ProjectContext, id: UUID, version: Int): Entry {
        ctx.require(Abilities.ENTRIES_UPDATE)
        val current = entries.find(ctx.projectId, id) ?: throw NotFoundException("entry $id")
        val old = entries.version(ctx.projectId, id, version) ?: throw NotFoundException("version $version")
        val online = current.status == EntryStatus.PUBLISHED
        if (online && !current.hasPendingChanges) entries.snapshot(current)
        val updated = entries.update(ctx.projectId, id, current.version, current.slug, if (online) EntryStatus.PUBLISHED else EntryStatus.DRAFT, old.data, old.seo, null, current.publishedAt, ctx.actor,
            if (online) current.liveVersion ?: current.version else null)
            ?: throw ConflictException("entry was modified by someone else; reload and retry")
        entries.snapshot(updated)
        events.entryChanged(updated, "entry.updated")
        return updated
    }

    suspend fun delete(ctx: ProjectContext, id: UUID) {
        ctx.require(Abilities.ENTRIES_DELETE)
        val current = entries.find(ctx.projectId, id) ?: throw NotFoundException("entry $id")
        if (!entries.softDelete(ctx.projectId, id)) throw NotFoundException("entry $id")
        events.entryChanged(current, "entry.deleted")
    }

    /** Planificador: publica lo programado cuyo momento llegó. Devuelve cuántas publicó. */
    suspend fun publishDue(limit: Int = 50): Int {
        val now = clock.instant()
        var done = 0
        for (e in entries.dueScheduled(now, limit)) {
            // La aprobación se comprobó al programar, y cualquier edición posterior quita la programación.
            val updated = entries.update(e.projectId, e.id, e.version, e.slug, EntryStatus.PUBLISHED, e.data, e.seo, null, now, "scheduler") ?: continue
            entries.snapshot(updated)
            events.entryChanged(updated, "entry.published")
            done++
        }
        return done
    }

    // ------------------------------------------------------------------ Reglas internas

    /** Sin `drafts:read` solo se ve lo publicado (misma regla en REST, GraphQL, búsqueda e IA), más la entrada en vista previa. null = todos. */
    fun visibleStatuses(ctx: ProjectContext): Set<EntryStatus>? = if (ctx.canReadDrafts) null else setOf(EntryStatus.PUBLISHED)

    fun isVisible(ctx: ProjectContext, e: Entry) = e.id == ctx.previewEntryId || visibleStatuses(ctx)?.contains(e.status) ?: true

    /** Las que el lector puede ver, con el contenido que le corresponde. */
    private suspend fun visible(ctx: ProjectContext, found: List<Entry>) = asSeenBy(ctx, found.filter { isVisible(ctx, it) })

    /** Sin `drafts:read`, una entrada con cambios pendientes se entrega como está publicada. La vista previa sí muestra los cambios. */
    private suspend fun asSeenBy(ctx: ProjectContext, found: List<Entry>): List<Entry> =
        if (ctx.canReadDrafts) found else published(ctx.projectId, found) { it.id != ctx.previewEntryId }

    /** Sustituye los cambios pendientes por la versión publicada. También lo usa el índice semántico. */
    suspend fun published(projectId: UUID, found: List<Entry>, applies: (Entry) -> Boolean = { true }): List<Entry> {
        val pending = found.filter { it.liveVersion != null && applies(it) }
        if (pending.isEmpty()) return found
        val live = entries.versionsOf(projectId, pending.associate { it.id to it.liveVersion!! })
        val ids = pending.map { it.id }.toSet()
        return found.mapNotNull { e ->
            if (e.id !in ids) e
            // Sin su versión guardada no se entrega: nunca se enseñan cambios sin publicar.
            else live[e.id]?.let { v -> e.copy(data = v.data, seo = v.seo, version = v.version, publishAt = null, updatedBy = v.author, updatedAt = v.createdAt, liveVersion = null) }
        }
    }

    private suspend fun entryType(ctx: ProjectContext, apiId: String): ContentType {
        val type = types.findByApiId(ctx.projectId, apiId) ?: throw NotFoundException("content type $apiId")
        if (type.kind == ContentKind.COMPONENT) throw NotFoundException("content type $apiId")
        return type
    }

    private fun locale(requested: String?, default: String, active: List<String>): String {
        val l = requested?.takeIf { it.isNotBlank() } ?: return default
        if (l != default && l !in active) throw InvalidInputException("locale $l is not active in this project")
        return l
    }

    private suspend fun checkSlug(projectId: UUID, type: ContentType, slug: String?, selfId: UUID?) {
        if (slug == null) return
        if (!Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$").matches(slug) || slug.length > 200) throw InvalidInputException("invalid slug", mapOf("slug" to "lowercase words separated by -"))
        val other = entries.findBySlug(projectId, type.id, slug)
        if (other != null && other.id != selfId) throw ConflictException("slug $slug already used")
    }

    private suspend fun validate(projectId: UUID, type: ContentType, data: LocalizedData, defaultLocale: String) {
        val all = types.list(projectId)
        val components = all.filter { it.kind == ContentKind.COMPONENT }.associate { it.apiId to it.fields }
        val errors = linkedMapOf<String, String>()
        for ((locale, values) in data) {
            val isDefault = locale == defaultLocale
            if (!isDefault) {
                values.keys.filter { k -> type.field(k)?.localized != true }.forEach { errors["$locale.$it"] = "field is not translatable" }
            }
            val fields = if (isDefault) type.fields else type.fields.filter { it.localized }
            SchemaValidator.validateValues(fields, values, components, requireAll = isDefault).forEach { (k, v) -> errors["$locale.$k"] = v }
        }
        if (errors.isNotEmpty()) throw InvalidInputException("entry does not match its content type", errors)
        // Referencias: deben existir en este proyecto y ser de los tipos permitidos (nunca de otro proyecto).
        val defaults = data[defaultLocale].orEmpty()
        for (f in type.fields.filter { it.type == FieldType.REFERENCE }) {
            val ids = SchemaValidator.references(listOf(f), defaults)[f.name].orEmpty()
            if (ids.isEmpty()) continue
            val targetIds = all.filter { it.apiId in f.references.orEmpty() }.map { it.id }
            if (entries.countExisting(projectId, ids.toSet(), targetIds) != ids.toSet().size) {
                throw InvalidInputException("entry does not match its content type", mapOf("$defaultLocale.${f.name}" to "references unknown entries"))
            }
        }
    }
}
