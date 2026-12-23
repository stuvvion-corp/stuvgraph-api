package org.stuvvion.stuvgraph.editorial.adapter.input.web

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.ProjectAuthentication
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.content.adapter.input.web.Document
import org.stuvvion.stuvgraph.editorial.application.ApprovalService
import org.stuvvion.stuvgraph.editorial.application.CommentService
import org.stuvvion.stuvgraph.editorial.application.ReleaseDetail
import org.stuvvion.stuvgraph.editorial.application.ReleaseService
import org.stuvvion.stuvgraph.editorial.domain.ApprovalProgress
import org.stuvvion.stuvgraph.editorial.domain.Approval
import org.stuvvion.stuvgraph.editorial.domain.ApprovalStage
import org.stuvvion.stuvgraph.editorial.domain.ApproverRole
import org.stuvvion.stuvgraph.editorial.domain.Comment
import org.stuvvion.stuvgraph.editorial.domain.Decision
import org.stuvvion.stuvgraph.editorial.domain.Release
import org.stuvvion.stuvgraph.editorial.domain.ReleaseAction
import org.stuvvion.stuvgraph.editorial.domain.Workflow

data class StageRequest(val key: String, val name: String, val role: ApproverRole = ApproverRole.EDITOR)
data class WorkflowRequest(@field:Size(max = 20) val stages: List<StageRequest> = emptyList(), val selfApproval: Boolean = true)
data class DecisionRequest(val decision: Decision, val version: Int, @field:Size(max = 2000) val note: String? = null)
data class ReleaseRequest(@field:NotBlank @field:Size(max = 120) val name: String, @field:Size(max = 1000) val description: String? = null)
data class ReleaseEntryRequest(val entryId: UUID, val action: ReleaseAction = ReleaseAction.PUBLISH)
data class ReleasePublishRequest(val at: Instant? = null)
data class CommentRequest(@field:NotBlank @field:Size(max = 4000) val body: String, @field:Size(max = 120) val field: String? = null, val parentId: UUID? = null)
data class CommentUpdateRequest(@field:Size(max = 4000) val body: String? = null, val resolved: Boolean? = null)

data class ApprovalView(val decision: Decision, val by: String?, val note: String?, val at: Instant)
data class StageView(val key: String, val name: String, val role: ApproverRole, val approval: ApprovalView?)
data class ProgressView(
    val active: Boolean, val underReview: Boolean, val canPublish: Boolean, val version: Int, val stages: List<StageView>,
    val currentStage: String?, val canDecide: Boolean, val blockedReason: String?, val lastRejection: ApprovalView?,
)
data class ReleaseView(
    val id: UUID, val name: String, val description: String?, val status: String, val publishAt: Instant?, val publishedAt: Instant?,
    val error: String?, val createdAt: Instant, val entryCount: Int, val entries: List<ReleaseEntryView>? = null,
)
data class ReleaseEntryView(val id: UUID, val contentType: String, val title: String?, val slug: String?, val status: String, val pendingChanges: Boolean, val action: ReleaseAction, val problem: String?)
data class CommentView(
    val id: UUID, val parentId: UUID?, val field: String?, val author: String, val mine: Boolean, val body: String,
    val resolved: Boolean, val createdAt: Instant, val edited: Boolean,
)

