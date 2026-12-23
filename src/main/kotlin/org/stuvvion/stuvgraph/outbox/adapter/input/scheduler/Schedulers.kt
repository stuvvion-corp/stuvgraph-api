package org.stuvvion.stuvgraph.outbox.adapter.input.scheduler

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.ai.application.SemanticSearchService
import org.stuvvion.stuvgraph.ai.application.port.AiLedger
import org.stuvvion.stuvgraph.ai.domain.AiOperation
import org.stuvvion.stuvgraph.ai.domain.Usage
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.editorial.application.ReleaseService
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.stuvvion.stuvgraph.entitlements.api.UsageReporter
import org.stuvvion.stuvgraph.outbox.application.OutboxEvent
import org.stuvvion.stuvgraph.outbox.application.OutboxHandler
import org.stuvvion.stuvgraph.outbox.application.OutboxRelay

/** Re-indexa embeddings de las entradas que cambian, solo si la organización tiene el módulo de IA. */
class EmbeddingIndexHandler(
    private val search: SemanticSearchService,
    private val projects: ProjectRepository,
    private val gate: EntitlementsGate,
    private val ledger: AiLedger,
    private val embeddingModel: String,
) : OutboxHandler {
    override suspend fun handle(event: OutboxEvent) {
        // "index.entry": reindexado pedido por la importación (evento interno, sin webhooks).
        if (!event.type.startsWith("entry.") && event.type != "index.entry") return
        val entryId = UUID.fromString(event.payload["entryId"] as String)
        val project = projects.find(event.projectId) ?: return
        if (!gate.forOrganization(project.organizationId).let { it.hasModule("ai") || it.hasModule("ai_insights") }) return
        val tokens = search.index(event.projectId, entryId)
        if (tokens > 0) ledger.record(event.projectId, project.organizationId, "indexer", AiOperation.EMBED, embeddingModel, Usage(tokens, 0), "SUCCEEDED")
    }
}

/**
 * Tareas periódicas. Se ejecutan en el hilo del planificador (no en el event loop de WebFlux), por eso runBlocking es aceptable aquí.
 * Con varias réplicas son seguras: el outbox usa SKIP LOCKED y la publicación programada usa control de versión optimista.
 */
class StuvgraphSchedulers(
    private val relay: OutboxRelay,
    private val content: ContentService,
    private val releases: ReleaseService,
    private val ledger: AiLedger,
    private val usage: UsageReporter,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${stuvgraph.outbox.relay-delay-ms:2000}")
    fun relayOutbox() = runBlocking { runCatching { relay.relayOnce() }.onFailure { log.warn("outbox relay: {}", it.javaClass.simpleName) } }

    @Scheduled(fixedDelayString = "\${stuvgraph.scheduling.publish-delay-ms:30000}")
    fun publishScheduled() = runBlocking { runCatching { content.publishDue() }.onFailure { log.warn("scheduled publish: {}", it.javaClass.simpleName) } }

    @Scheduled(fixedDelayString = "\${stuvgraph.scheduling.publish-delay-ms:30000}")
    fun publishReleases() = runBlocking { runCatching { releases.publishDue() }.onFailure { log.warn("scheduled releases: {}", it.javaClass.simpleName) } }

    /** Uso de IA → Management (métrica ai.tokens). eventId = id de la generación: reintentar no duplica consumo. */
    @Scheduled(fixedDelayString = "\${stuvgraph.ai.usage-report-delay-ms:300000}")
    fun reportAiUsage() = runBlocking {
        runCatching {
            for (item in ledger.unreported(200)) {
                if (item.tokens > 0) usage.report(item.organizationId, item.id, "ai.tokens", item.tokens, "tokens")
                ledger.markReported(item.id)
            }
        }.onFailure { log.warn("AI usage report: {}", it.javaClass.simpleName) }
    }
}
