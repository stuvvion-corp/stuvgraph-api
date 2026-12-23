package org.stuvvion.stuvgraph.experiments.application

import java.util.UUID
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.application.port.PublishGate
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.SchemaValidator
import org.stuvvion.stuvgraph.experiments.domain.Experiment
import org.stuvvion.stuvgraph.experiments.domain.ExperimentDraft
import org.stuvvion.stuvgraph.experiments.domain.ExperimentStats
import org.stuvvion.stuvgraph.experiments.domain.ExperimentStatus
import org.stuvvion.stuvgraph.experiments.domain.VariantCount
import org.stuvvion.stuvgraph.experiments.domain.VariantEvent
import org.stuvvion.stuvgraph.experiments.domain.VariantResult
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

interface ExperimentRepository {
    suspend fun list(projectId: UUID): List<Experiment>
    suspend fun find(projectId: UUID, id: UUID): Experiment?
    suspend fun running(projectId: UUID, entryId: UUID): Experiment?
    suspend fun insert(projectId: UUID, entryId: UUID, draft: ExperimentDraft, actor: String): Experiment
    /** Solo en borrador: cambiar las variantes en marcha mezclaría resultados de cosas distintas. */
    suspend fun update(projectId: UUID, id: UUID, draft: ExperimentDraft): Experiment?
    /** false si no está en [from], o si la entrada ya tiene otra prueba en marcha. */
    suspend fun transition(projectId: UUID, id: UUID, from: ExperimentStatus, to: ExperimentStatus, winner: String? = null): Boolean
    suspend fun delete(projectId: UUID, id: UUID): Boolean
    suspend fun counts(id: UUID): Map<String, VariantCount>
    /** Suma los avisos. Ignora los de pruebas que no están en marcha, de otro proyecto o de variantes que no existen. */
    suspend fun count(events: List<VariantEvent>)
}

data class ExperimentDetail(val experiment: Experiment, val entry: Entry?, val results: List<VariantResult>, val leader: String?)

