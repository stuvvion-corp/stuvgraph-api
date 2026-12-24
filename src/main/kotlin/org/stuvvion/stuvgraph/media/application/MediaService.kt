package org.stuvvion.stuvgraph.media.application

import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.port.Page
import org.stuvvion.stuvgraph.media.domain.Asset
import org.stuvvion.stuvgraph.media.domain.AssetStatus
import org.stuvvion.stuvgraph.media.domain.ImageFormat
import org.stuvvion.stuvgraph.media.domain.ImageVariant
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
    suspend fun download(key: String, target: Path)
    /** Borra todo lo que cuelga de `prefix` (versiones de una imagen). */
    suspend fun deletePrefix(prefix: String)
}

/** Cambia tamaño, proporción y formato de una imagen. */
interface ImageTransformer {
    val available: Boolean
    suspend fun transform(source: Path, target: Path, variant: ImageVariant)
}

class ImageFile(val bytes: ByteArray, val mimeType: String)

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
    private val images: ImageTransformer? = null,
    /** Raíz de la CDN delante del bucket (p. ej. https://d111.cloudfront.net); vacía = URLs prefirmadas de S3. */
    private val cdnUrl: String = "",
) {
    private val log = LoggerFactory.getLogger(javaClass)
    /** Transformar consume CPU y memoria del servidor: de una en una (unos 65 MB por imagen). */
    private val transforming = Semaphore(1)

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
        runCatching { storage.delete(a.storageKey); if (a.mimeType in ImageVariant.SOURCES) storage.deletePrefix(ImageVariant.prefix(a)) }
        if (a.status == AssetStatus.READY) outbox.enqueue(ctx.projectId, "media.deleted", mapOf("id" to id.toString(), "contentType" to "media", "fileName" to a.fileName))
    }

    /** URL temporal de descarga (1 h). Pública: el id es un UUID aleatorio y solo se sirven archivos listos. */
    suspend fun publicDownload(id: UUID): URI {
        requireStorage()
        return download(assets.findReady(id) ?: throw NotFoundException("media"))
    }

    /**
     * Imagen en el tamaño y formato pedidos por URL. La primera petición la genera y la guarda en el bucket; las siguientes la reutilizan.
     * Si no se puede transformar, se entrega el original: una web nunca se queda sin imagen por esto.
     */
    suspend fun publicImage(id: UUID, variant: (mimeType: String) -> ImageVariant?): URI {
        requireStorage()
        val a = assets.findReady(id) ?: throw NotFoundException("media")
        val v = variant(a.mimeType) ?: return download(a)
        val key = variantKey(a, v) ?: return download(a)
        return cdn(key, v.format.mimeType) ?: storage.presignDownload(key, a.fileName.substringBeforeLast('.') + "." + v.format.extension, v.format.mimeType, true, downloadTtl)
    }

    /** Imagen lista para el modelo de visión: reducida a 1080 px, y nunca mayor de `maxBytes`. */
    suspend fun image(ctx: ProjectContext, id: UUID, maxBytes: Int): ImageFile {
        val a = get(ctx, id); requireStorage()
        if (a.mimeType !in ImageVariant.SOURCES) throw InvalidInputException("file is not a supported image", mapOf("mimeType" to a.mimeType))
        val v = ImageVariant(1080, null, ImageFormat.JPEG, 75)
        val key = variantKey(a, v)
        val size = if (key == null) a.size else storage.head(key)?.size ?: a.size
        if (size > maxBytes) throw InvalidInputException("image larger than $maxBytes bytes")
        return withTempFile { file ->
            storage.download(key ?: a.storageKey, file)
            ImageFile(withContext(Dispatchers.IO) { Files.readAllBytes(file) }, if (key == null) a.mimeType else v.format.mimeType)
        }
    }

    /** Clave de la versión en el bucket, creándola si hace falta. Null si no se pudo crear. */
    private suspend fun variantKey(a: Asset, v: ImageVariant): String? {
        val transformer = images?.takeIf { it.available && a.size <= MAX_TRANSFORM_BYTES } ?: return null
        val key = ImageVariant.key(a, v)
        return try {
            if (storage.head(key) == null) transforming.withPermit {
                if (storage.head(key) == null) withTempFile { source ->
                    storage.download(a.storageKey, source)
                    withTempFile(".${v.format.extension}") { target ->
                        transformer.transform(source, target, v)
                        storage.put(key, withContext(Dispatchers.IO) { Files.readAllBytes(target) }, v.format.mimeType)
                    }
                }
            }
            key
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("image variant failed asset={} variant={} cause={}: {}", a.id, v.name, e.javaClass.simpleName, e.message?.take(200))
            null
        }
    }

    private suspend fun <T> withTempFile(suffix: String = ".img", block: suspend (Path) -> T): T {
        val file = withContext(Dispatchers.IO) { Files.createTempFile("stuvgraph-", suffix).also(Files::delete) }
        try { return block(file) } finally { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { Files.deleteIfExists(file) } }
    }

    /** Las URLs `/storage/{id}/{archivo}` del CMS Laravel (también las incrustadas en textos) siguen sirviendo el archivo importado. */
    suspend fun publicLegacyDownload(legacyId: Long, path: String): URI {
        requireStorage()
        // Los ids son correlativos: sin el nombre correcto se responde 404, igual que el servidor de archivos del PHP.
        return download(assets.findReadyByLegacyId(legacyId)?.takeIf { MediaPolicy.matchesLegacyPath(it.fileName, path) } ?: throw NotFoundException("media"))
    }

    /** Solo imágenes de mapa de bits: lo demás necesita el `Content-Disposition` que pone la URL prefirmada (un SVG no debe abrirse en el navegador). */
    private fun cdn(key: String, mimeType: String): URI? =
        if (cdnUrl.isBlank() || !mimeType.startsWith("image/") || !MediaPolicy.inline(mimeType)) null
        else URI.create(cdnUrl.trimEnd('/') + "/" + key.split('/').joinToString("/") { URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20") })

    private fun download(a: Asset): URI = cdn(a.storageKey, a.mimeType) ?:
        storage.presignDownload(a.storageKey, a.fileName, a.mimeType, MediaPolicy.inline(a.mimeType), downloadTtl)

    /** Limpia reservas sin confirmar (más de 1 día). */
    suspend fun purgeStalePending(): Int {
        val stale = assets.stalePending(clock.instant().minus(Duration.ofDays(1)), 100)
        stale.forEach { runCatching { storage.delete(it.storageKey) }; assets.delete(it.projectId, it.id) }
        return stale.size
    }

    private companion object {
        /** Por encima se entrega el original (evita agotar la memoria del contenedor). */
        const val MAX_TRANSFORM_BYTES = 30L * 1024 * 1024
    }
}
