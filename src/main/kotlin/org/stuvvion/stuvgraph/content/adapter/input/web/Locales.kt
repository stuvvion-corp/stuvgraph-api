package org.stuvvion.stuvgraph.content.adapter.input.web

import org.springframework.http.server.reactive.ServerHttpRequest
import org.stuvvion.stuvgraph.access.application.ProjectRef
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

/** Idioma de la petición: `X-Locale`, luego `Accept-Language`, si está activo en el proyecto; si no, el idioma por defecto. */
object Locales {
    fun resolve(request: ServerHttpRequest, project: ProjectRef): String {
        val candidates = buildList {
            request.headers.getFirst("X-Locale")?.let { add(it.trim()) }
            request.headers.acceptLanguage.sortedByDescending { it.weight }.forEach { add(it.range) }
        }
        for (c in candidates) {
            val exact = project.locales.firstOrNull { it.equals(c, ignoreCase = true) }
            if (exact != null) return exact
            val base = project.locales.firstOrNull { it.equals(c.substringBefore('-'), ignoreCase = true) }
            if (base != null) return base
        }
        return project.defaultLocale
    }

    /** Idioma indicado en la URL (lectura pública): uno que no está activo es un error, no una respuesta en otro idioma. */
    fun exact(requested: String?, project: ProjectRef): String {
        if (requested == null) return project.defaultLocale
        return (project.locales + project.defaultLocale).firstOrNull { it.equals(requested, ignoreCase = true) }
            ?: throw InvalidInputException("locale $requested is not active in this project")
    }
}
