package org.stuvvion.stuvgraph.ai.application.port

import java.time.Duration
import java.util.UUID
import org.stuvvion.stuvgraph.ai.domain.AiJob
import org.stuvvion.stuvgraph.ai.domain.AiJobItem
import org.stuvvion.stuvgraph.ai.domain.ItemStatus
import org.stuvvion.stuvgraph.ai.domain.JobKind
import org.stuvvion.stuvgraph.ai.domain.Proposal

interface AiJobRepository {
    suspend fun create(projectId: UUID, kind: JobKind, contentType: String, locale: String, actor: String, entryIds: List<UUID>): UUID
    suspend fun list(projectId: UUID): List<AiJob>
    suspend fun find(projectId: UUID, id: UUID): AiJob?
    suspend fun delete(projectId: UUID, id: UUID): Boolean
    suspend fun items(jobId: UUID): List<AiJobItem>
    /** Reserva elementos pendientes de trabajos en marcha; otra réplica no los toma hasta que venza [lease]. */
    suspend fun claim(limit: Int, lease: Duration): List<Pair<AiJob, AiJobItem>>
    suspend fun setItem(jobId: UUID, entryId: UUID, status: ItemStatus, version: Int? = null, proposal: Proposal? = null, error: String? = null)
    /** Deja el elemento pendiente para otro intento dentro de [delay]. */
    suspend fun postpone(jobId: UUID, entryId: UUID, delay: Duration, error: String?)
    suspend fun pause(jobId: UUID, reason: String?)
    /** Vuelve a poner en cola lo que falló. */
    suspend fun requeueFailed(jobId: UUID): Int
}
