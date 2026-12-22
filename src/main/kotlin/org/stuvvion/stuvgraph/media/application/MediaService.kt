package org.stuvvion.stuvgraph.media.application

import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.port.Page
import org.stuvvion.stuvgraph.media.domain.Asset
import org.stuvvion.stuvgraph.media.domain.AssetStatus
import org.stuvvion.stuvgraph.media.domain.MediaPolicy
import org.stuvvion.stuvgraph.outbox.application.OutboxRepository
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException

// ---------------------------------------------------------------- Puertos
data class StoredObject(val size: Long, val contentType: String?)

interface MediaStorage {
    val configured: Boolean
    fun presignUpload(key: String, contentType: String, ttl: Duration): URI
    fun presignDownload(key: String, fileName: String, contentType: String, inline: Boolean, ttl: Duration): URI
    suspend fun head(key: String): StoredObject?
    suspend fun delete(key: String)
    /** Subida directa desde el servidor (solo la importación del CMS PHP; los usuarios suben con URL prefirmada). */
    suspend fun put(key: String, bytes: ByteArray, contentType: String)
}

data class NewAsset(val id: UUID, val fileName: String, val mimeType: String, val size: Long, val storageKey: String, val folder: String, val title: String?, val createdBy: String)

interface AssetRepository {
    suspend fun insert(projectId: UUID, asset: NewAsset): Asset
    suspend fun find(projectId: UUID, id: UUID): Asset?
    /** Solo para la entrega pública (sin contexto de proyecto): devuelve únicamente archivos listos. */
    suspend fun findReady(id: UUID): Asset?
    /** Archivo importado del CMS Laravel por su id numérico (`/storage/{id}/…`). Null si no existe o si varios proyectos lo comparten. */
    suspend fun findReadyByLegacyId(legacyId: Long): Asset?
    suspend fun markReady(projectId: UUID, id: UUID, size: Long): Asset?
    suspend fun update(projectId: UUID, id: UUID, folder: String, title: String?, alt: Map<String, String>): Asset?
    suspend fun delete(projectId: UUID, id: UUID): Boolean
    suspend fun list(projectId: UUID, folder: String?, search: String?, page: Int, size: Int): Page<Asset>
    suspend fun folders(projectId: UUID): List<String>
    /** Subidas que nunca se confirmaron (para limpiar S3 y la BD). */
    suspend fun stalePending(olderThan: Instant, limit: Int): List<Asset>
}

// ---------------------------------------------------------------- Casos de uso
object MediaAbilities {
    const val READ = "media:read"
    const val UPLOAD = "media:upload"
    const val UPDATE = "media:update"
    const val DELETE = "media:delete"
}

data class UploadTicket(val asset: Asset, val uploadUrl: URI, val headers: Map<String, String>, val expiresAt: Instant)

