package org.stuvvion.stuvgraph.ai.adapter.input.web

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.ai.application.AiBatchService
import org.stuvvion.stuvgraph.ai.application.JobDetail
import org.stuvvion.stuvgraph.ai.application.StartJobCommand
import org.stuvvion.stuvgraph.ai.application.TextChange
import org.stuvvion.stuvgraph.ai.domain.AiJob
import org.stuvvion.stuvgraph.ai.domain.ItemStatus
import org.stuvvion.stuvgraph.ai.domain.JobKind
import org.stuvvion.stuvgraph.content.adapter.input.web.Document

data class StartJobRequest(val kind: JobKind, @field:NotBlank @field:Size(max = 64) val contentType: String, @field:Size(max = 10) val locale: String? = null, val onlyMissing: Boolean = true)
/** Sin `entryIds`: todas las propuestas listas. */
data class JobSelection(val entryIds: Set<UUID>? = null, val pending: Boolean = true)

data class JobView(
    val id: UUID, val kind: JobKind, val contentType: String, val locale: String, val running: Boolean, val paused: String?, val createdAt: Instant,
    val total: Int, val pending: Int, val ready: Int, val applied: Int, val discarded: Int, val failed: Int, val entries: List<JobEntryView>? = null,
)
data class JobEntryView(val id: UUID, val title: String?, val entryStatus: String, val status: ItemStatus, val error: String?, val changes: List<TextChange>)

/** Trabajos de IA en segundo plano. Las propuestas no tocan el contenido hasta que se aplican. */
@RestController
@RequestMapping("/api/v1/ai/jobs")
class AiJobController(private val batch: AiBatchService) {

    @GetMapping
    suspend fun list(auth: Authentication) = Document(batch.list(auth.projectContext()).map { view(it) })

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun start(auth: Authentication, @Valid @RequestBody body: StartJobRequest) =
        Document(view(batch.start(auth.projectContext(), StartJobCommand(body.kind, body.contentType, body.locale, body.onlyMissing))))

    @GetMapping("/{id}")
    suspend fun get(auth: Authentication, @PathVariable id: UUID) = Document(view(batch.get(auth.projectContext(), id)))

    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun delete(auth: Authentication, @PathVariable id: UUID) = batch.delete(auth.projectContext(), id)

    @PostMapping("/{id}/apply")
    suspend fun apply(auth: Authentication, @PathVariable id: UUID, @RequestBody(required = false) body: JobSelection?) =
        Document(view(batch.apply(auth.projectContext(), id, body?.entryIds, body?.pending ?: true)))

    @PostMapping("/{id}/discard")
    suspend fun discard(auth: Authentication, @PathVariable id: UUID, @RequestBody(required = false) body: JobSelection?) =
        Document(view(batch.discard(auth.projectContext(), id, body?.entryIds)))

    @PostMapping("/{id}/retry")
    suspend fun retry(auth: Authentication, @PathVariable id: UUID) = Document(view(batch.retry(auth.projectContext(), id)))

    private fun view(j: AiJob, entries: List<JobEntryView>? = null) = JobView(
        j.id, j.kind, j.contentType, j.locale, j.running, j.paused, j.createdAt, j.total,
        j.count(ItemStatus.PENDING), j.count(ItemStatus.READY), j.count(ItemStatus.APPLIED), j.count(ItemStatus.DISCARDED), j.count(ItemStatus.FAILED), entries,
    )

    private fun view(d: JobDetail) = view(d.job, d.entries.map { (item, entry, changes) ->
        val values = entry.data[d.defaultLocale].orEmpty()
        JobEntryView(entry.id, (values["title"] ?: values["name"])?.toString(), entry.status.name, item.status, item.error, changes)
    })
}
