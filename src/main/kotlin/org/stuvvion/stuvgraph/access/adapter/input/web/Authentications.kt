package org.stuvvion.stuvgraph.access.adapter.input.web

import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.core.Authentication
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException

/** Autenticación resuelta a un proyecto (por clave `cms_*` o por JWT de Management + proyecto de su organización). */
class ProjectAuthentication(val context: ProjectContext) : AbstractAuthenticationToken(emptyList()) {
    init { isAuthenticated = true }
    override fun getCredentials(): Any? = null
    override fun getPrincipal(): Any = context.actor
}

/** Credencial sin resolver, tal como llega en la petición. */
class PendingCredential(val bearer: String, val projectHeader: String?) : AbstractAuthenticationToken(emptyList()) {
    override fun getCredentials(): Any = bearer
    override fun getPrincipal(): Any = "pending"
}

fun Authentication.projectContext(): ProjectContext =
    (this as? ProjectAuthentication)?.context ?: throw ForbiddenOperationException("no project context")
