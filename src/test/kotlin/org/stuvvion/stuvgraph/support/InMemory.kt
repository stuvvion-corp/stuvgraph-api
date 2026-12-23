package org.stuvvion.stuvgraph.support

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.stuvvion.stuvgraph.access.application.ProjectRef
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.ai.application.port.AiLedger
import org.stuvvion.stuvgraph.ai.application.port.LedgerItem
import org.stuvvion.stuvgraph.ai.application.port.StreamChunk
import org.stuvvion.stuvgraph.ai.application.port.TextModel
import org.stuvvion.stuvgraph.ai.domain.AiOperation
import org.stuvvion.stuvgraph.ai.domain.TextRequest
import org.stuvvion.stuvgraph.ai.domain.TextResult
import org.stuvvion.stuvgraph.ai.domain.Usage
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.port.ContentEvents
import org.stuvvion.stuvgraph.content.application.port.ContentLimits
import org.stuvvion.stuvgraph.content.application.port.ContentTypeRepository
import org.stuvvion.stuvgraph.content.application.port.EntryQuery
import org.stuvvion.stuvgraph.content.application.port.EntryRepository
import org.stuvvion.stuvgraph.content.application.port.NewEntry
import org.stuvvion.stuvgraph.content.application.port.Page
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.ContentType
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.EntryVersion
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.LocalizedData
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.stuvvion.stuvgraph.entitlements.api.OrgEntitlements
import org.stuvvion.stuvgraph.webhooks.application.WebhookLimits
import org.stuvvion.stuvgraph.workspace.application.WorkspaceLimits

class MutableClock(var now: Instant = Instant.parse("2026-12-12T10:00:00Z")) : Clock() {
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
    override fun instant() = now
}

class FakeProjects : ProjectRepository {
    val items = mutableMapOf<UUID, ProjectRef>()
    fun add(org: UUID = UUID.randomUUID(), locales: List<String> = listOf("es", "en")) =
        ProjectRef(UUID.randomUUID(), org, "es", locales).also { items[it.id] = it }
    override suspend fun find(id: UUID) = items[id]
    override suspend fun firstOfOrganization(organizationId: UUID) = items.values.firstOrNull { it.organizationId == organizationId }
}

class FakeTypes(private val clock: Clock) : ContentTypeRepository {
    val items = mutableListOf<ContentType>()
    override suspend fun list(projectId: UUID) = items.filter { it.projectId == projectId }
    override suspend fun findByApiId(projectId: UUID, apiId: String) = items.firstOrNull { it.projectId == projectId && it.apiId == apiId }
    override suspend fun findById(projectId: UUID, id: UUID) = items.firstOrNull { it.projectId == projectId && it.id == id }
    override suspend fun insert(projectId: UUID, apiId: String, name: String, description: String?, kind: ContentKind, fields: List<FieldDefinition>, meta: Map<String, Any?>, sortOrder: Int) =
        ContentType(UUID.randomUUID(), projectId, apiId, name, description, kind, fields, true, clock.instant(), clock.instant(), meta, sortOrder).also { items += it }
    override suspend fun updateSettings(projectId: UUID, id: UUID, meta: Map<String, Any?>, active: Boolean, sortOrder: Int, publicRead: Boolean): ContentType {
        val i = items.indexOfFirst { it.id == id && it.projectId == projectId }
        return items[i].copy(meta = meta, active = active, sortOrder = sortOrder, publicRead = publicRead).also { items[i] = it }
    }
    override suspend fun delete(projectId: UUID, id: UUID) = items.removeIf { it.id == id && it.projectId == projectId }
    var entryCounter: (UUID) -> Long = { 0L }
    override suspend fun countEntries(projectId: UUID, id: UUID) = entryCounter(id)
    override suspend fun updateFields(projectId: UUID, id: UUID, name: String, description: String?, fields: List<FieldDefinition>): ContentType {
        val i = items.indexOfFirst { it.id == id && it.projectId == projectId }
        return items[i].copy(name = name, description = description, fields = fields).also { items[i] = it }
    }
}

class FakeEntries(private val clock: Clock, private val types: FakeTypes) : EntryRepository {
    val items = mutableMapOf<UUID, Entry>()
    val deleted = mutableSetOf<UUID>()
    val history = mutableMapOf<UUID, MutableList<EntryVersion>>()
    val refs = mutableMapOf<UUID, Map<String, List<UUID>>>()

