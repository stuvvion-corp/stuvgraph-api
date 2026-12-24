package org.stuvvion.stuvgraph

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.port.Page
import org.stuvvion.stuvgraph.media.adapter.output.vips.VipsImageTransformer
import org.stuvvion.stuvgraph.media.application.AssetRepository
import org.stuvvion.stuvgraph.media.application.ImageTransformer
import org.stuvvion.stuvgraph.media.application.MediaService
import org.stuvvion.stuvgraph.media.application.MediaStorage
import org.stuvvion.stuvgraph.media.application.NewAsset
import org.stuvvion.stuvgraph.media.application.StoredObject
import org.stuvvion.stuvgraph.media.domain.Asset
import org.stuvvion.stuvgraph.media.domain.AssetStatus
import org.stuvvion.stuvgraph.media.domain.ImageFormat
import org.stuvvion.stuvgraph.media.domain.ImageVariant
import org.stuvvion.stuvgraph.media.domain.MediaPolicy
import org.stuvvion.stuvgraph.outbox.application.OutboxEvent
import org.stuvvion.stuvgraph.outbox.application.OutboxRepository
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException
import org.stuvvion.stuvgraph.support.MutableClock

class FakeStorage(override val configured: Boolean = true) : MediaStorage {
    val objects = mutableMapOf<String, StoredObject>()
    val deleted = mutableListOf<String>()
    override fun presignUpload(key: String, contentType: String, ttl: Duration) = URI("https://s3.example/$key?put")
    override fun presignDownload(key: String, fileName: String, contentType: String, inline: Boolean, ttl: Duration) = URI("https://s3.example/$key?get&inline=$inline")
    override suspend fun head(key: String) = objects[key]
    override suspend fun delete(key: String) { deleted += key; objects.remove(key) }
    override suspend fun put(key: String, bytes: ByteArray, contentType: String) { objects[key] = StoredObject(bytes.size.toLong(), contentType) }
    override suspend fun download(key: String, target: Path) { Files.write(target, ByteArray(objects.getValue(key).size.toInt())) }
    override suspend fun deletePrefix(prefix: String) { objects.keys.filter { it.startsWith(prefix) }.forEach { delete(it) } }
}

class FakeAssets : AssetRepository {
    val items = mutableMapOf<UUID, Asset>()
    val legacy = mutableMapOf<Long, UUID>()
    override suspend fun insert(projectId: UUID, asset: NewAsset) = Asset(asset.id, projectId, AssetStatus.PENDING, asset.fileName, asset.mimeType, asset.size,
        asset.storageKey, asset.folder, asset.title, emptyMap(), asset.createdBy, Instant.EPOCH, Instant.EPOCH).also { items[it.id] = it }
    override suspend fun find(projectId: UUID, id: UUID) = items[id]?.takeIf { it.projectId == projectId }
    override suspend fun findReadyByLegacyId(legacyId: Long): Asset? = legacy[legacyId]?.let { findReady(it) }
    override suspend fun findReady(id: UUID) = items[id]?.takeIf { it.status == AssetStatus.READY }
    override suspend fun markReady(projectId: UUID, id: UUID, size: Long) = find(projectId, id)?.copy(status = AssetStatus.READY, size = size)?.also { items[id] = it }
    override suspend fun update(projectId: UUID, id: UUID, folder: String, title: String?, alt: Map<String, String>) =
        find(projectId, id)?.copy(folder = folder, title = title, alt = alt)?.also { items[id] = it }
    override suspend fun delete(projectId: UUID, id: UUID) = (find(projectId, id) != null).also { if (it) items.remove(id) }
    override suspend fun list(projectId: UUID, folder: String?, search: String?, page: Int, size: Int): Page<Asset> {
        val all = items.values.filter { it.projectId == projectId && it.status == AssetStatus.READY && (folder == null || it.folder == folder) }
        return Page(all, all.size.toLong(), page, size)
    }
    override suspend fun folders(projectId: UUID) = items.values.filter { it.projectId == projectId }.map { it.folder }.distinct()
    override suspend fun stalePending(olderThan: Instant, limit: Int) = items.values.filter { it.status == AssetStatus.PENDING && it.createdAt < olderThan }
}

class RecordingOutbox : OutboxRepository {
    val events = mutableListOf<Pair<String, Map<String, Any?>>>()
    override suspend fun enqueue(projectId: UUID, type: String, payload: Map<String, Any?>) { events += type to payload }
    override suspend fun claim(limit: Int, lease: Duration) = emptyList<OutboxEvent>()
    override suspend fun delivered(id: UUID) = Unit
    override suspend fun failed(id: UUID, retryIn: Duration?, error: String) = Unit
}

class MediaTest {
    private val storage = FakeStorage()
    private val assets = FakeAssets()
    private val outbox = RecordingOutbox()
    private val clock = MutableClock()
    private val service = MediaService(assets, storage, outbox, clock, maxBytes = 1_000_000)
    private val editor = ProjectContext(UUID.randomUUID(), UUID.randomUUID(), "u", Abilities.forRole("EDITOR"))