class MediaService(
    private val assets: AssetRepository,
    private val storage: MediaStorage,
    private val outbox: OutboxRepository,
    private val clock: Clock,
    private val maxBytes: Long,
    private val uploadTtl: Duration = Duration.ofMinutes(10),
    private val downloadTtl: Duration = Duration.ofHours(1),
) {
    private fun requireStorage() { if (!storage.configured) throw UpstreamUnavailableException("media storage not configured") }

    /** Paso 1: reserva el archivo y devuelve una URL prefirmada para subirlo directamente a S3 (PUT, 10 min). */
    suspend fun startUpload(ctx: ProjectContext, fileName: String, mimeType: String, size: Long, folder: String?, title: String?): UploadTicket {
        ctx.require(MediaAbilities.UPLOAD); requireStorage()
        val type = MediaPolicy.checkType(mimeType)
        MediaPolicy.checkSize(size, maxBytes)
        val name = MediaPolicy.fileName(fileName)
        val id = UUID.randomUUID()
        val key = MediaPolicy.storageKey(ctx.projectId, id, name)
        val asset = assets.insert(ctx.projectId, NewAsset(id, name, type, size, key, MediaPolicy.folder(folder), title?.take(200), ctx.actor))
        return UploadTicket(asset, storage.presignUpload(key, type, uploadTtl), mapOf("Content-Type" to type), clock.instant().plus(uploadTtl))
    }

    /** Paso 2: comprueba en S3 el tamaño y tipo reales; si no cumplen, borra el objeto y rechaza. */
    suspend fun completeUpload(ctx: ProjectContext, id: UUID): Asset {
        ctx.require(MediaAbilities.UPLOAD); requireStorage()
        val a = assets.find(ctx.projectId, id) ?: throw NotFoundException("media")
        if (a.status == AssetStatus.READY) return a
        val obj = storage.head(a.storageKey) ?: throw InvalidInputException("file not uploaded yet", mapOf("file" to "upload to uploadUrl first"))
        val realType = obj.contentType?.substringBefore(';')?.trim()?.lowercase()
        if (obj.size > maxBytes || realType != a.mimeType) {
            storage.delete(a.storageKey); assets.delete(ctx.projectId, id)
            throw InvalidInputException("uploaded file rejected", mapOf("file" to if (obj.size > maxBytes) "too large" else "content type mismatch"))
        }
        val ready = assets.markReady(ctx.projectId, id, obj.size) ?: throw NotFoundException("media")
        outbox.enqueue(ctx.projectId, "media.uploaded", mapOf("id" to id.toString(), "contentType" to "media", "fileName" to a.fileName, "mimeType" to a.mimeType, "size" to obj.size))
        return ready
    }

    suspend fun get(ctx: ProjectContext, id: UUID): Asset {
        ctx.require(MediaAbilities.READ)
        return assets.find(ctx.projectId, id)?.takeIf { it.status == AssetStatus.READY } ?: throw NotFoundException("media")
    }

    suspend fun list(ctx: ProjectContext, folder: String?, search: String?, page: Int, size: Int): Page<Asset> {
        ctx.require(MediaAbilities.READ)
        return assets.list(ctx.projectId, folder?.let { MediaPolicy.folder(it) }, search?.trim()?.take(100)?.ifEmpty { null }, page.coerceAtLeast(1), size.coerceIn(1, 100))
    }

    suspend fun folders(ctx: ProjectContext): List<String> { ctx.require(MediaAbilities.READ); return assets.folders(ctx.projectId) }

    suspend fun update(ctx: ProjectContext, id: UUID, folder: String?, title: String?, alt: Map<String, String>?): Asset {
        ctx.require(MediaAbilities.UPDATE)
        val a = get(ctx, id)
        val cleanAlt = alt?.let { m -> m.filterKeys { it.matches(Regex("[a-z]{2}(-[A-Z]{2})?")) }.mapValues { it.value.take(300) } } ?: a.alt
        return assets.update(ctx.projectId, id, folder?.let { MediaPolicy.folder(it) } ?: a.folder, title?.take(200) ?: a.title, cleanAlt)
            ?: throw NotFoundException("media")
    }

    suspend fun delete(ctx: ProjectContext, id: UUID) {
        ctx.require(MediaAbilities.DELETE)
        val a = assets.find(ctx.projectId, id) ?: throw NotFoundException("media")
        if (!assets.delete(ctx.projectId, id)) throw NotFoundException("media")
        runCatching { storage.delete(a.storageKey) }
        if (a.status == AssetStatus.READY) outbox.enqueue(ctx.projectId, "media.deleted", mapOf("id" to id.toString(), "contentType" to "media", "fileName" to a.fileName))
    }

    /** URL temporal de descarga (1 h). Pública: el id es un UUID aleatorio y solo se sirven archivos listos. */
    suspend fun publicDownload(id: UUID): URI {
        requireStorage()
        return download(assets.findReady(id) ?: throw NotFoundException("media"))
    }

    /** Las URLs `/storage/{id}/{archivo}` del CMS Laravel (también las incrustadas en textos) siguen sirviendo el archivo importado. */
    suspend fun publicLegacyDownload(legacyId: Long, path: String): URI {
        requireStorage()
        // Los ids son correlativos: sin el nombre correcto se responde 404, igual que el servidor de archivos del PHP.
        return download(assets.findReadyByLegacyId(legacyId)?.takeIf { MediaPolicy.matchesLegacyPath(it.fileName, path) } ?: throw NotFoundException("media"))
    }

    private fun download(a: Asset): URI =
        storage.presignDownload(a.storageKey, a.fileName, a.mimeType, MediaPolicy.inline(a.mimeType), downloadTtl)

    /** Limpia reservas sin confirmar (más de 1 día). */
    suspend fun purgeStalePending(): Int {
        val stale = assets.stalePending(clock.instant().minus(Duration.ofDays(1)), 100)
        stale.forEach { runCatching { storage.delete(it.storageKey) }; assets.delete(it.projectId, it.id) }
        return stale.size
    }
}
