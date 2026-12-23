package org.stuvvion.stuvgraph.editorial.application.port

import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.editorial.domain.Approval
import org.stuvvion.stuvgraph.editorial.domain.Comment
import org.stuvvion.stuvgraph.editorial.domain.Decision
import org.stuvvion.stuvgraph.editorial.domain.Release
import org.stuvvion.stuvgraph.editorial.domain.ReleaseItem
import org.stuvvion.stuvgraph.editorial.domain.ReleaseStatus
import org.stuvvion.stuvgraph.editorial.domain.Workflow

interface WorkflowRepository {
    suspend fun find(projectId: UUID): Workflow
    suspend fun save(projectId: UUID, workflow: Workflow, actor: String)
    suspend fun decisions(projectId: UUID, entryId: UUID): List<Approval>
    suspend fun record(projectId: UUID, entryId: UUID, version: Int, stage: String, decision: Decision, note: String?, actor: String, actorName: String?)
}

interface ReleaseRepository {
    suspend fun list(projectId: UUID): List<Release>
    suspend fun find(projectId: UUID, id: UUID): Release?
    suspend fun insert(projectId: UUID, name: String, description: String?, actor: String): Release
    suspend fun update(projectId: UUID, id: UUID, name: String, description: String?): Release?
    suspend fun delete(projectId: UUID, id: UUID): Boolean
    /** Cambia el estado solo si el actual está en [from]: dos réplicas no publican el mismo grupo dos veces. */
    suspend fun transition(projectId: UUID, id: UUID, from: Set<ReleaseStatus>, to: ReleaseStatus, publishAt: Instant?, publishedAt: Instant?, error: String?): Boolean
    suspend fun items(projectId: UUID, id: UUID): List<ReleaseItem>
    suspend fun putItem(id: UUID, item: ReleaseItem)
    suspend fun removeItem(id: UUID, entryId: UUID): Boolean
    suspend fun due(now: Instant, limit: Int): List<Release>
}

interface CommentRepository {
    suspend fun list(projectId: UUID, entryId: UUID): List<Comment>
    suspend fun find(projectId: UUID, id: UUID): Comment?
    suspend fun insert(projectId: UUID, entryId: UUID, parentId: UUID?, field: String?, author: String, authorName: String?, body: String): Comment
    suspend fun updateBody(projectId: UUID, id: UUID, body: String): Comment?
    suspend fun resolve(projectId: UUID, id: UUID, resolved: Boolean, actor: String): Comment?
    suspend fun delete(projectId: UUID, id: UUID): Boolean
}

/** Todo lo que se escribe dentro de [run] se confirma junto o no se confirma. */
interface UnitOfWork {
    suspend fun <T : Any> run(block: suspend () -> T): T
}
