package org.stuvvion.stuvgraph.editorial.domain

import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

/** Rol mínimo que aprueba una etapa: un rol superior también puede hacerlo. */
enum class ApproverRole { EDITOR, ADMIN, OWNER;
    fun allows(role: String?): Boolean = (rank(role) ?: return false) >= ordinal

    private fun rank(role: String?) = when (role?.uppercase()) { "EDITOR", "MEMBER" -> 0; "ADMIN" -> 1; "OWNER" -> 2; else -> null }
}

data class ApprovalStage(val key: String, val name: String, val role: ApproverRole)

/** Etapas por las que pasa una entrada antes de poder publicarse, en orden. Sin etapas se publica directamente. */
data class Workflow(val stages: List<ApprovalStage> = emptyList(), val selfApproval: Boolean = true) {
    val active: Boolean get() = stages.isNotEmpty()

    fun validated(): Workflow {
        val errors = linkedMapOf<String, String>()
        if (stages.size > MAX_STAGES) errors["stages"] = "max $MAX_STAGES"
        stages.forEachIndexed { i, s ->
            if (!KEY.matches(s.key)) errors["stages.$i.key"] = "lowercase words separated by -"
            if (s.name.isBlank() || s.name.length > 60) errors["stages.$i.name"] = "1-60 characters"
        }
        if (stages.map { it.key }.toSet().size != stages.size) errors["stages"] = "keys must be unique"
        if (errors.isNotEmpty()) throw InvalidInputException("invalid workflow", errors)
        return copy(stages = stages.map { it.copy(name = it.name.trim()) })
    }

    companion object {
        const val MAX_STAGES = 5
        private val KEY = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    }
}

enum class Decision { APPROVED, REJECTED }

data class Approval(
    val version: Int, val stage: String, val decision: Decision, val note: String?,
    val actor: String, val actorName: String?, val createdAt: Instant,
)

/** En qué punto de la aprobación está la versión actual de una entrada. */
data class ApprovalProgress(val workflow: Workflow, val entry: Entry, val decisions: List<Approval>) {
    private val current = decisions.filter { it.version == entry.version && it.decision == Decision.APPROVED }.associateBy { it.stage }

    /** Hay algo que aprobar: está en revisión o tiene cambios pendientes sobre lo publicado. */
    val underReview: Boolean get() = workflow.active && entry.publishAt == null && (entry.status == EntryStatus.IN_REVIEW || entry.hasPendingChanges)
    fun approvalOf(stage: ApprovalStage): Approval? = current[stage.key]
    val nextStage: ApprovalStage? get() = workflow.stages.firstOrNull { it.key !in current }

    /**
     * Lo ya programado pasó la aprobación al programarse (editarlo quita la fecha), y volver a publicar algo publicado
     * sin cambios no saca nada nuevo.
     */
    val canPublish: Boolean get() = nextStage == null || entry.publishAt != null || (entry.status == EntryStatus.PUBLISHED && !entry.hasPendingChanges)
    val lastRejection: Approval? get() = decisions.maxByOrNull { it.createdAt }?.takeIf { it.decision == Decision.REJECTED }
}

enum class ReleaseStatus { OPEN, SCHEDULED, PUBLISHED, FAILED }
enum class ReleaseAction { PUBLISH, UNPUBLISH }

/** Grupo de entradas que salen (o se retiran) a la vez: o todas, o ninguna. */
data class Release(
    val id: UUID, val projectId: UUID, val name: String, val description: String?, val status: ReleaseStatus,
    val publishAt: Instant?, val publishedAt: Instant?, val error: String?, val createdBy: String?,
    val createdAt: Instant, val updatedAt: Instant, val itemCount: Int,
)
data class ReleaseItem(val entryId: UUID, val action: ReleaseAction)

data class Comment(
    val id: UUID, val entryId: UUID, val parentId: UUID?, val field: String?, val author: String, val authorName: String?,
    val body: String, val resolvedAt: Instant?, val createdAt: Instant, val updatedAt: Instant,
)