/** Pruebas A/B: variantes de una entrada publicada, repartidas entre los visitantes y comparadas por conversiones. */
class ExperimentService(
    private val experiments: ExperimentRepository,
    private val content: ContentService,
    private val projects: ProjectRepository,
    private val gate: PublishGate,
) {
    suspend fun list(ctx: ProjectContext): List<ExperimentDetail> {
        read(ctx)
        val all = experiments.list(ctx.projectId)
        val entries = content.resolveReferences(ctx, all.map { it.entryId }.distinct()).associateBy { it.id }
        return all.map { detail(it, entries[it.entryId]) }
    }

    suspend fun get(ctx: ProjectContext, id: UUID): ExperimentDetail {
        read(ctx)
        val e = find(ctx, id)
        return detail(e, content.resolveReferences(ctx, listOf(e.entryId)).firstOrNull())
    }

    suspend fun create(ctx: ProjectContext, entryId: UUID, draft: ExperimentDraft): ExperimentDetail {
        manage(ctx)
        val entry = content.getEntryById(ctx, entryId)
        val e = experiments.insert(ctx.projectId, entryId, checked(ctx, entry, draft), ctx.actor)
        return detail(e, entry)
    }

    suspend fun update(ctx: ProjectContext, id: UUID, draft: ExperimentDraft): ExperimentDetail {
        manage(ctx)
        val entry = content.getEntryById(ctx, find(ctx, id).entryId)
        return detail(experiments.update(ctx.projectId, id, checked(ctx, entry, draft)) ?: throw ConflictException("only a draft experiment can be edited"), entry)
    }

    suspend fun start(ctx: ProjectContext, id: UUID): ExperimentDetail {
        manage(ctx)
        val e = find(ctx, id)
        val entry = content.getEntryById(ctx, e.entryId)
        if (entry.status != EntryStatus.PUBLISHED) throw ConflictException("publish the entry before testing it")
        // Una variante sale al público sin pasar por las etapas: con aprobación activa, la responsabilidad es de un administrador.
        if (gate.requiresApproval(ctx.projectId) && ctx.role !in setOf("OWNER", "ADMIN")) throw ForbiddenOperationException("this project requires approval: only an administrator can start an experiment")
        checked(ctx, entry, ExperimentDraft(e.name, e.variants, e.goal)) // el tipo pudo cambiar desde que se creó
        if (!experiments.transition(ctx.projectId, id, ExperimentStatus.DRAFT, ExperimentStatus.RUNNING)) throw ConflictException("the experiment already started, or this entry has another one running")
        return get(ctx, id)
    }

    /**
     * Termina la prueba: todos vuelven a ver el original. Con [winner], sus cambios quedan en la entrada sin publicar,
     * para que salgan por el camino de siempre.
     */
    suspend fun stop(ctx: ProjectContext, id: UUID, winner: String?): ExperimentDetail {
        manage(ctx)
        val e = find(ctx, id)
        val chosen = winner?.let { e.variant(it) ?: throw InvalidInputException("unknown variant", mapOf("winner" to "unknown")) }
        val changes = chosen?.values.orEmpty().filterValues { it.isNotEmpty() }
        if (e.status != ExperimentStatus.RUNNING) throw ConflictException("the experiment is not running")
        if (changes.isNotEmpty()) {
            val entry = content.getEntryById(ctx, e.entryId)
            if (entry.publishAt != null) throw ConflictException("the entry has a scheduled publication, and saving it would cancel the date")
            // El idioma principal primero: los demás se validan contra él.
            val default = projects.find(ctx.projectId)?.defaultLocale
            for ((locale, values) in changes.entries.sortedByDescending { it.key == default }) {
                content.updateEntry(ctx, entry.contentTypeApiId, entry.id, SaveEntryCommand(null, locale, entry.data[locale].orEmpty() + values, null, pending = true))
            }
        }
        if (!experiments.transition(ctx.projectId, id, ExperimentStatus.RUNNING, ExperimentStatus.STOPPED, chosen?.key)) throw ConflictException("the experiment is not running")
        return get(ctx, id)
    }

    suspend fun delete(ctx: ProjectContext, id: UUID) {
        manage(ctx)
        if (!experiments.delete(ctx.projectId, id)) throw NotFoundException("experiment $id")
    }

    /** Prueba en marcha de una entrada, para entregarla junto a su contenido. */
    suspend fun runningFor(projectId: UUID, entryId: UUID): Experiment? = experiments.running(projectId, entryId)

    private suspend fun detail(e: Experiment, entry: Entry?): ExperimentDetail {
        val results = ExperimentStats.results(e.variants, experiments.counts(e.id))
        return ExperimentDetail(e, entry, results, ExperimentStats.leader(results))
    }

    /** Las variantes cumplen las mismas reglas que la entrada, campo a campo. */
    private suspend fun checked(ctx: ProjectContext, entry: Entry, draft: ExperimentDraft): ExperimentDraft {
        val valid = draft.validated()
        val project = projects.find(ctx.projectId) ?: throw NotFoundException("project")
        val type = content.getType(ctx, entry.contentTypeApiId)
        val components = content.listTypes(ctx).filter { it.kind == ContentKind.COMPONENT }.associate { it.apiId to it.fields }
        val errors = linkedMapOf<String, String>()
        valid.variants.forEachIndexed { i, v ->
            v.values.forEach { (locale, values) ->
                val fields = if (locale == project.defaultLocale) type.fields else type.fields.filter { it.localized }
                if (locale != project.defaultLocale && locale !in project.locales) errors["variants.$i.values.$locale"] = "locale is not active"
                else SchemaValidator.validateValues(fields, values, components, requireAll = false).forEach { (k, m) -> errors["variants.$i.values.$locale.$k"] = m }
                fields.filter { it.required && it.name in values && (values[it.name] == null || (values[it.name] as? String)?.isBlank() == true) }
                    .forEach { errors["variants.$i.values.$locale.${it.name}"] = "required" }
            }
        }
        valid.variants.drop(1).forEachIndexed { i, v -> if (v.values.values.all { it.isEmpty() }) errors["variants.${i + 1}.values"] = "change at least one field" }
        if (errors.isNotEmpty()) throw InvalidInputException("invalid experiment", errors)
        return valid
    }

    private fun read(ctx: ProjectContext) { ctx.require(Abilities.ENTRIES_READ); ctx.require(Abilities.DRAFTS_READ) }
    private fun manage(ctx: ProjectContext) { read(ctx); ctx.require(Abilities.ENTRIES_PUBLISH); ctx.require(Abilities.ENTRIES_UPDATE) }
    private suspend fun find(ctx: ProjectContext, id: UUID) = experiments.find(ctx.projectId, id) ?: throw NotFoundException("experiment $id")
}
