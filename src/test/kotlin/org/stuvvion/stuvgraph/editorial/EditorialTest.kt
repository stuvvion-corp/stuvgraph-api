package org.stuvvion.stuvgraph.editorial

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.editorial.application.ApprovalGate
import org.stuvvion.stuvgraph.editorial.application.ApprovalService
import org.stuvvion.stuvgraph.editorial.application.CommentService
import org.stuvvion.stuvgraph.editorial.application.ReleaseService
import org.stuvvion.stuvgraph.editorial.application.port.CommentRepository
import org.stuvvion.stuvgraph.editorial.application.port.ReleaseRepository
import org.stuvvion.stuvgraph.editorial.application.port.UnitOfWork
import org.stuvvion.stuvgraph.editorial.application.port.WorkflowRepository
import org.stuvvion.stuvgraph.editorial.domain.Approval
import org.stuvvion.stuvgraph.editorial.domain.ApprovalStage
import org.stuvvion.stuvgraph.editorial.domain.ApproverRole
import org.stuvvion.stuvgraph.editorial.domain.Comment
import org.stuvvion.stuvgraph.editorial.domain.Decision
import org.stuvvion.stuvgraph.editorial.domain.Release
import org.stuvvion.stuvgraph.editorial.domain.ReleaseAction
import org.stuvvion.stuvgraph.editorial.domain.ReleaseItem
import org.stuvvion.stuvgraph.editorial.domain.ReleaseStatus
import org.stuvvion.stuvgraph.editorial.domain.Workflow
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.support.NoLimits
import org.stuvvion.stuvgraph.support.World

class EditorialTest {
    private val post = CreateTypeCommand("post", "Post", fields = listOf(FieldDefinition("title", type = FieldType.TEXT, required = true, localized = true)))

    private class FakeWorkflows(val w: World) : WorkflowRepository {
        var workflow = Workflow()
        val approvals = mutableListOf<Pair<UUID, Approval>>()
        override suspend fun find(projectId: UUID) = workflow
        override suspend fun save(projectId: UUID, workflow: Workflow, actor: String) { this.workflow = workflow }
        override suspend fun decisions(projectId: UUID, entryId: UUID) = approvals.filter { it.first == entryId }.map { it.second }
        override suspend fun record(projectId: UUID, entryId: UUID, version: Int, stage: String, decision: Decision, note: String?, actor: String, actorName: String?) {
            w.clock.now = w.clock.now.plusSeconds(1)
            approvals += entryId to Approval(version, stage, decision, note, actor, actorName, w.clock.now)
        }
    }

    private class FakeReleases(val w: World) : ReleaseRepository {
        val rows = linkedMapOf<UUID, Release>()
        val links = mutableMapOf<UUID, MutableList<ReleaseItem>>()
        override suspend fun list(projectId: UUID) = rows.values.toList()
        override suspend fun find(projectId: UUID, id: UUID) = rows[id]?.takeIf { it.projectId == projectId }
        override suspend fun insert(projectId: UUID, name: String, description: String?, actor: String) =
            Release(UUID.randomUUID(), projectId, name, description, ReleaseStatus.OPEN, null, null, null, actor, w.clock.now, w.clock.now, 0).also { rows[it.id] = it }
        override suspend fun update(projectId: UUID, id: UUID, name: String, description: String?) = rows[id]!!.copy(name = name, description = description).also { rows[id] = it }
        override suspend fun delete(projectId: UUID, id: UUID) = rows.remove(id) != null
        override suspend fun transition(projectId: UUID, id: UUID, from: Set<ReleaseStatus>, to: ReleaseStatus, publishAt: Instant?, publishedAt: Instant?, error: String?): Boolean {
            val r = rows[id]?.takeIf { it.status in from } ?: return false
            rows[id] = r.copy(status = to, publishAt = publishAt, publishedAt = publishedAt, error = error); return true
        }
        override suspend fun items(projectId: UUID, id: UUID): List<ReleaseItem> = links[id].orEmpty()
        override suspend fun putItem(id: UUID, item: ReleaseItem) { links.getOrPut(id) { mutableListOf() }.apply { removeIf { it.entryId == item.entryId }; add(item) } }
        override suspend fun removeItem(id: UUID, entryId: UUID) = links[id]?.removeIf { it.entryId == entryId } ?: false
        override suspend fun due(now: Instant, limit: Int) = rows.values.filter { it.status == ReleaseStatus.SCHEDULED && !it.publishAt!!.isAfter(now) }
    }

