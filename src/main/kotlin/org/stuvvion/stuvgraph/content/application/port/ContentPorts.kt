package org.stuvvion.stuvgraph.content.application.port

import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.EntryVersion
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.LocalizedData

interface ContentTypeRepository {
    suspend fun list(projectId: UUID): List<ContentType>
    suspend fun findByApiId(projectId: UUID, apiId: String): ContentType?
    suspend fun findById(projectId: UUID, id: UUID): ContentType?
    suspend fun insert(projectId: UUID, apiId: String, name: String, description: String?, kind: ContentKind, fields: List<FieldDefinition>, meta: Map<String, Any?> = emptyMap(), sortOrder: Int = 0): ContentType
    suspend fun updateFields(projectId: UUID, id: UUID, name: String, description: String?, fields: List<FieldDefinition>): ContentType
    suspend fun updateSettings(projectId: UUID, id: UUID, meta: Map<String, Any?>, active: Boolean, sortOrder: Int, publicRead: Boolean): ContentType
    /** Borra el tipo (sus entradas ya deben estar borradas). */
    suspend fun delete(projectId: UUID, id: UUID): Boolean
    /** Entradas vivas (no borradas) del tipo. */
    suspend fun countEntries(projectId: UUID, id: UUID): Long
}

data class EntryQuery(
    val contentTypeId: UUID,
    val statuses: Set<EntryStatus>?,
    val slug: String?,
    val search: String?,
    val sort: String = "-updatedAt",
    val page: Int = 1,
    val size: Int = 25,
    /** Entrada en vista previa: entra en el resultado aunque su estado no esté en [statuses]. */
    val alsoEntryId: UUID? = null,
    /** El lector solo ve lo publicado: el texto se busca en la versión publicada, no en los cambios pendientes. */
    val liveOnly: Boolean = false,
)

data class Page<T>(val items: List<T>, val total: Long, val page: Int, val size: Int)

data class NewEntry(
    val contentTypeId: UUID,
    val slug: String?,
    val status: EntryStatus,
    val data: LocalizedData,
    val seo: Map<String, Any?>?,
    val actor: String,
)

interface EntryRepository {
    suspend fun find(projectId: UUID, id: UUID): Entry?
    suspend fun findBySlug(projectId: UUID, contentTypeId: UUID, slug: String): Entry?
    suspend fun search(projectId: UUID, query: EntryQuery): Page<Entry>
    suspend fun findMany(projectId: UUID, ids: Collection<UUID>): List<Entry>
    suspend fun insert(projectId: UUID, entry: NewEntry): Entry
    /** Optimista: falla (null) si `expectedVersion` ya no es la actual. */
    suspend fun update(projectId: UUID, id: UUID, expectedVersion: Int, slug: String?, status: EntryStatus, data: LocalizedData, seo: Map<String, Any?>?, publishAt: Instant?, publishedAt: Instant?, actor: String, liveVersion: Int? = null): Entry?
    suspend fun softDelete(projectId: UUID, id: UUID): Boolean
    suspend fun snapshot(entry: Entry)
    suspend fun versions(projectId: UUID, id: UUID): List<EntryVersion>
    suspend fun version(projectId: UUID, id: UUID, version: Int): EntryVersion?
    suspend fun replaceReferences(projectId: UUID, entryId: UUID, refs: Map<String, List<UUID>>)
    /** Comprueba que todos los ids existen en el proyecto y pertenecen a alguno de los tipos dados. */
    suspend fun countExisting(projectId: UUID, ids: Collection<UUID>, contentTypeIds: Collection<UUID>): Int
    /** Versiones concretas (entrada → número de versión), para servir lo publicado mientras hay cambios pendientes. */
    suspend fun versionsOf(projectId: UUID, wanted: Map<UUID, Int>): Map<UUID, EntryVersion>
    /** Entradas con `publish_at` vencido: programadas, o publicadas con cambios programados (todos los proyectos). */
    suspend fun dueScheduled(now: Instant, limit: Int): List<Entry>
}

/** Eventos de dominio que salen por el outbox (embeddings, webhooks). */
interface ContentEvents {
    suspend fun entryChanged(entry: Entry, event: String)
}

/** Regla previa a publicar (etapas de aprobación). La implementa el módulo editorial. */
interface PublishGate {
    /** El proyecto exige aprobación: editar lo publicado deja los cambios pendientes en vez de salir al momento. */
    suspend fun requiresApproval(projectId: UUID): Boolean
    /** Falla si a la versión actual de la entrada le falta alguna aprobación. */
    suspend fun check(entry: Entry)

    object Open : PublishGate {
        override suspend fun requiresApproval(projectId: UUID) = false
        override suspend fun check(entry: Entry) = Unit
    }
}

/** Límite del plan (Management) para el número de entradas y tipos. */
interface ContentLimits {
    suspend fun checkCanCreateEntry(projectId: UUID, organizationId: UUID)
    suspend fun checkCanCreateType(projectId: UUID, organizationId: UUID)
}
