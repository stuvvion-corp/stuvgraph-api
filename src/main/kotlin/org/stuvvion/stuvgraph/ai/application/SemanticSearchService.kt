package org.stuvvion.stuvgraph.ai.application

import java.security.MessageDigest
import java.util.UUID
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.ai.application.port.Embedder
import org.stuvvion.stuvgraph.ai.application.port.EmbeddingStore
import org.stuvvion.stuvgraph.ai.domain.AiOperation
import org.stuvvion.stuvgraph.ai.domain.Usage
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.port.ContentTypeRepository
import org.stuvvion.stuvgraph.content.application.port.EntryRepository
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

data class ScoredEntry(val entry: Entry, val score: Double)

/**
 * Búsqueda semántica y contenido relacionado (Titan Embeddings + pgvector). Solo indexa y devuelve contenido PUBLICADO:
 * los borradores nunca salen por aquí, tenga o no el llamante `drafts:read`.
 */
class SemanticSearchService(
    private val embedder: Embedder,
    private val store: EmbeddingStore,
    private val entries: EntryRepository,
    private val types: ContentTypeRepository,
    private val projects: ProjectRepository,
    private val content: ContentService,
    private val ai: AiService,
) {
    suspend fun search(ctx: ProjectContext, query: String, typeApiId: String?, locale: String?, limit: Int): List<ScoredEntry> {
        ctx.require(Abilities.ENTRIES_READ)
        val q = query.trim()
        if (q.length < 2 || q.length > 500) throw InvalidInputException("query must have 2-500 characters")
        ai.guard(ctx)
        val project = projects.find(ctx.projectId) ?: return emptyList()
        val typeId = typeApiId?.let { content.getType(ctx, it).id }
        val vector = embedder.embed(q)
        ai.record(ctx, AiOperation.EMBED, embedder.modelId, Usage(approxTokens(q), 0))
        val hits = store.nearest(ctx.projectId, vector, locale ?: project.defaultLocale, typeId, limit.coerceIn(1, 50))
        return hydrate(ctx, hits.map { it.entryId to it.score })
    }

    suspend fun related(ctx: ProjectContext, entryId: UUID, locale: String?, limit: Int): List<ScoredEntry> {
        val entry = content.getEntryById(ctx, entryId)
        val project = projects.find(ctx.projectId) ?: return emptyList()
        val loc = locale ?: project.defaultLocale
        val vector = store.vectorOf(entry.id, loc) ?: store.vectorOf(entry.id, project.defaultLocale) ?: return emptyList()
        val hits = store.nearest(ctx.projectId, vector, loc, null, limit.coerceIn(1, 20), excludeEntry = entry.id)
        return hydrate(ctx, hits.map { it.entryId to it.score })
    }

    private suspend fun hydrate(ctx: ProjectContext, hits: List<Pair<UUID, Double>>): List<ScoredEntry> {
        val found = entries.findMany(ctx.projectId, hits.map { it.first }).filter { it.status == EntryStatus.PUBLISHED }
        val byId = content.published(ctx.projectId, found).associateBy { it.id }
        return hits.mapNotNull { (id, score) -> byId[id]?.let { ScoredEntry(it, score) } }
    }

    /**
     * Indexación (desde el outbox, fuera de la petición del editor). Re-embebe solo si el texto cambió (hash).
     * Devuelve los tokens consumidos para registrarlos contra la organización.
     */
    suspend fun index(projectId: UUID, entryId: UUID): Int {
        val entry = entries.find(projectId, entryId)?.let { content.published(projectId, listOf(it)).firstOrNull() }
        if (entry == null || entry.status != EntryStatus.PUBLISHED) { store.delete(entryId); return 0 }
        val type = types.findById(projectId, entry.contentTypeId) ?: return 0
        val project = projects.find(projectId) ?: return 0
        var tokens = 0
        for (locale in entry.data.keys) {
            val text = EmbeddingText.of(type.fields, entry.valuesFor(locale, project.defaultLocale))
            if (text.isBlank()) continue
            val hash = sha256("${embedder.modelId}\n$text")
            if (store.currentHash(entry.id, locale) == hash) continue
            store.upsert(entry.id, locale, projectId, embedder.modelId, hash, embedder.embed(text))
            tokens += approxTokens(text)
        }
        return tokens
    }

    private fun approxTokens(text: String) = (text.length / 4).coerceAtLeast(1)
    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