    private class FakeComments(val w: World) : CommentRepository {
        val rows = linkedMapOf<UUID, Comment>()
        override suspend fun list(projectId: UUID, entryId: UUID) = rows.values.filter { it.entryId == entryId }
        override suspend fun find(projectId: UUID, id: UUID) = rows[id]
        override suspend fun insert(projectId: UUID, entryId: UUID, parentId: UUID?, field: String?, author: String, authorName: String?, body: String) =
            Comment(UUID.randomUUID(), entryId, parentId, field, author, authorName, body, null, w.clock.now, w.clock.now).also { rows[it.id] = it }
        override suspend fun updateBody(projectId: UUID, id: UUID, body: String) = rows[id]!!.copy(body = body).also { rows[id] = it }
        override suspend fun resolve(projectId: UUID, id: UUID, resolved: Boolean, actor: String) = rows[id]!!.copy(resolvedAt = if (resolved) w.clock.now else null).also { rows[id] = it }
        override suspend fun delete(projectId: UUID, id: UUID) = rows.remove(id) != null
    }

    private object Direct : UnitOfWork { override suspend fun <T : Any> run(block: suspend () -> T) = block() }

    private inner class Newsroom {
        val w = World()
        val workflows = FakeWorkflows(w)
        val gate = ApprovalGate(workflows)
        val content = ContentService(w.types, w.entries, w.projects, w.events, NoLimits, w.clock, gate)
        val approvals = ApprovalService(workflows, content)
        val repo = FakeReleases(w)
        val releases = ReleaseService(repo, content, w.projects, gate, Direct, w.clock)
        val comments = CommentService(FakeComments(w), content)
        val reader = w.ctx(Abilities.ENTRIES_READ)

        fun person(name: String, role: String) = w.ctx().copy(actor = "user:$name", role = role, abilities = Abilities.forRole(role))
        suspend fun entry(title: String): Entry = content.createEntry(w.ctx(), "post", SaveEntryCommand(title, null, mapOf("title" to title), null))
        suspend fun save(e: Entry, title: String, pending: Boolean = false, slug: String? = null) =
            content.updateEntry(w.ctx(), "post", e.id, SaveEntryCommand(slug, null, mapOf("title" to title), null, pending = pending))
        suspend fun seenBy(ctx: org.stuvvion.stuvgraph.access.domain.ProjectContext, e: Entry) = content.getEntry(ctx, "post", e.id.toString()).data["es"]!!["title"]
    }

    private fun newsroom(block: suspend Newsroom.() -> Unit) = runTest { Newsroom().apply { content.createType(w.ctx(), post) }.block() }

    private val twoStages = Workflow(listOf(ApprovalStage("edicion", "Edición", ApproverRole.EDITOR), ApprovalStage("legal", "Legal", ApproverRole.ADMIN)))

    @Test fun `pending changes stay hidden from readers until they are published`() = newsroom {
        val e = entry("uno"); content.publish(w.ctx(), e.id, null)
        val saved = save(e, "dos", pending = true)
        assertEquals(EntryStatus.PUBLISHED, saved.status)
        assertTrue(saved.hasPendingChanges)
        save(e, "tres", pending = false) // con cambios pendientes, un guardado normal tampoco sale
        assertEquals("uno", seenBy(reader, e))
        assertEquals("uno", content.listEntries(reader, "post", ListEntriesCommand(null, null, null, null, 1, 10)).items.single().data["es"]!!["title"])
        assertEquals("tres", seenBy(w.ctx(), e))
        assertEquals("tres", seenBy(reader.copy(previewEntryId = e.id), e))
        assertFailsWith<InvalidInputException> { save(e, "tres", slug = "otra") }
        content.publish(w.ctx(), e.id, null)
        assertEquals("tres", seenBy(reader, e))
    }