    private fun live(projectId: UUID) = items.values.filter { it.projectId == projectId && it.id !in deleted }
    override suspend fun find(projectId: UUID, id: UUID) = live(projectId).firstOrNull { it.id == id }
    override suspend fun findBySlug(projectId: UUID, contentTypeId: UUID, slug: String) = live(projectId).firstOrNull { it.contentTypeId == contentTypeId && it.slug == slug }
    override suspend fun findMany(projectId: UUID, ids: Collection<UUID>) = live(projectId).filter { it.id in ids }
    override suspend fun search(projectId: UUID, query: EntryQuery): Page<Entry> {
        val all = live(projectId).filter { it.contentTypeId == query.contentTypeId && (query.statuses == null || it.status in query.statuses || it.id == query.alsoEntryId) && (query.slug == null || it.slug == query.slug) }
        return Page(all.drop((query.page - 1) * query.size).take(query.size), all.size.toLong(), query.page, query.size)
    }
    override suspend fun insert(projectId: UUID, entry: NewEntry): Entry {
        val type = types.items.first { it.id == entry.contentTypeId }
        val e = Entry(UUID.randomUUID(), projectId, entry.contentTypeId, type.apiId, entry.slug, entry.status, entry.data, entry.seo, 1, null, null, entry.actor, entry.actor, clock.instant(), clock.instant())
        items[e.id] = e; return e
    }
    override suspend fun update(projectId: UUID, id: UUID, expectedVersion: Int, slug: String?, status: EntryStatus, data: LocalizedData, seo: Map<String, Any?>?, publishAt: Instant?, publishedAt: Instant?, actor: String, liveVersion: Int?): Entry? {
        val cur = find(projectId, id) ?: return null
        if (cur.version != expectedVersion) return null
        val e = cur.copy(slug = slug, status = status, data = data, seo = seo, publishAt = publishAt, publishedAt = publishedAt, updatedBy = actor, version = cur.version + 1, updatedAt = clock.instant(), liveVersion = liveVersion)
        items[id] = e; return e
    }
    override suspend fun softDelete(projectId: UUID, id: UUID) = (find(projectId, id) != null).also { if (it) deleted += id }
    override suspend fun snapshot(entry: Entry) { if (history[entry.id]?.any { it.version == entry.version } != true) history.getOrPut(entry.id) { mutableListOf() } += EntryVersion(entry.version, entry.status, entry.data, entry.seo, entry.updatedBy, clock.instant()) }
    override suspend fun versions(projectId: UUID, id: UUID) = history[id].orEmpty().sortedByDescending { it.version }
    override suspend fun version(projectId: UUID, id: UUID, version: Int) = history[id]?.firstOrNull { it.version == version }
    override suspend fun versionsOf(projectId: UUID, wanted: Map<UUID, Int>) = wanted.mapNotNull { (id, v) -> version(projectId, id, v)?.let { id to it } }.toMap()
    override suspend fun replaceReferences(projectId: UUID, entryId: UUID, refs: Map<String, List<UUID>>) { this.refs[entryId] = refs }
    override suspend fun countExisting(projectId: UUID, ids: Collection<UUID>, contentTypeIds: Collection<UUID>) = live(projectId).count { it.id in ids && it.contentTypeId in contentTypeIds }
    override suspend fun dueScheduled(now: Instant, limit: Int) = items.values.filter { it.id !in deleted && (it.status == EntryStatus.SCHEDULED || it.hasPendingChanges) && it.publishAt?.isAfter(now) == false }.take(limit)
}

class RecordingEvents : ContentEvents {
    val events = mutableListOf<Pair<UUID, String>>()
    override suspend fun entryChanged(entry: Entry, event: String) { events += entry.id to event }
}

object NoLimits : ContentLimits, WorkspaceLimits, WebhookLimits {
    override suspend fun checkCanCreateEntry(projectId: UUID, organizationId: UUID) = Unit
    override suspend fun checkCanCreateType(projectId: UUID, organizationId: UUID) = Unit
    override suspend fun checkCanCreateProject(organizationId: UUID) = Unit
    override suspend fun checkCanCreateApiKey(organizationId: UUID) = Unit
    override suspend fun checkLocales(organizationId: UUID, count: Int) = Unit
    override suspend fun checkCanCreateWebhook(organizationId: UUID) = Unit
}

class FixedGate(var value: OrgEntitlements = OrgEntitlements.UNLIMITED) : EntitlementsGate {
    override suspend fun forOrganization(organizationId: UUID) = value
}

class FakeLedger : AiLedger {
    data class Rec(val org: UUID, val op: AiOperation, val usage: Usage, val status: String)
    val records = mutableListOf<Rec>()
    override suspend fun tokensUsedSince(organizationId: UUID, since: Instant) = records.filter { it.org == organizationId && it.status == "SUCCEEDED" }.sumOf { it.usage.total.toLong() }
    override suspend fun record(projectId: UUID, organizationId: UUID, actor: String, op: AiOperation, model: String, usage: Usage, status: String): UUID { records += Rec(organizationId, op, usage, status); return UUID.randomUUID() }
    override suspend fun unreported(limit: Int) = emptyList<LedgerItem>()
    override suspend fun markReported(id: UUID) = Unit
    override suspend fun callsSince(organizationId: UUID, op: AiOperation, since: Instant) = records.count { it.org == organizationId && it.op == op && it.status == "SUCCEEDED" }.toLong()
    var credits = 0L
    var mode = "BLOCK"
    override suspend fun creditBalance(organizationId: UUID) = credits
    override suspend fun addCredit(organizationId: UUID, tokens: Long, kind: String, note: String?, actor: String) { credits += tokens }
    override suspend fun overageMode(organizationId: UUID) = mode
    override suspend fun setOverageMode(organizationId: UUID, mode: String) { this.mode = mode }
}

class ScriptedModel(var reply: String = "ok", var fail: Boolean = false, var usage: Usage = Usage(100, 50)) : TextModel {
    override val modelId = "test-model"
    val requests = mutableListOf<TextRequest>()
    override suspend fun complete(request: TextRequest): TextResult {
        requests += request
        if (fail) error("bedrock down")
        return TextResult(reply, usage, modelId)
    }
    override fun stream(request: TextRequest): Flow<StreamChunk> = flowOf(StreamChunk(reply), StreamChunk("", Usage(10, 5)))
}

/** Escenario completo en memoria para probar casos de uso sin base de datos. */
class World {
    val clock = MutableClock()
    val projects = FakeProjects()
    val types = FakeTypes(clock)
    val entries = FakeEntries(clock, types)
    val events = RecordingEvents()
    val content = ContentService(types, entries, projects, events, NoLimits, clock)
    val project = projects.add()

    fun ctx(vararg abilities: String, project: ProjectRef = this.project, readOnly: Boolean = false) =
        ProjectContext(project.id, project.organizationId, "test", abilities.toSet().ifEmpty { setOf("*") }, readOnly)
}
