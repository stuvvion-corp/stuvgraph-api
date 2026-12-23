package org.stuvvion.stuvgraph.ai

import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.ai.application.AiBatchService
import org.stuvvion.stuvgraph.ai.application.AiService
import org.stuvvion.stuvgraph.ai.application.StartJobCommand
import org.stuvvion.stuvgraph.ai.application.port.AiJobRepository
import org.stuvvion.stuvgraph.ai.application.port.StreamChunk
import org.stuvvion.stuvgraph.ai.application.port.TextModel
import org.stuvvion.stuvgraph.ai.domain.AiJob
import org.stuvvion.stuvgraph.ai.domain.AiJobItem
import org.stuvvion.stuvgraph.ai.domain.ItemStatus
import org.stuvvion.stuvgraph.ai.domain.JobKind
import org.stuvvion.stuvgraph.ai.domain.Proposal
import org.stuvvion.stuvgraph.ai.domain.TextChunks
import org.stuvvion.stuvgraph.ai.domain.TextRequest
import org.stuvvion.stuvgraph.ai.domain.TextResult
import org.stuvvion.stuvgraph.ai.domain.Usage
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.content.domain.FieldValidation
import org.stuvvion.stuvgraph.entitlements.api.OrgEntitlements
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.support.FakeLedger
import org.stuvvion.stuvgraph.support.FixedGate
import org.stuvvion.stuvgraph.support.ScriptedModel
import org.stuvvion.stuvgraph.support.World
import tools.jackson.core.type.TypeReference

class AiBatchTest {
    /** Traduce anteponiendo «EN »; para SEO devuelve siempre lo mismo. */
    private class EchoTranslator : TextModel {
        var fail = false
        val requests = mutableListOf<TextRequest>()
        override val modelId = "echo"
        override suspend fun complete(request: TextRequest): TextResult {
            requests += request
            if (fail) error("bedrock down")
            val input = request.user.removePrefix("<input>\n").removeSuffix("\n</input>")
            val out = if ("traducir" in request.system) JsonCodec.mapper.writeValueAsString(JsonCodec.read(input, object : TypeReference<Map<String, String>>() {}).mapValues { "EN ${it.value}" })
                else """{"title":"Título SEO","description":"Descripción SEO","slug":"x","keywords":[]}"""
            return TextResult(out, Usage(10, 10), modelId)
        }
        override fun stream(request: TextRequest): Flow<StreamChunk> = emptyFlow()
    }

    private class FakeJobs(val w: World) : AiJobRepository {
        class Row(val project: UUID, val kind: JobKind, val type: String, val locale: String, val actor: String, var paused: String? = null, val items: MutableMap<UUID, AiJobItem>)
        val rows = linkedMapOf<UUID, Row>()
        private fun job(id: UUID, r: Row) = AiJob(id, r.project, r.kind, r.type, r.locale, r.paused, r.actor, w.clock.now, r.items.values.groupingBy { it.status }.eachCount())
        override suspend fun create(projectId: UUID, kind: JobKind, contentType: String, locale: String, actor: String, entryIds: List<UUID>) = UUID.randomUUID().also { id ->
            rows[id] = Row(projectId, kind, contentType, locale, actor, items = entryIds.associateWith { AiJobItem(id, it, ItemStatus.PENDING, null, null, null, 0) }.toMutableMap())
        }
        override suspend fun list(projectId: UUID) = rows.map { job(it.key, it.value) }
        override suspend fun find(projectId: UUID, id: UUID) = rows[id]?.takeIf { it.project == projectId }?.let { job(id, it) }
        override suspend fun delete(projectId: UUID, id: UUID) = rows.remove(id) != null
        override suspend fun items(jobId: UUID) = rows[jobId]!!.items.values.toList()
        override suspend fun claim(limit: Int, lease: Duration) = rows.filterValues { it.paused == null }.flatMap { (id, r) ->
            r.items.values.filter { it.status == ItemStatus.PENDING }.map { i -> job(id, r) to i.copy(attempts = i.attempts + 1).also { r.items[i.entryId] = it } }
        }.take(limit)
        private fun edit(j: UUID, e: UUID, f: (AiJobItem) -> AiJobItem) { rows[j]!!.items.computeIfPresent(e) { _, i -> f(i) } }
        override suspend fun setItem(jobId: UUID, entryId: UUID, status: ItemStatus, version: Int?, proposal: Proposal?, error: String?) =
            edit(jobId, entryId) { it.copy(status = status, version = version ?: it.version, proposal = proposal ?: it.proposal, error = error) }
        override suspend fun postpone(jobId: UUID, entryId: UUID, delay: Duration, error: String?) = edit(jobId, entryId) { it.copy(error = error) }
        override suspend fun pause(jobId: UUID, reason: String?) { rows[jobId]!!.paused = reason }
        override suspend fun requeueFailed(jobId: UUID): Int { rows[jobId]!!.items.replaceAll { _, i -> if (i.status == ItemStatus.FAILED) i.copy(status = ItemStatus.PENDING, attempts = 0) else i }; return 0 }
    }

