package org.stuvvion.stuvgraph.access.domain

import java.util.UUID
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException

/**
 * Quién llama y sobre qué proyecto. Se deduce SIEMPRE de la credencial (clave `cms_*` o JWT de Management + proyecto
 * de su organización); nunca de un identificador enviado libremente por el cliente.
 */
data class ProjectContext(
    val projectId: UUID,
    val organizationId: UUID,
    val actor: String,
    val abilities: Set<String>,
    val readOnly: Boolean = false,
    /** Entrada sin publicar que esta petición puede ver (cabecera `X-Preview-Token`), aunque no tenga `drafts:read`. */
    val previewEntryId: UUID? = null,
    /** Rol en la organización si llama una persona del panel; null con clave API. */
    val role: String? = null,
) {
    /** Habilidad `recurso:acción`; `*` concede todo. Las claves de entorno `test` son de solo lectura. */
    fun can(ability: String): Boolean {
        if (readOnly && !ability.endsWith(":read")) return false
        if ("*" in abilities || ability in abilities) return true
        val resource = ability.substringBefore(':')
        return "$resource:*" in abilities
    }

    fun require(ability: String) {
        if (!can(ability)) throw ForbiddenOperationException("missing ability $ability")
    }

    val canReadDrafts: Boolean get() = can(Abilities.DRAFTS_READ)
}

object Abilities {
    const val DRAFTS_READ = "drafts:read"
    const val TYPES_READ = "content-types:read"
    const val TYPES_WRITE = "content-types:create"
    const val ENTRIES_READ = "entries:read"
    const val ENTRIES_CREATE = "entries:create"
    const val ENTRIES_UPDATE = "entries:update"
    const val ENTRIES_DELETE = "entries:delete"
    const val ENTRIES_PUBLISH = "entries:publish"
    const val AI_USE = "ai:use"
    const val AI_CREDITS_MANAGE = "ai:credits"

    /** Habilidades por rol de Management para usuarios del panel (JWT). */
    fun forRole(role: String): Set<String> = when (role.uppercase()) {
        "OWNER", "ADMIN" -> setOf("*")
        "EDITOR", "MEMBER" -> setOf(DRAFTS_READ, TYPES_READ, "entries:*", "media:*", AI_USE)
        else -> setOf(TYPES_READ, ENTRIES_READ, "media:read")
    }
}

/** Persona del panel (JWT de Management): organización y rol, haya o no elegido proyecto. */
data class PanelUser(val subject: String, val organizationId: UUID, val role: String, val name: String? = null, val email: String? = null) {
    val canManage: Boolean get() = role.uppercase() in setOf("OWNER", "ADMIN")
}
