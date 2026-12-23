package org.stuvvion.stuvgraph.ai.application

import java.time.Duration
import java.util.UUID
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.ai.application.port.AiJobRepository
import org.stuvvion.stuvgraph.ai.domain.AiJob
import org.stuvvion.stuvgraph.ai.domain.AiJobItem
import org.stuvvion.stuvgraph.ai.domain.EntryTexts
import org.stuvvion.stuvgraph.ai.domain.ItemStatus
import org.stuvvion.stuvgraph.ai.domain.JobKind
import org.stuvvion.stuvgraph.ai.domain.Proposal
import org.stuvvion.stuvgraph.ai.domain.TextChunks
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.EntitlementException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.QuotaExceededException
import org.stuvvion.stuvgraph.shared.domain.StuvgraphException
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException

data class StartJobCommand(val kind: JobKind, val contentType: String, val locale: String?, val onlyMissing: Boolean = true)

data class TextChange(val path: String, val before: String?, val after: String)
data class JobEntry(val item: AiJobItem, val entry: Entry, val changes: List<TextChange>)
data class JobDetail(val job: AiJob, val entries: List<JobEntry>, val defaultLocale: String)

/**
 * Trabajos de IA sobre muchas entradas a la vez (traducir un tipo entero, completar el SEO que falta). Se procesan en
 * segundo plano con los mismos permisos, plan y cuota que la IA del editor, y solo proponen: nada cambia hasta que una
 * persona aplica cada propuesta o todas.
 */
