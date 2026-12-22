package org.stuvvion.stuvgraph.observability.adapter.input.web

import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.content.adapter.input.web.Document
import org.stuvvion.stuvgraph.content.adapter.input.web.Resource
import org.stuvvion.stuvgraph.observability.application.ObservabilityService
import org.stuvvion.stuvgraph.observability.domain.LogFilter
import org.stuvvion.stuvgraph.observability.domain.Period
import org.stuvvion.stuvgraph.observability.domain.RequestLogView
import org.stuvvion.stuvgraph.observability.domain.StatusRange

/** Tráfico de la API del proyecto (habilidad `observability:read`; roles OWNER/ADMIN). `period`: `1h`, `24h`, `7d` o `30d`. */
@RestController
@RequestMapping("/api/v1/observability", produces = ["application/json", "application/vnd.api+json"])
class ObservabilityController(private val service: ObservabilityService) {

    private fun res(l: RequestLogView) = Resource("request-log", l.id.toString(), l)

    @GetMapping("/overview")
    suspend fun overview(auth: Authentication, @RequestParam(required = false) period: String?) =
        service.overview(auth.projectContext(), Period.of(period)).let { Document(Resource("observability-overview", it.period, it)) }

    @GetMapping("/logs")
    suspend fun logs(
        auth: Authentication,
        @RequestParam(required = false) period: String?, @RequestParam(required = false) status: String?, @RequestParam(required = false) method: String?,
        @RequestParam(required = false) route: String?, @RequestParam(name = "q", required = false) search: String?,
        @RequestParam(required = false) beforeId: Long?, @RequestParam(defaultValue = "50") limit: Int,
    ) = service.list(
        auth.projectContext(), Period.of(period),
        LogFilter(StatusRange.of(status), method?.ifBlank { null }, route?.ifBlank { null }, search?.ifBlank { null }, beforeId), limit,
    ).let { Document(it.items.map(::res), mapOf("nextBeforeId" to it.nextBeforeId)) }

    @GetMapping("/logs/{id}")
    suspend fun log(auth: Authentication, @PathVariable id: Long) = Document(res(service.find(auth.projectContext(), id)))
}
