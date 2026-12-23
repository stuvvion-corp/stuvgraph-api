package org.stuvvion.stuvgraph.editorial.application

import java.util.UUID
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.editorial.application.port.CommentRepository
import org.stuvvion.stuvgraph.editorial.domain.Comment
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException

/** Conversaciones del equipo sobre una entrada o uno de sus campos. Nunca salen por las APIs de entrega. */
class CommentService(private val comments: CommentRepository, private val content: ContentService) {

    suspend fun list(ctx: ProjectContext, entryId: UUID): List<Comment> {
        ctx.require(Abilities.DRAFTS_READ)
        content.getEntryById(ctx, entryId)
        return comments.list(ctx.projectId, entryId)
    }

    suspend fun add(ctx: ProjectContext, entryId: UUID, parentId: UUID?, field: String?, body: String, authorName: String?): Comment {
        write(ctx)
        content.getEntryById(ctx, entryId)
        val parent = parentId?.let { comments.find(ctx.projectId, it)?.takeIf { p -> p.entryId == entryId } ?: throw NotFoundException("comment $it") }
        val name = field?.trim()?.takeIf { it.isNotEmpty() }?.also { if (it.length > 120) throw InvalidInputException("invalid field", mapOf("field" to "max 120 characters")) }
        // Un solo nivel de respuestas: contestar a una respuesta sigue la misma conversación.
        return comments.insert(ctx.projectId, entryId, parent?.let { it.parentId ?: it.id }, parent?.field ?: name, ctx.actor, authorName, body(body))
    }

    suspend fun edit(ctx: ProjectContext, id: UUID, body: String): Comment {
        write(ctx)
        val c = find(ctx, id)
        if (c.author != ctx.actor) throw ForbiddenOperationException("only the author can edit a comment")
        return comments.updateBody(ctx.projectId, id, body(body)) ?: throw NotFoundException("comment $id")
    }

    suspend fun resolve(ctx: ProjectContext, id: UUID, resolved: Boolean): Comment {
        write(ctx)
        val c = find(ctx, id)
        if (c.parentId != null) throw InvalidInputException("resolve the conversation, not a reply")
        return comments.resolve(ctx.projectId, id, resolved, ctx.actor) ?: throw NotFoundException("comment $id")
    }

    /** Lo borra su autor o un administrador; al borrar el primero se borra la conversación. */
    suspend fun delete(ctx: ProjectContext, id: UUID) {
        write(ctx)
        val c = find(ctx, id)
        if (c.author != ctx.actor && ctx.role !in setOf("OWNER", "ADMIN")) throw ForbiddenOperationException("only the author or an administrator can delete a comment")
        comments.delete(ctx.projectId, id)
    }

    private fun write(ctx: ProjectContext) { ctx.require(Abilities.ENTRIES_UPDATE); ctx.require(Abilities.DRAFTS_READ) }
    private suspend fun find(ctx: ProjectContext, id: UUID) = comments.find(ctx.projectId, id) ?: throw NotFoundException("comment $id")
    private fun body(v: String) = v.trim().also { if (it.isEmpty() || it.length > 4000) throw InvalidInputException("invalid comment", mapOf("body" to "1-4000 characters")) }
}
