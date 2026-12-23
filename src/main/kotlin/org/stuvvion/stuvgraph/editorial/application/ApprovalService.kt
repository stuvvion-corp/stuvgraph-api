package org.stuvvion.stuvgraph.editorial.application

import java.util.UUID
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.port.PublishGate
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.editorial.application.port.WorkflowRepository
import org.stuvvion.stuvgraph.editorial.domain.ApprovalProgress
import org.stuvvion.stuvgraph.editorial.domain.Decision
import org.stuvvion.stuvgraph.editorial.domain.Workflow
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

/** Aplica las etapas del proyecto a cualquier vía de publicación: panel, clave API, GraphQL, MCP y publicaciones en grupo. */
class ApprovalGate(private val workflows: WorkflowRepository) : PublishGate {
    override suspend fun requiresApproval(projectId: UUID) = workflows.find(projectId).active

    override suspend fun check(entry: Entry) {
        val missing = missingStage(entry) ?: return
        throw ConflictException("entry needs the approval of stage \"$missing\" before it can be published")
    }

    suspend fun missingStage(entry: Entry): String? {
        val workflow = workflows.find(entry.projectId)
        if (!workflow.active) return null
        val progress = ApprovalProgress(workflow, entry, workflows.decisions(entry.projectId, entry.id))
        return if (progress.canPublish) null else progress.nextStage?.name
    }
}

class ApprovalService(private val workflows: WorkflowRepository, private val content: ContentService) {

    suspend fun workflow(ctx: ProjectContext): Workflow {
        ctx.require(Abilities.ENTRIES_READ)
        return workflows.find(ctx.projectId)
    }

    /** Solo OWNER/ADMIN: quien decide las etapas decide quién puede publicar. */
    suspend fun saveWorkflow(ctx: ProjectContext, workflow: Workflow): Workflow {
        if (ctx.role !in setOf("OWNER", "ADMIN")) throw ForbiddenOperationException("only an administrator can change the approval stages")
        return workflow.validated().also { workflows.save(ctx.projectId, it, ctx.actor) }
    }

    suspend fun progress(ctx: ProjectContext, entryId: UUID): ApprovalProgress {
        ctx.require(Abilities.DRAFTS_READ)
        return progressOf(content.getEntryById(ctx, entryId))
    }

    /** Por qué la persona no puede decidir la etapa actual; null si puede. */
    fun blockedReason(ctx: ProjectContext, p: ApprovalProgress): String? {
        val stage = p.nextStage
        return when {
            !p.underReview -> "entry is not in review"
            stage == null -> "every stage is already approved"
            ctx.role == null -> "approvals need a person, not an API key"
            !stage.role.allows(ctx.role) -> "stage \"${stage.name}\" needs role ${stage.role}"
            !p.workflow.selfApproval && p.entry.updatedBy == ctx.actor -> "someone else has to approve your changes"
            else -> null
        }
    }

    /** Decide la etapa actual. Rechazar devuelve la entrada a borrador; los cambios pendientes sobre lo publicado se conservan. */
    suspend fun decide(ctx: ProjectContext, entryId: UUID, version: Int, decision: Decision, note: String?, actorName: String?): ApprovalProgress {
        ctx.require(Abilities.ENTRIES_UPDATE)
        val p = progress(ctx, entryId)
        if (p.entry.version != version) throw ConflictException("entry changed since you opened it; review the current version")
        blockedReason(ctx, p)?.let { reason ->
            throw if (!p.underReview || p.nextStage == null) ConflictException(reason) else ForbiddenOperationException(reason)
        }
        val text = note?.trim()?.takeIf { it.isNotEmpty() }
        if (text != null && text.length > 2000) throw InvalidInputException("note too long", mapOf("note" to "max 2000 characters"))
        if (decision == Decision.REJECTED && text == null) throw InvalidInputException("explain what has to change", mapOf("note" to "required"))
        workflows.record(ctx.projectId, entryId, version, p.nextStage!!.key, decision, text, ctx.actor, actorName)
        if (decision == Decision.REJECTED && p.entry.status == EntryStatus.IN_REVIEW) content.changeStatus(ctx, entryId, EntryStatus.DRAFT)
        return progress(ctx, entryId)
    }

    private suspend fun progressOf(entry: Entry): ApprovalProgress {
        val workflow = workflows.find(entry.projectId)
        return ApprovalProgress(workflow, entry, if (workflow.active) workflows.decisions(entry.projectId, entry.id) else emptyList())
    }
}