class AiBatchService(
    private val jobs: AiJobRepository,
    private val ai: AiService,
    private val content: ContentService,
    private val projects: ProjectRepository,
) {
    companion object {
        const val MAX_ENTRIES = 200
        private const val MAX_ATTEMPTS = 3
        private const val TEXTS_PER_CALL = 20
        private val LEASE: Duration = Duration.ofMinutes(10)
    }

    /** Hasta [MAX_ENTRIES] entradas por trabajo: repetirlo sigue con las que falten. */
    suspend fun start(ctx: ProjectContext, cmd: StartJobCommand): JobDetail {
        manage(ctx)
        ai.guard(ctx)
        val project = projects.find(ctx.projectId) ?: throw NotFoundException("project")
        val type = content.getType(ctx, cmd.contentType)
        if (type.kind == ContentKind.COMPONENT) throw NotFoundException("content type ${cmd.contentType}")
        val locale = when (cmd.kind) {
            JobKind.SEO -> project.defaultLocale
            JobKind.TRANSLATE -> cmd.locale?.takeIf { it != project.defaultLocale && it in project.locales }
                ?: throw InvalidInputException("choose a target language", mapOf("locale" to "must be an active language other than ${project.defaultLocale}"))
        }
        val texts = EntryTexts(type, content.listTypes(ctx))
        val chosen = mutableListOf<UUID>()
        var page = 1
        while (chosen.size < MAX_ENTRIES) {
            val found = content.listEntries(ctx, type.apiId, ListEntriesCommand(null, null, null, "createdAt", page++, ContentService.MAX_PAGE_SIZE))
            chosen += found.items.filter { e ->
                val source = e.data[project.defaultLocale].orEmpty()
                e.status != EntryStatus.ARCHIVED && texts.collect(source).isNotEmpty() && (!cmd.onlyMissing || when (cmd.kind) {
                    JobKind.TRANSLATE -> e.data[locale].isNullOrEmpty()
                    JobKind.SEO -> listOf("title", "description").any { (e.seo?.get(it) as? String).isNullOrBlank() }
                })
            }.map { it.id }
            if (page > (found.total + found.size - 1) / found.size) break
        }
        if (chosen.isEmpty()) throw InvalidInputException("no entries need this")
        return get(ctx, jobs.create(ctx.projectId, cmd.kind, type.apiId, locale, ctx.actor, chosen.take(MAX_ENTRIES)))
    }

    suspend fun list(ctx: ProjectContext): List<AiJob> { manage(ctx); return jobs.list(ctx.projectId) }

    suspend fun get(ctx: ProjectContext, id: UUID): JobDetail {
        manage(ctx)
        val job = find(ctx, id)
        val locale = projects.find(ctx.projectId)?.defaultLocale ?: throw NotFoundException("project")
        val texts = EntryTexts(content.getType(ctx, job.contentType), content.listTypes(ctx))
        val items = jobs.items(id)
        val entries = content.resolveReferences(ctx, items.map { it.entryId }).associateBy { it.id }
        return JobDetail(job, items.mapNotNull { i -> entries[i.entryId]?.let { JobEntry(i, it, changes(i.proposal, it, texts, locale)) } }, locale)
    }

    /** Borra el trabajo y lo que quede sin aplicar; lo ya aplicado se conserva en las entradas. */
    suspend fun delete(ctx: ProjectContext, id: UUID) {
        manage(ctx)
        if (!jobs.delete(ctx.projectId, id)) throw NotFoundException("job $id")
    }

    /** Reanuda un trabajo en pausa y repite lo que falló. */
    suspend fun retry(ctx: ProjectContext, id: UUID): JobDetail {
        manage(ctx)
        find(ctx, id)
        ai.guard(ctx)
        jobs.requeueFailed(id)
        jobs.pause(id, null)
        return get(ctx, id)
    }

    suspend fun discard(ctx: ProjectContext, id: UUID, entryIds: Set<UUID>?): JobDetail {
        manage(ctx)
        find(ctx, id)
        ready(id, entryIds).forEach { jobs.setItem(id, it.entryId, ItemStatus.DISCARDED) }
        return get(ctx, id)
    }

    /** Guarda las propuestas en sus entradas. Con [pending], en las publicadas quedan como cambios sin publicar. */
    suspend fun apply(ctx: ProjectContext, id: UUID, entryIds: Set<UUID>?, pending: Boolean): JobDetail {
        manage(ctx)
        val job = find(ctx, id)
        val defaultLocale = projects.find(ctx.projectId)?.defaultLocale ?: throw NotFoundException("project")
        for (item in ready(id, entryIds)) {
            try {
                val entry = content.getEntryById(ctx, item.entryId)
                if (entry.version != item.version) throw ConflictException("the entry changed after this proposal was made; run it again")
                if (entry.publishAt != null) throw ConflictException("the entry is scheduled, and saving it would cancel the date")
                val p = item.proposal ?: continue
                val command = if (job.kind == JobKind.TRANSLATE) SaveEntryCommand(null, job.locale, p.values.orEmpty(), null, item.version, pending)
                    else SaveEntryCommand(null, defaultLocale, entry.data[defaultLocale].orEmpty(), entry.seo.orEmpty() + p.seo.orEmpty(), item.version, pending)
                content.updateEntry(ctx, job.contentType, entry.id, command)
                jobs.setItem(id, item.entryId, ItemStatus.APPLIED)
            } catch (e: InvalidInputException) {
                jobs.setItem(id, item.entryId, ItemStatus.FAILED, error = e.errors.entries.firstOrNull()?.let { "${it.key}: ${it.value}" } ?: e.message)
            } catch (e: ConflictException) {
                jobs.setItem(id, item.entryId, ItemStatus.FAILED, error = e.message)
            } catch (e: NotFoundException) {
                jobs.setItem(id, item.entryId, ItemStatus.FAILED, error = "the entry no longer exists")
            }
        }
        return get(ctx, id)
    }

    // ------------------------------------------------------------------ segundo plano

    /** Planificador: prepara las siguientes propuestas. Devuelve cuántas entradas procesó. */
    suspend fun processNext(limit: Int = 3): Int {
        val claimed = jobs.claim(limit, LEASE)
        for ((job, item) in claimed) {
            try {
                val project = projects.find(job.projectId) ?: continue
                val ctx = ProjectContext(job.projectId, project.organizationId, job.createdBy, setOf(Abilities.AI_USE, Abilities.ENTRIES_READ, Abilities.DRAFTS_READ, Abilities.TYPES_READ))
                val entry = content.getEntryById(ctx, item.entryId)
                val texts = EntryTexts(content.getType(ctx, job.contentType), content.listTypes(ctx))
                val source = entry.data[project.defaultLocale].orEmpty()
                val proposal = when (job.kind) {
                    JobKind.TRANSLATE -> Proposal(values = texts.translated(source, translate(ctx, texts.collect(source), project.defaultLocale, job.locale)))
                    JobKind.SEO -> Proposal(seo = seo(ctx, entry, texts.collect(source), project.defaultLocale))
                }
                jobs.setItem(job.id, item.entryId, ItemStatus.READY, entry.version, proposal)
            } catch (e: QuotaExceededException) {
                pause(job, item, e)
            } catch (e: EntitlementException) {
                pause(job, item, e)
            } catch (e: UpstreamUnavailableException) {
                if (item.attempts >= MAX_ATTEMPTS) jobs.setItem(job.id, item.entryId, ItemStatus.FAILED, error = e.message)
                else jobs.postpone(job.id, item.entryId, Duration.ofSeconds(30L * item.attempts), e.message)
            } catch (e: StuvgraphException) {
                jobs.setItem(job.id, item.entryId, ItemStatus.FAILED, error = e.message)
            }
        }
        return claimed.size
    }

    private suspend fun pause(job: AiJob, item: AiJobItem, cause: StuvgraphException) {
        jobs.postpone(job.id, item.entryId, Duration.ZERO, null)
        jobs.pause(job.id, cause.message)
    }

    private suspend fun translate(ctx: ProjectContext, texts: Map<String, String>, from: String, to: String): Map<String, String> {
        val pieces = texts.flatMap { (path, text) -> TextChunks.split(text).map { path to it } }.mapIndexed { i, (path, text) -> Triple("t$i", path, text) }
        val calls = mutableListOf<MutableList<Triple<String, String, String>>>()
        var size = 0
        for (p in pieces) {
            if (calls.isEmpty() || size + p.third.length > TextChunks.SIZE || calls.last().size >= TEXTS_PER_CALL) { calls += mutableListOf<Triple<String, String, String>>(); size = 0 }
            calls.last() += p; size += p.third.length
        }
        val done = calls.flatMap { call -> ai.translate(ctx, call.associate { it.first to it.third }, from, to).result.entries }.associate { it.key to it.value }
        if (pieces.any { done[it.first].isNullOrBlank() }) throw UpstreamUnavailableException("the translation came back incomplete")
        return pieces.groupBy { it.second }.mapValues { (_, parts) -> parts.joinToString("") { done.getValue(it.first) } }
    }

    private suspend fun seo(ctx: ProjectContext, entry: Entry, texts: Map<String, String>, locale: String): Map<String, Any?> {
        val title = (texts["title"] ?: texts["name"] ?: texts.values.first()).take(300)
        val body = texts.values.joinToString("\n") { it.replace(Regex("<[^>]+>"), " ") }.take(12_000)
        val s = ai.seo(ctx, title, body, locale).result
        if (s.title.isBlank() || s.description.isBlank()) throw UpstreamUnavailableException("the suggestion came back incomplete")
        // Solo se completa lo que falta, salvo que la entrada ya tenga las dos cosas y se haya pedido rehacerlas.
        val current = entry.seo.orEmpty()
        val missing = mapOf("title" to s.title, "description" to s.description).filterKeys { (current[it] as? String).isNullOrBlank() }
        return missing.ifEmpty { mapOf("title" to s.title, "description" to s.description) }
    }

    private fun changes(p: Proposal?, entry: Entry, texts: EntryTexts, defaultLocale: String): List<TextChange> {
        p?.seo?.let { seo -> return seo.map { (k, v) -> TextChange("seo.$k", entry.seo?.get(k) as? String, v.toString()) } }
        val before = texts.collect(entry.data[defaultLocale].orEmpty())
        return p?.values?.let(texts::collect).orEmpty().map { (path, after) -> TextChange(path, before[path], after) }
    }

    private suspend fun ready(id: UUID, entryIds: Set<UUID>?) = jobs.items(id).filter { it.status == ItemStatus.READY && (entryIds == null || it.entryId in entryIds) }
    private suspend fun find(ctx: ProjectContext, id: UUID) = jobs.find(ctx.projectId, id) ?: throw NotFoundException("job $id")
    private fun manage(ctx: ProjectContext) { ctx.require(Abilities.AI_USE); ctx.require(Abilities.ENTRIES_UPDATE); ctx.require(Abilities.DRAFTS_READ) }
}
