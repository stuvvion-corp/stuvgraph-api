package org.stuvvion.stuvgraph.content.adapter.input.web

import org.springframework.http.server.reactive.ServerHttpRequest
import org.stuvvion.stuvgraph.access.application.ProjectRef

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
}