    private val w = World()
    private val model = EchoTranslator()
    private val gate = FixedGate()
    private val jobs = FakeJobs(w)
    private val batch = AiBatchService(jobs, AiService(model, FakeLedger(), gate, w.content, w.clock), w.content, w.projects)

    private suspend fun setup() {
        w.content.createType(w.ctx(), CreateTypeCommand("faqItem", "Pregunta", kind = ContentKind.COMPONENT, fields = listOf(FieldDefinition("question", type = FieldType.TEXT), FieldDefinition("link", type = FieldType.TEXT)),
            meta = mapOf("fields" to mapOf("link" to mapOf("ui" to "url")))))
        w.content.createType(w.ctx(), CreateTypeCommand("faq", "FAQ", kind = ContentKind.COMPONENT, fields = listOf(FieldDefinition("heading", type = FieldType.TEXT), FieldDefinition("items", type = FieldType.COMPONENT, component = "faqItem", repeatable = true))))
        w.content.createType(w.ctx(), CreateTypeCommand("page", "Página", fields = listOf(
            FieldDefinition("title", type = FieldType.TEXT, required = true, localized = true, validation = FieldValidation(maxLength = 40)), FieldDefinition("code", type = FieldType.TEXT),
            FieldDefinition("sections", type = FieldType.DYNAMIC_ZONE, localized = true, components = listOf("faq")),
        )))
    }
    private val sections = listOf(mapOf("__component" to "faq", "heading" to "Dudas", "items" to listOf(mapOf("question" to "¿Cuánto cuesta?", "link" to "https://example.test"))))
    private suspend fun page(title: String): Entry = w.content.createEntry(w.ctx(), "page", SaveEntryCommand(null, null, mapOf("title" to title, "code" to "A-1", "sections" to sections), null))

    @Test fun `translating a type proposes every text, and only approved proposals reach the entries`() = runTest {
        setup()
        val a = page("Hola"); val b = page("Adiós"); val done = page("Ya traducida")
        w.content.updateEntry(w.ctx(), "page", done.id, SaveEntryCommand(null, "en", mapOf("title" to "Done"), null))
        w.content.publish(w.ctx(), a.id, null)

        assertFailsWith<InvalidInputException> { batch.start(w.ctx(), StartJobCommand(JobKind.TRANSLATE, "page", "es")) }
        assertFailsWith<ForbiddenOperationException> { batch.start(w.ctx(Abilities.AI_USE, Abilities.ENTRIES_READ), StartJobCommand(JobKind.TRANSLATE, "page", "en")) }
        val job = batch.start(w.ctx(), StartJobCommand(JobKind.TRANSLATE, "page", "en")).job
        assertEquals(2, job.total)
        batch.processNext(10)
        val detail = batch.get(w.ctx(), job.id)
        assertEquals(2, detail.job.count(ItemStatus.READY))
        assertEquals(listOf("title", "sections.0.heading", "sections.0.items.0.question"), detail.entries.first().changes.map { it.path })
        assertEquals("EN Dudas", detail.entries.first().changes[1].after)
        assertTrue(w.entries.items[a.id]!!.data["en"].isNullOrEmpty())

        batch.discard(w.ctx(), job.id, setOf(b.id))
        val applied = batch.apply(w.ctx(), job.id, null, pending = true).job
        assertEquals(1 to 1, applied.count(ItemStatus.APPLIED) to applied.count(ItemStatus.DISCARDED))
        val saved = w.entries.items[a.id]!!
        assertEquals("EN Hola", saved.data["en"]!!["title"])
        assertEquals("https://example.test", (((saved.data["en"]!!["sections"] as List<*>)[0] as Map<*, *>)["items"] as List<*>).let { (it[0] as Map<*, *>)["link"] })
        assertTrue(saved.hasPendingChanges && "code" !in saved.data["en"]!!)
        assertTrue(w.entries.items[b.id]!!.data["en"].isNullOrEmpty())
    }

