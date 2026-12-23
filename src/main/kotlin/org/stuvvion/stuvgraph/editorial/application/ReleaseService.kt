package org.stuvvion.stuvgraph.editorial.application

import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.editorial.application.port.ReleaseRepository
import org.stuvvion.stuvgraph.editorial.application.port.UnitOfWork
import org.stuvvion.stuvgraph.editorial.domain.Release
import org.stuvvion.stuvgraph.editorial.domain.ReleaseAction
import org.stuvvion.stuvgraph.editorial.domain.ReleaseItem
import org.stuvvion.stuvgraph.editorial.domain.ReleaseStatus
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.StuvgraphException

/** Entrada del grupo con lo que impide publicarla, si hay algo. */
data class ReleaseEntry(val entry: Entry, val action: ReleaseAction, val problem: String?)
data class ReleaseDetail(val release: Release, val entries: List<ReleaseEntry>)

/** Publicaciones en grupo: varias entradas salen o se retiran en una sola transacción, ahora o en una fecha. */
class ReleaseService(
    private val releases: ReleaseRepository,
    private val content: ContentService,
    private val projects: ProjectRepository,
    private val approvals: ApprovalGate,
    private val unitOfWork: UnitOfWork,
    private val clock: Clock,
) {
    companion object {
        const val MAX_ITEMS = 100
        private val PENDING = setOf(ReleaseStatus.OPEN, ReleaseStatus.SCHEDULED, ReleaseStatus.FAILED)
    }

    suspend fun list(ctx: ProjectContext): List<Release> { read(ctx); return releases.list(ctx.projectId) }

    suspend fun get(ctx: ProjectContext, id: UUID): ReleaseDetail {
        read(ctx)
        val release = find(ctx, id)
        val items = releases.items(ctx.projectId, id)
        val byId = content.resolveReferences(ctx, items.map { it.entryId }).associateBy { it.id }
        val open = release.status != ReleaseStatus.PUBLISHED
        return ReleaseDetail(release, items.mapNotNull { i -> byId[i.entryId]?.let { ReleaseEntry(it, i.action, if (open) problem(it, i.action) else null) } })
    }

    suspend fun create(ctx: ProjectContext, name: String, description: String?): Release {
        ctx.require(Abilities.ENTRIES_PUBLISH)
        return releases.insert(ctx.projectId, name(name), description(description), ctx.actor)
    }

    suspend fun rename(ctx: ProjectContext, id: UUID, name: String, description: String?): Release {
        editable(ctx, id)
        return releases.update(ctx.projectId, id, name(name), description(description)) ?: throw NotFoundException("release $id")
    }

    /** Borra el grupo; las entradas no se tocan. */
    suspend fun delete(ctx: ProjectContext, id: UUID) {
        ctx.require(Abilities.ENTRIES_PUBLISH)
        if (!releases.delete(ctx.projectId, id)) throw NotFoundException("release $id")
    }

    suspend fun addEntry(ctx: ProjectContext, id: UUID, entryId: UUID, action: ReleaseAction): ReleaseDetail {
        editable(ctx, id)
        content.getEntryById(ctx, entryId)
        val items = releases.items(ctx.projectId, id)
        if (items.none { it.entryId == entryId } && items.size >= MAX_ITEMS) throw InvalidInputException("a release holds up to $MAX_ITEMS entries")
        releases.putItem(id, ReleaseItem(entryId, action))
        return get(ctx, id)
    }

    suspend fun removeEntry(ctx: ProjectContext, id: UUID, entryId: UUID): ReleaseDetail {
        editable(ctx, id)
        if (!releases.removeItem(id, entryId)) throw NotFoundException("entry $entryId")
        return get(ctx, id)
    }

    /** Publica el grupo ya, o lo programa si `at` es futuro. Si a una sola entrada le falta algo, no se publica ninguna. */
    suspend fun publish(ctx: ProjectContext, id: UUID, at: Instant?): ReleaseDetail {
        ctx.require(Abilities.ENTRIES_PUBLISH)
        checkReady(ctx, id)
        if (at != null && at.isAfter(clock.instant())) {
            if (!releases.transition(ctx.projectId, id, PENDING, ReleaseStatus.SCHEDULED, at, null, null)) throw ConflictException("release is already published")
        } else publishNow(ctx, id, PENDING)
        return get(ctx, id)
    }

    suspend fun unschedule(ctx: ProjectContext, id: UUID): ReleaseDetail {
        ctx.require(Abilities.ENTRIES_PUBLISH)
        find(ctx, id)
        if (!releases.transition(ctx.projectId, id, setOf(ReleaseStatus.SCHEDULED, ReleaseStatus.FAILED), ReleaseStatus.OPEN, null, null, null)) throw ConflictException("release is not scheduled")
        return get(ctx, id)
    }

    /** Planificador. Un grupo que no puede salir queda FAILED con el motivo, sin publicar nada de él ni frenar a los demás. */
    suspend fun publishDue(limit: Int = 20): Int {
        var done = 0
        for (r in releases.due(clock.instant(), limit)) {
            val project = projects.find(r.projectId) ?: continue
            val ctx = ProjectContext(r.projectId, project.organizationId, "scheduler", setOf("*"))
            try {
                checkReady(ctx, r.id)
                publishNow(ctx, r.id, setOf(ReleaseStatus.SCHEDULED))
                done++
            } catch (e: StuvgraphException) {
                val detail = (e as? InvalidInputException)?.errors?.values?.joinToString("; ")?.takeIf { it.isNotEmpty() } ?: e.message
                releases.transition(r.projectId, r.id, setOf(ReleaseStatus.SCHEDULED), ReleaseStatus.FAILED, r.publishAt, null, detail?.take(1000))
            }
        }
        return done
    }

    private suspend fun publishNow(ctx: ProjectContext, id: UUID, from: Set<ReleaseStatus>) {
        unitOfWork.run {
            if (!releases.transition(ctx.projectId, id, from, ReleaseStatus.PUBLISHED, null, clock.instant(), null)) throw ConflictException("release is already published")
            for (item in releases.items(ctx.projectId, id)) {
                val entry = content.getEntryById(ctx, item.entryId)
                when (item.action) {
                    ReleaseAction.PUBLISH -> if (entry.status != EntryStatus.PUBLISHED || entry.hasPendingChanges) content.publish(ctx, item.entryId, null)
                    ReleaseAction.UNPUBLISH -> if (entry.status != EntryStatus.ARCHIVED) content.changeStatus(ctx, item.entryId, EntryStatus.ARCHIVED)
                }
            }
        }
    }

    private suspend fun checkReady(ctx: ProjectContext, id: UUID) {
        val detail = get(ctx, id)
        if (detail.release.status == ReleaseStatus.PUBLISHED) throw ConflictException("release is already published")
        if (detail.entries.isEmpty()) throw InvalidInputException("release has no entries")
        val problems = detail.entries.mapNotNull { e -> e.problem?.let { e.entry.id.toString() to it } }.toMap()
        if (problems.isNotEmpty()) throw InvalidInputException("some entries are not ready", problems)
    }

    private suspend fun problem(entry: Entry, action: ReleaseAction): String? =
        if (action == ReleaseAction.UNPUBLISH) null else approvals.missingStage(entry)?.let { "needs the approval of stage \"$it\"" }

    private fun read(ctx: ProjectContext) { ctx.require(Abilities.ENTRIES_READ); ctx.require(Abilities.DRAFTS_READ) }
    private suspend fun find(ctx: ProjectContext, id: UUID) = releases.find(ctx.projectId, id) ?: throw NotFoundException("release $id")
    private suspend fun editable(ctx: ProjectContext, id: UUID) {
        ctx.require(Abilities.ENTRIES_PUBLISH)
        if (find(ctx, id).status == ReleaseStatus.PUBLISHED) throw ConflictException("release is already published")
    }

    private fun name(v: String) = v.trim().also { if (it.isEmpty() || it.length > 120) throw InvalidInputException("invalid name", mapOf("name" to "1-120 characters")) }
    private fun description(v: String?) = v?.trim()?.takeIf { it.isNotEmpty() }?.also { if (it.length > 1000) throw InvalidInputException("description too long", mapOf("description" to "max 1000 characters")) }
}