    @Test fun `pending changes can be scheduled without taking the entry offline, or discarded`() = newsroom {
        val e = entry("uno"); content.publish(w.ctx(), e.id, null); save(e, "dos", pending = true)
        val s = content.publish(w.ctx(), e.id, w.clock.now.plusSeconds(60))
        assertEquals(EntryStatus.PUBLISHED, s.status)
        assertEquals("uno", seenBy(reader, e))
        w.clock.now = w.clock.now.plusSeconds(61)
        assertEquals(1, content.publishDue())
        assertEquals("dos", seenBy(reader, e))

        save(e, "tres", pending = true)
        assertEquals("dos", content.discardPending(w.ctx(), e.id).data["es"]!!["title"])
        assertFailsWith<ConflictException> { content.discardPending(w.ctx(), e.id) }
        assertEquals("uno", content.restore(w.ctx(), e.id, 1).data["es"]!!["title"]) // restaurar tampoco retira lo publicado
        assertEquals("dos", seenBy(reader, e))
    }

    @Test fun `every stage has to approve the current version, in order and with enough role`() = newsroom {
        workflows.workflow = twoStages
        val editor = person("ed", "EDITOR"); val admin = person("ad", "ADMIN")
        val e = entry("uno")
        assertFailsWith<ConflictException> { content.publish(admin, e.id, null) }
        assertFailsWith<ConflictException> { approvals.decide(editor, e.id, 1, Decision.APPROVED, null, "Ed") } // sigue en borrador
        var v = content.changeStatus(editor, e.id, EntryStatus.IN_REVIEW).version
        assertFailsWith<ForbiddenOperationException> { approvals.decide(w.ctx(), e.id, v, Decision.APPROVED, null, null) } // clave API
        assertEquals("legal", approvals.decide(editor, e.id, v, Decision.APPROVED, null, "Ed").nextStage?.key)
        assertFailsWith<ForbiddenOperationException> { approvals.decide(editor, e.id, v, Decision.APPROVED, null, "Ed") }
        v = save(e, "uno corregido").version // editar invalida lo aprobado
        assertEquals("edicion", approvals.progress(admin, e.id).nextStage?.key)
        repeat(2) { approvals.decide(admin, e.id, v, Decision.APPROVED, null, "Ad") }
        content.publish(admin, e.id, null)
        assertEquals("uno corregido", seenBy(reader, e))

        // Con etapas, editar lo publicado deja los cambios pendientes de aprobación aunque nadie lo pida.
        save(e, "sin revisar")
        assertEquals("uno corregido", seenBy(reader, e))
        assertFailsWith<ConflictException> { content.publish(admin, e.id, null) }
        assertEquals(EntryStatus.PUBLISHED, content.changeStatus(editor, e.id, EntryStatus.IN_REVIEW).status)
    }

    @Test fun `rejecting needs a reason and returns the entry to draft`() = newsroom {
        workflows.workflow = twoStages.copy(selfApproval = false)
        val editor = person("ed", "EDITOR"); val admin = person("ad", "ADMIN")
        val e = entry("uno")
        val v = content.changeStatus(editor, e.id, EntryStatus.IN_REVIEW).version
        assertFailsWith<ForbiddenOperationException> { approvals.decide(editor, e.id, v, Decision.APPROVED, null, "Ed") } // sus propios cambios
        assertFailsWith<InvalidInputException> { approvals.decide(admin, e.id, v, Decision.REJECTED, " ", "Ad") }
        val p = approvals.decide(admin, e.id, v, Decision.REJECTED, "Falta la fuente", "Ad")
        assertEquals(EntryStatus.DRAFT, p.entry.status)
        assertEquals("Falta la fuente", p.lastRejection?.note)
    }