    @Test fun `a proposal made for an older version is not applied`() = runTest {
        setup()
        val a = page("Hola")
        val job = batch.start(w.ctx(), StartJobCommand(JobKind.SEO, "page", null)).job
        batch.processNext()
        w.content.updateEntry(w.ctx(), "page", a.id, SaveEntryCommand(null, null, mapOf("title" to "Otro"), null))
        val item = batch.apply(w.ctx(), job.id, null, false).entries.single().item
        assertEquals(ItemStatus.FAILED, item.status)
        batch.retry(w.ctx(), job.id); batch.processNext()
        batch.apply(w.ctx(), job.id, null, false)
        assertEquals(mapOf<String, Any?>("title" to "Título SEO", "description" to "Descripción SEO"), w.entries.items[a.id]!!.seo)
        assertFailsWith<InvalidInputException> { batch.start(w.ctx(), StartJobCommand(JobKind.SEO, "page", null)) } // ya no falta nada
    }

    @Test fun `running out of quota pauses the job, provider errors retry and then fail`() = runTest {
        setup(); page("Hola")
        val job = batch.start(w.ctx(), StartJobCommand(JobKind.SEO, "page", null)).job
        model.fail = true
        repeat(3) { batch.processNext() }
        assertEquals(ItemStatus.FAILED, jobs.items(job.id).single().status)
        batch.retry(w.ctx(), job.id)
        gate.value = OrgEntitlements(true, setOf("ai"), null, null, 0)
        batch.processNext()
        val paused = batch.get(w.ctx(), job.id).job
        assertTrue("quota" in paused.paused!! && !paused.running && paused.count(ItemStatus.PENDING) == 1)
        assertEquals(0, batch.processNext())
    }

    @Test fun `long html is split between blocks and joins back unchanged`() {
        val html = (1..40).joinToString("") { "<h2>Título $it</h2><ul><li><p>${"texto ".repeat(20)}</p></li></ul><p>a<br>b</p>" }
        val parts = TextChunks.split(html)
        assertEquals(html, parts.joinToString(""))
        assertTrue(parts.size > 1 && parts.all { p -> p.length <= TextChunks.SIZE && p.split("<ul>").size == p.split("</ul>").size })
    }

    @Test fun `a page is generated with the project blocks and only what fits its schema`() = runTest {
        setup()
        val scripted = ScriptedModel("""{"title":"Una landing con un título demasiado largo para el campo","code":"X","otro":1,"sections":[
            {"__component":"faq","heading":"Dudas","color":"red","items":[{"question":"¿Precio?","link":"https://inventado.test"},{"link":"x"}]},
            {"__component":"noExiste","heading":"x"},{"__component":"faq"}]}""")
        val values = AiService(scripted, FakeLedger(), gate, w.content, w.clock).generateEntry(w.ctx(), "page", "Una landing", "es", null).result
        assertEquals("Una landing con un título demasiado", values["title"])
        assertEquals(listOf(mapOf("__component" to "faq", "heading" to "Dudas", "items" to listOf(mapOf("question" to "¿Precio?")))), values["sections"])
        assertTrue("faq" in scripted.requests.single().system && "link" !in scripted.requests.single().system)
        w.content.createEntry(w.ctx(), "page", SaveEntryCommand(null, null, values, null))
    }
}
