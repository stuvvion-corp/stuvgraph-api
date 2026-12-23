package org.stuvvion.stuvgraph.access.adapter.input.web

import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.core.Authentication
import org.stuvvion.stuvgraph.access.domain.PanelUser
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException

/** Autenticación resuelta a un proyecto (por clave `cms_*` o por JWT de Management + proyecto de su organización). */
class ProjectAuthentication(val context: ProjectContext, val user: PanelUser? = null) : AbstractAuthenticationToken(emptyList()) {
    init { isAuthenticated = true }
    override fun getCredentials(): Any? = null
    override fun getPrincipal(): Any = context.actor
}

/** Credencial sin resolver, tal como llega en la petición. */
class PendingCredential(val bearer: String, val projectHeader: String?, val previewToken: String? = null) : AbstractAuthenticationToken(emptyList()) {
    override fun getCredentials(): Any = bearer
    override fun getPrincipal(): Any = "pending"
}

fun Authentication.projectContext(): ProjectContext =
    (this as? ProjectAuthentication)?.context ?: throw ForbiddenOperationException("no project context")

/**
 * Persona del panel cuya organización aún no tiene proyectos (y no envió `X-Project-Id`): solo puede listar y crear
 * proyectos; cualquier ruta de contenido responde 403 "no project context".
 */
class OrganizationAuthentication(val user: PanelUser) : AbstractAuthenticationToken(emptyList()) {
    init { isAuthenticated = true }
    override fun getCredentials(): Any? = null
    override fun getPrincipal(): Any = "user:${user.subject}"
}

fun Authentication.panelUser(): PanelUser = when (this) {
    is ProjectAuthentication -> user
    is OrganizationAuthentication -> user
    else -> null
} ?: throw ForbiddenOperationException("panel session required")
