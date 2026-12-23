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
    suspend fun update(projectId: UUID, id: UUID, expectedVersion: Int, slug: String?, status: EntryStatus, data: LocalizedData, seo: Map<String, Any?>?, publishAt: Instant?, publishedAt: Instant?, actor: String): Entry?
    suspend fun softDelete(projectId: UUID, id: UUID): Boolean
    suspend fun snapshot(entry: Entry)
    suspend fun versions(projectId: UUID, id: UUID): List<EntryVersion>
    suspend fun version(projectId: UUID, id: UUID, version: Int): EntryVersion?
    suspend fun replaceReferences(projectId: UUID, entryId: UUID, refs: Map<String, List<UUID>>)
    /** Comprueba que todos los ids existen en el proyecto y pertenecen a alguno de los tipos dados. */
    suspend fun countExisting(projectId: UUID, ids: Collection<UUID>, contentTypeIds: Collection<UUID>): Int
    /** Entradas SCHEDULED con `publish_at` vencido (todas los proyectos; el planificador las publica). */
    suspend fun dueScheduled(now: Instant, limit: Int): List<Entry>
}

/** Eventos de dominio que salen por el outbox (embeddings, webhooks). */
interface ContentEvents {
    suspend fun entryChanged(entry: Entry, event: String)
}

/** Límite del plan (Management) para el número de entradas y tipos. */
interface ContentLimits {
    suspend fun checkCanCreateEntry(projectId: UUID, organizationId: UUID)
    suspend fun checkCanCreateType(projectId: UUID, organizationId: UUID)
}