    @Test fun `policy sanitizes names and folders and rejects dangerous types`() {
        assertEquals("passwd", MediaPolicy.fileName("../../etc/passwd"))
        assertEquals("mi-foto_final.jpg", MediaPolicy.fileName("C:\\fotos\\mi foto?final.jpg"))
        assertEquals("/blog/2026", MediaPolicy.folder("blog//2026/"))
        assertFailsWith<InvalidInputException> { MediaPolicy.folder("blog/../x") }
        listOf("text/html", "application/x-msdownload", "application/javascript").forEach { assertFailsWith<InvalidInputException> { MediaPolicy.checkType(it) } }
        assertEquals("image/png", MediaPolicy.checkType("IMAGE/PNG; charset=binary"))
    }

    @Test fun `two step upload verifies the real object before it is ready`() = runBlocking<Unit> {
        val t = service.startUpload(editor, "logo.png", "image/png", 2048, "marca", "Logo")
        assertEquals(AssetStatus.PENDING, t.asset.status)
        assertTrue(t.uploadUrl.toString().contains("projects/${editor.projectId}/${t.asset.id}/logo.png"))
        assertFailsWith<NotFoundException> { service.get(editor, t.asset.id) }
        assertFailsWith<InvalidInputException> { service.completeUpload(editor, t.asset.id) }

        storage.objects[t.asset.storageKey] = StoredObject(2000, "image/png")
        val ready = service.completeUpload(editor, t.asset.id)
        assertEquals(AssetStatus.READY, ready.status); assertEquals(2000, ready.size)
        assertEquals("media.uploaded", outbox.events.single().first)
        assertEquals("/marca", service.get(editor, t.asset.id).folder)
        assertTrue(service.publicDownload(t.asset.id).toString().contains("inline=true"))
    }

    @Test fun `mismatched or oversized uploads are deleted`() = runBlocking<Unit> {
        val t = service.startUpload(editor, "a.png", "image/png", 100, null, null)
        storage.objects[t.asset.storageKey] = StoredObject(100, "text/html")
        assertFailsWith<InvalidInputException> { service.completeUpload(editor, t.asset.id) }
        assertTrue(t.asset.storageKey in storage.deleted); assertTrue(assets.items.isEmpty())
        assertFailsWith<InvalidInputException> { service.startUpload(editor, "big.png", "image/png", 2_000_000, null, null) }
    }

    @Test fun `abilities, isolation, svg download and unconfigured storage`() = runBlocking<Unit> {
        val viewer = editor.copy(abilities = Abilities.forRole("VIEWER"))
        assertFailsWith<ForbiddenOperationException> { service.startUpload(viewer, "a.png", "image/png", 10, null, null) }
        val t = service.startUpload(editor, "icon.svg", "image/svg+xml", 10, null, null)
        storage.objects[t.asset.storageKey] = StoredObject(10, "image/svg+xml")
        service.completeUpload(editor, t.asset.id)
        assertTrue(service.publicDownload(t.asset.id).toString().contains("inline=false"))
        assertFailsWith<NotFoundException> { service.get(editor.copy(projectId = UUID.randomUUID()), t.asset.id) }
        service.delete(editor, t.asset.id)
        assertEquals("media.deleted", outbox.events.last().first)
        assertFailsWith<UpstreamUnavailableException> {
            MediaService(assets, FakeStorage(configured = false), outbox, clock, 10).startUpload(editor, "a.png", "image/png", 1, null, null)
        }
    }

    @Test fun `old storage urls of the PHP CMS resolve only with the right file name`() = runBlocking<Unit> {
        val t = service.startUpload(editor, "logo.png", "image/png", 10, null, null)
        assets.legacy[7] = t.asset.id
        assertFailsWith<NotFoundException> { service.publicLegacyDownload(7, "/logo.png") }
        storage.objects[t.asset.storageKey] = StoredObject(10, "image/png")
        service.completeUpload(editor, t.asset.id)
        listOf("/logo.png", "/conversions/logo-large.webp").forEach { assertTrue(service.publicLegacyDownload(7, it).toString().contains(t.asset.storageKey)) }
        listOf("/", "/otro.png", "/logo-large.webp", "/conversions/otro-large.webp").forEach { p -> assertFailsWith<NotFoundException>(p) { service.publicLegacyDownload(7, p) } }
        assertFailsWith<NotFoundException> { service.publicLegacyDownload(8, "/logo.png") }
    }

    @Test fun `stale pending uploads are purged`() = runBlocking<Unit> {
        val t = service.startUpload(editor, "a.png", "image/png", 10, null, null)
        clock.now = clock.now.plus(Duration.ofDays(2))
        assertEquals(1, service.purgeStalePending())
        assertTrue(t.asset.storageKey in storage.deleted)
    }

