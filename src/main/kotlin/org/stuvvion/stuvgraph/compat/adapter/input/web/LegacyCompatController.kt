package org.stuvvion.stuvgraph.compat.adapter.input.web

import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.compat.application.CompatQuery
import org.stuvvion.stuvgraph.compat.application.LegacyCompatService
import org.stuvvion.stuvgraph.compat.application.LegacyCompatService.Resource

/**
 * Rutas JSON:API del CMS Laravel (solo lectura) para que los sitios actuales sigan funcionando tras el corte:
 * `GET /api/v1/{posts|pages|legals|categories|cpt-entries}[/{id}]` con `filter[id]`, `filter[slug]`, `filter[status]`,
 * `filter[cptId]`, `sort`, `page[number]`, `page[size]` e idioma por `?locale=`, `X-Locale` o `Accept-Language`.
 */
@RestController
@RequestMapping("/api/v1")
class LegacyCompatController(private val compat: LegacyCompatService) {

    private val jsonApi = MediaType.parseMediaType("application/vnd.api+json")

    @GetMapping("/{resource:posts|pages|legals|categories|cpt-entries}")
    suspend fun list(
        auth: Authentication,
        @PathVariable resource: String,
        @RequestParam params: Map<String, String>,
        @RequestHeader("X-Locale", required = false) xLocale: String?,
        @RequestHeader("Accept-Language", required = false) acceptLanguage: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val q = CompatQuery(
            locale = params["locale"] ?: xLocale ?: acceptLanguage,
            ids = params["filter[id]"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            slug = params["filter[slug]"], status = params["filter[status]"], cptId = params["filter[cptId]"]?.toLongOrNull(),
            sort = params["sort"], page = params["page[number]"]?.toIntOrNull(), size = params["page[size]"]?.toIntOrNull(),
        )
        return ResponseEntity.ok().contentType(jsonApi).body(compat.list(auth.projectContext(), Resource.of(resource), q).body)
    }

    @GetMapping("/{resource:posts|pages|legals|categories|cpt-entries}/{id}")
    suspend fun get(
        auth: Authentication,
        @PathVariable resource: String, @PathVariable id: String,
        @RequestParam("locale", required = false) locale: String?,
        @RequestHeader("X-Locale", required = false) xLocale: String?,
        @RequestHeader("Accept-Language", required = false) acceptLanguage: String?,
    ): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.ok().contentType(jsonApi).body(compat.get(auth.projectContext(), Resource.of(resource), id, locale ?: xLocale ?: acceptLanguage).body)
}
