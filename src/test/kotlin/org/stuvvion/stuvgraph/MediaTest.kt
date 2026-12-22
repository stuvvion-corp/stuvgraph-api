package org.stuvvion.stuvgraph

import java.net.URI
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
import org.stuvvion.stuvgraph.media.application.AssetRepository
import org.stuvvion.stuvgraph.media.application.MediaService
import org.stuvvion.stuvgraph.media.application.MediaStorage
import org.stuvvion.stuvgraph.media.application.NewAsset
import org.stuvvion.stuvgraph.media.application.StoredObject
import org.stuvvion.stuvgraph.media.domain.Asset
import org.stuvvion.stuvgraph.media.domain.AssetStatus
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
}