/** Trabajo editorial: etapas de aprobación, publicaciones en grupo y comentarios. */
@RestController
@RequestMapping("/api/v1")
class EditorialController(
    private val approvals: ApprovalService,
    private val releases: ReleaseService,
    private val comments: CommentService,
    private val projects: ProjectRepository,
) {
    private fun name(auth: Authentication) = (auth as? ProjectAuthentication)?.user?.let { it.name?.takeIf(String::isNotBlank) ?: it.email }

    // ---- Etapas de aprobación
    @GetMapping("/workflow")
    suspend fun workflow(auth: Authentication) = Document(approvals.workflow(auth.projectContext()))

    @PutMapping("/workflow")
    suspend fun saveWorkflow(auth: Authentication, @Valid @RequestBody body: WorkflowRequest) =
        Document(approvals.saveWorkflow(auth.projectContext(), Workflow(body.stages.map { ApprovalStage(it.key, it.name, it.role) }, body.selfApproval)))

    @GetMapping("/entries/{type}/{id}/approvals")
    suspend fun progress(auth: Authentication, @PathVariable id: UUID) = Document(view(auth, approvals.progress(auth.projectContext(), id)))

    /** Aprueba o rechaza la etapa actual de la versión indicada. */
    @PostMapping("/entries/{type}/{id}/approvals")
    suspend fun decide(auth: Authentication, @PathVariable id: UUID, @Valid @RequestBody body: DecisionRequest) =
        Document(view(auth, approvals.decide(auth.projectContext(), id, body.version, body.decision, body.note, name(auth))))

    // ---- Publicaciones en grupo
    @GetMapping("/releases")
    suspend fun releases(auth: Authentication) = Document(releases.list(auth.projectContext()).map { view(it) })

    @PostMapping("/releases") @ResponseStatus(HttpStatus.CREATED)
    suspend fun createRelease(auth: Authentication, @Valid @RequestBody body: ReleaseRequest) = Document(view(releases.create(auth.projectContext(), body.name, body.description)))

    @GetMapping("/releases/{id}")
    suspend fun release(auth: Authentication, @PathVariable id: UUID) = Document(view(auth, releases.get(auth.projectContext(), id)))

    @PatchMapping("/releases/{id}")
    suspend fun updateRelease(auth: Authentication, @PathVariable id: UUID, @Valid @RequestBody body: ReleaseRequest) =
        Document(view(releases.rename(auth.projectContext(), id, body.name, body.description)))

    @DeleteMapping("/releases/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteRelease(auth: Authentication, @PathVariable id: UUID) = releases.delete(auth.projectContext(), id)

    @PostMapping("/releases/{id}/entries")
    suspend fun addToRelease(auth: Authentication, @PathVariable id: UUID, @RequestBody body: ReleaseEntryRequest) =
        Document(view(auth, releases.addEntry(auth.projectContext(), id, body.entryId, body.action)))

    @DeleteMapping("/releases/{id}/entries/{entryId}")
    suspend fun removeFromRelease(auth: Authentication, @PathVariable id: UUID, @PathVariable entryId: UUID) =
        Document(view(auth, releases.removeEntry(auth.projectContext(), id, entryId)))

    /** Publica todo el grupo ya, o en una fecha (`at` futuro). */
    @PostMapping("/releases/{id}/publish")
    suspend fun publishRelease(auth: Authentication, @PathVariable id: UUID, @RequestBody(required = false) body: ReleasePublishRequest?) =
        Document(view(auth, releases.publish(auth.projectContext(), id, body?.at)))

    @PostMapping("/releases/{id}/unschedule")
    suspend fun unscheduleRelease(auth: Authentication, @PathVariable id: UUID) = Document(view(auth, releases.unschedule(auth.projectContext(), id)))

    // ---- Comentarios
    @GetMapping("/entries/{type}/{id}/comments")
    suspend fun comments(auth: Authentication, @PathVariable id: UUID) = Document(comments.list(auth.projectContext(), id).map { view(auth, it) })

    @PostMapping("/entries/{type}/{id}/comments") @ResponseStatus(HttpStatus.CREATED)
    suspend fun comment(auth: Authentication, @PathVariable id: UUID, @Valid @RequestBody body: CommentRequest) =
        Document(view(auth, comments.add(auth.projectContext(), id, body.parentId, body.field, body.body, name(auth))))

    @PatchMapping("/comments/{id}")
    suspend fun updateComment(auth: Authentication, @PathVariable id: UUID, @Valid @RequestBody body: CommentUpdateRequest): Document<CommentView?> {
        val ctx = auth.projectContext()
        val edited = body.body?.let { comments.edit(ctx, id, it) }
        val resolved = body.resolved?.let { comments.resolve(ctx, id, it) }
        return Document((resolved ?: edited)?.let { view(auth, it) })
    }

    @DeleteMapping("/comments/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteComment(auth: Authentication, @PathVariable id: UUID) = comments.delete(auth.projectContext(), id)

    // ---- Vistas
    private fun view(a: Approval) = ApprovalView(a.decision, a.actorName, a.note, a.createdAt)

    private fun view(auth: Authentication, p: ApprovalProgress): ProgressView {
        val blocked = approvals.blockedReason(auth.projectContext(), p)
        return ProgressView(
            p.workflow.active, p.underReview, p.canPublish, p.entry.version,
            p.workflow.stages.map { s -> StageView(s.key, s.name, s.role, p.approvalOf(s)?.let(::view)) },
            p.nextStage?.key.takeIf { p.underReview }, blocked == null, blocked.takeIf { p.underReview }, p.lastRejection?.let(::view),
        )
    }

    private fun view(r: Release, entries: List<ReleaseEntryView>? = null) =
        ReleaseView(r.id, r.name, r.description, r.status.name, r.publishAt, r.publishedAt, r.error, r.createdAt, r.itemCount, entries)

    private suspend fun view(auth: Authentication, d: ReleaseDetail): ReleaseView {
        val locale = projects.find(auth.projectContext().projectId)?.defaultLocale.orEmpty()
        return view(d.release, d.entries.map { (e, action, problem) ->
            val values = e.valuesFor(locale, locale)
            ReleaseEntryView(e.id, e.contentTypeApiId, (values["title"] ?: values["name"])?.toString(), e.slug, e.status.name, e.hasPendingChanges, action, problem)
        })
    }

    private fun view(auth: Authentication, c: Comment) =
        CommentView(c.id, c.parentId, c.field, c.authorName ?: "API", c.author == auth.projectContext().actor, c.body, c.resolvedAt != null, c.createdAt, c.updatedAt.isAfter(c.createdAt))
}
