package org.stuvvion.stuvgraph.ai.application.port

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import org.stuvvion.stuvgraph.ai.domain.AiOperation
import org.stuvvion.stuvgraph.ai.domain.TextRequest
import org.stuvvion.stuvgraph.ai.domain.TextResult
import org.stuvvion.stuvgraph.ai.domain.Usage

/** Modelo de texto/visión (adaptador: Amazon Bedrock Converse). */
interface TextModel {
    val modelId: String
    suspend fun complete(request: TextRequest): TextResult
    /** Fragmentos de texto según llegan; el último elemento trae el uso total. */
    fun stream(request: TextRequest): Flow<StreamChunk>
}

data class StreamChunk(val text: String, val usage: Usage? = null)

/** Modelo de embeddings (adaptador: Amazon Titan Text Embeddings V2, 1024 dimensiones). */
interface Embedder {
    val modelId: String
    val dimensions: Int
    suspend fun embed(text: String): FloatArray
}

/** Registro de cada llamada a IA: auditoría, cuota mensual y reporte de uso a Management. */
interface AiLedger {
    suspend fun tokensUsedSince(organizationId: UUID, since: Instant): Long
    suspend fun record(projectId: UUID, organizationId: UUID, actor: String, op: AiOperation, model: String, usage: Usage, status: String): UUID
    suspend fun unreported(limit: Int): List<LedgerItem>
    suspend fun markReported(id: UUID)
    suspend fun callsSince(organizationId: UUID, op: AiOperation, since: Instant): Long
    /** Saldo de créditos prepagados (tokens). */
    suspend fun creditBalance(organizationId: UUID): Long
    suspend fun addCredit(organizationId: UUID, tokens: Long, kind: String, note: String?, actor: String)
    /** BLOCK (por defecto) o BILL_NEXT_INVOICE: seguir y cobrar el exceso en la próxima factura. */
    suspend fun overageMode(organizationId: UUID): String
    suspend fun setOverageMode(organizationId: UUID, mode: String)
}

data class LedgerItem(val id: UUID, val organizationId: UUID, val tokens: Long)

data class Neighbor(val entryId: UUID, val score: Double)

interface EmbeddingStore {
    suspend fun currentHash(entryId: UUID, locale: String): String?
    suspend fun upsert(entryId: UUID, locale: String, projectId: UUID, model: String, contentHash: String, vector: FloatArray)
    suspend fun delete(entryId: UUID)
    /** Vecinos más cercanos (coseno) entre entradas PUBLICADAS del proyecto. */
    suspend fun nearest(projectId: UUID, vector: FloatArray, locale: String, contentTypeId: UUID?, limit: Int, excludeEntry: UUID? = null): List<Neighbor>
    suspend fun vectorOf(entryId: UUID, locale: String): FloatArray?
}