    @Test fun `only administrators define stages`() = newsroom {
        assertFailsWith<ForbiddenOperationException> { approvals.saveWorkflow(person("ed", "EDITOR"), twoStages) }
        assertFailsWith<ForbiddenOperationException> { approvals.saveWorkflow(w.ctx(), twoStages) }
        assertFailsWith<InvalidInputException> { approvals.saveWorkflow(person("ow", "OWNER"), Workflow(twoStages.stages + twoStages.stages)) }
        assertTrue(approvals.saveWorkflow(person("ow", "OWNER"), twoStages).active)
    }

    @Test fun `a release publishes and retires together`() = newsroom {
        val a = entry("a"); val b = entry("b"); val old = entry("old"); content.publish(w.ctx(), old.id, null)
        val r = releases.create(w.ctx(), " Campaña ", null)
        assertFailsWith<InvalidInputException> { releases.publish(w.ctx(), r.id, null) } // vacía
        releases.addEntry(w.ctx(), r.id, a.id, ReleaseAction.PUBLISH); releases.addEntry(w.ctx(), r.id, b.id, ReleaseAction.PUBLISH)
        releases.addEntry(w.ctx(), r.id, old.id, ReleaseAction.UNPUBLISH)
        assertEquals(ReleaseStatus.SCHEDULED, releases.publish(w.ctx(), r.id, w.clock.now.plusSeconds(60)).release.status)
        assertEquals(0, releases.publishDue())
        w.clock.now = w.clock.now.plusSeconds(61)
        assertEquals(1, releases.publishDue())
        assertEquals(listOf(EntryStatus.PUBLISHED, EntryStatus.PUBLISHED, EntryStatus.ARCHIVED), listOf(a, b, old).map { w.entries.items[it.id]!!.status })
        assertFailsWith<ConflictException> { releases.addEntry(w.ctx(), r.id, a.id, ReleaseAction.PUBLISH) }
    }

    @Test fun `a release with one entry not approved publishes nothing`() = newsroom {
        val a = entry("a"); val b = entry("b")
        val r = releases.create(w.ctx(), "Campaña", null)
        listOf(a, b).forEach { releases.addEntry(w.ctx(), r.id, it.id, ReleaseAction.PUBLISH) }
        releases.publish(w.ctx(), r.id, w.clock.now.plusSeconds(60))
        workflows.workflow = twoStages // las etapas se activan después de programar
        w.clock.now = w.clock.now.plusSeconds(61)
        assertEquals(0, releases.publishDue())
        val failed = repo.rows[r.id]!!
        assertEquals(ReleaseStatus.FAILED, failed.status)
        assertTrue("Edición" in failed.error!!)
        assertEquals(EntryStatus.DRAFT, w.entries.items[a.id]!!.status)
        assertNull(releases.unschedule(w.ctx(), r.id).release.error)
    }

    @Test fun `comments keep one level of replies and belong to their author`() = newsroom {
        val e = entry("a"); val editor = person("ed", "EDITOR"); val other = person("ot", "EDITOR"); val admin = person("ad", "ADMIN")
        val c = comments.add(editor, e.id, null, "title", " Revisar ", "Ed")
        val reply = comments.add(other, e.id, c.id, null, "Hecho", "Ot")
        val second = comments.add(editor, e.id, reply.id, null, "Gracias", "Ed")
        assertEquals(c.id, second.parentId)
        assertEquals("title", second.field)
        assertFailsWith<ForbiddenOperationException> { comments.edit(other, c.id, "x") }
        assertFailsWith<ForbiddenOperationException> { comments.delete(other, c.id) }
        assertFailsWith<InvalidInputException> { comments.resolve(other, reply.id, true) }
        assertTrue(comments.resolve(other, c.id, true).resolvedAt != null)
        comments.delete(admin, reply.id)
        assertFailsWith<ForbiddenOperationException> { comments.list(reader, e.id) }
    }
}
