package org.stuvvion.stuvgraph.experiments.adapter.input.web

import jakarta.validation.Valid
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.content.adapter.input.web.Document
import org.stuvvion.stuvgraph.experiments.application.ExperimentDetail
import org.stuvvion.stuvgraph.experiments.application.ExperimentService
import org.stuvvion.stuvgraph.experiments.domain.ExperimentDraft
import org.stuvvion.stuvgraph.experiments.domain.ExperimentStatus
import org.stuvvion.stuvgraph.experiments.domain.Goal
import org.stuvvion.stuvgraph.experiments.domain.Variant
import org.stuvvion.stuvgraph.experiments.domain.VariantResult
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

data class ExperimentRequest(val entryId: UUID? = null, val name: String = "", @field:Size(max = 10) val variants: List<Variant> = emptyList(), val goal: Goal)
data class StopRequest(@field:Size(max = 40) val winner: String? = null)

data class ExperimentEntryView(val id: UUID, val contentType: String, val title: String?, val slug: String?, val status: String)
data class ExperimentView(
    val id: UUID, val name: String, val status: ExperimentStatus, val entry: ExperimentEntryView?, val variants: List<Variant>, val goal: Goal, val results: List<VariantResult>,
    /** Variante con ventaja fiable (95 %), si la hay. */
    val leader: String?, val winner: String?, val createdAt: Instant, val startedAt: Instant?, val stoppedAt: Instant?,
)

/** Pruebas A/B. Las variantes se entregan en `meta.experiment` de `/public/content/{proyecto}/{tipo}/{slug}`. */
@RestController
@RequestMapping("/api/v1/experiments")
class ExperimentController(private val experiments: ExperimentService, private val projects: ProjectRepository) {

    @GetMapping
    suspend fun list(auth: Authentication): Document<*> {
        val locale = locale(auth)
        return Document(experiments.list(auth.projectContext()).map { view(it, locale) })
    }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(auth: Authentication, @Valid @RequestBody body: ExperimentRequest) =
        Document(view(experiments.create(auth.projectContext(), body.entryId ?: throw InvalidInputException("invalid experiment", mapOf("entryId" to "required")), draft(body)), locale(auth)))

    @GetMapping("/{id}")
    suspend fun get(auth: Authentication, @PathVariable id: UUID) = Document(view(experiments.get(auth.projectContext(), id), locale(auth)))

    @PutMapping("/{id}")
    suspend fun update(auth: Authentication, @PathVariable id: UUID, @Valid @RequestBody body: ExperimentRequest) = Document(view(experiments.update(auth.projectContext(), id, draft(body)), locale(auth)))

    @PostMapping("/{id}/start")
    suspend fun start(auth: Authentication, @PathVariable id: UUID) = Document(view(experiments.start(auth.projectContext(), id), locale(auth)))

    /** Con `winner`, sus cambios quedan en la entrada pendientes de publicar. */
    @PostMapping("/{id}/stop")
    suspend fun stop(auth: Authentication, @PathVariable id: UUID, @Valid @RequestBody(required = false) body: StopRequest?) =
        Document(view(experiments.stop(auth.projectContext(), id, body?.winner), locale(auth)))

    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun delete(auth: Authentication, @PathVariable id: UUID) = experiments.delete(auth.projectContext(), id)

    private fun draft(b: ExperimentRequest) = ExperimentDraft(b.name, b.variants, b.goal)
    private suspend fun locale(auth: Authentication) = projects.find(auth.projectContext().projectId)?.defaultLocale.orEmpty()

    private fun view(d: ExperimentDetail, locale: String): ExperimentView {
        val values = d.entry?.data?.get(locale).orEmpty()
        val entry = d.entry?.let { ExperimentEntryView(it.id, it.contentTypeApiId, (values["title"] ?: values["name"])?.toString(), it.slug, it.status.name) }
        return d.experiment.let { ExperimentView(it.id, it.name, it.status, entry, it.variants, it.goal, d.results, d.leader, it.winner, it.createdAt, it.startedAt, it.stoppedAt) }
    }
}