    @Test fun `image variants are normalized to a bounded set`() {
        fun v(mime: String = "image/jpeg", w: Int? = null, ar: String? = null, fm: String? = null, q: Int? = null, webp: Boolean = false) = ImageVariant.of(mime, w, ar, fm, q, webp)
        assertEquals(null, v())
        assertEquals("w828-q75.jpg", v(w = 700)!!.name)
        assertEquals("w2560-q85.webp", v(w = 99_999, fm = "webp", q = 100)!!.name)
        assertEquals("w1080-wide-q75.jpg", v(w = 1080, ar = "16:9")!!.name); assertEquals(608, v(w = 1080, ar = "16:9")!!.height)
        assertEquals(ImageFormat.WEBP, v(fm = "auto", webp = true)!!.format)
        assertEquals(ImageFormat.JPEG, v(fm = "auto")!!.format)
        assertEquals(ImageFormat.JPEG, v("image/webp", fm = "auto")!!.format)
        assertEquals(null, v("application/pdf", w = 100)); assertEquals(null, v("image/svg+xml", w = 100))
        listOf({ v(ar = "7:5") }, { v(fm = "exe") }, { v(w = 0) }, { v(q = 0) }).forEach { assertFailsWith<InvalidInputException> { it() } }
    }

    @Test fun `variants are generated once, fall back to the original and are deleted with the file`() = runBlocking<Unit> {
        var calls = 0; var broken = false
        val fake = object : ImageTransformer {
            override val available = true
            override suspend fun transform(source: Path, target: Path, variant: ImageVariant) {
                calls++; check(!broken) { "broken" }; check(Files.exists(source)); Files.write(target, ByteArray(7))
            }
        }
        val images = MediaService(assets, storage, outbox, clock, 1_000_000, images = fake)
        val a = images.startUpload(editor, "foto.png", "image/png", 10, null, null).asset
        storage.objects[a.storageKey] = StoredObject(10, "image/png"); images.completeUpload(editor, a.id)
        val small = { mime: String -> ImageVariant.of(mime, 300, null, "webp", null, true) }

        repeat(2) { assertTrue(images.publicImage(a.id, small).toString().contains("/variants/w384-q75.webp")) }
        assertEquals(1, calls)
        assertTrue(images.publicImage(a.id) { null }.toString().contains(a.storageKey))
        broken = true
        assertTrue(images.publicImage(a.id) { ImageVariant.of(it, 64, null, null, null, true) }.toString().contains(a.storageKey))
        broken = false
        assertEquals("image/jpeg" to 7, images.image(editor, a.id, 100).let { it.mimeType to it.bytes.size })
        assertFailsWith<InvalidInputException> { images.image(editor, a.id, 5) }

        images.delete(editor, a.id)
        assertTrue(storage.objects.isEmpty())
    }

    @Test fun `with a CDN only raster images use it, other files keep the signed URL`() = runBlocking<Unit> {
        val cdn = MediaService(assets, storage, outbox, clock, 1_000_000, cdnUrl = "https://d111.cloudfront.net/")
        suspend fun upload(name: String, type: String) = cdn.startUpload(editor, name, type, 10, null, null).asset.also {
            storage.objects[it.storageKey] = StoredObject(10, type); cdn.completeUpload(editor, it.id)
        }
        val photo = upload("foto del local.png", "image/png")
        assertEquals("https://d111.cloudfront.net/" + photo.storageKey.replace(" ", "%20"), cdn.publicDownload(photo.id).toString())
        assertTrue(cdn.publicDownload(upload("logo.svg", "image/svg+xml").id).toString().contains("inline=false"))
        assertTrue(cdn.publicDownload(upload("guia.pdf", "application/pdf").id).toString().contains("inline=true"))
    }

    @Test fun `libvips resizes, crops and converts`() = runBlocking<Unit> {
        val vips = VipsImageTransformer()
        org.junit.jupiter.api.Assumptions.assumeTrue(vips.available, "libvips-tools not installed")
        val dir = Files.createTempDirectory("vips-test")
        val source = dir.resolve("in.img")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(1200, 900, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", source.toFile())
        val jpg = dir.resolve("o.jpg"); vips.transform(source, jpg, ImageVariant(640, ImageVariant.Ratio.WIDE, ImageFormat.JPEG, 75))
        assertEquals(640 to 360, javax.imageio.ImageIO.read(jpg.toFile()).let { it.width to it.height })
        val big = dir.resolve("o.png"); vips.transform(source, big, ImageVariant(2560, null, ImageFormat.PNG, 75))
        assertEquals(1200, javax.imageio.ImageIO.read(big.toFile()).width) // nunca amplía
        val webp = dir.resolve("o.webp"); vips.transform(source, webp, ImageVariant(256, null, ImageFormat.WEBP, 75))
        assertEquals("WEBP", String(Files.readAllBytes(webp), 8, 4))
        Files.write(source, "no es una imagen".toByteArray())
        assertFailsWith<IllegalStateException> { vips.transform(source, dir.resolve("x.jpg"), ImageVariant(64, null, ImageFormat.JPEG, 75)) }
        dir.toFile().deleteRecursively()
    }
}
