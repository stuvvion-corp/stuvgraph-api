package org.stuvvion.stuvgraph.observability.adapter.input.web

import java.time.Clock
import java.util.UUID
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.security.core.context.ReactiveSecurityContextHolder
import org.springframework.web.ErrorResponse
import org.springframework.web.reactive.HandlerMapping
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import org.springframework.web.util.pattern.PathPattern
import org.stuvvion.stuvgraph.access.adapter.input.web.ProjectAuthentication
import org.stuvvion.stuvgraph.observability.application.RequestLogBuffer
import org.stuvvion.stuvgraph.observability.domain.RequestLog
import reactor.core.publisher.Mono

/**
 * Registra las peticiones hechas con clave API (el consumo del cliente; el panel no cuenta). Va después de la seguridad, que es
 * quien identifica el proyecto: una credencial inválida (401) no pertenece a ninguno y no se registra.
 */
@Order(Ordered.LOWEST_PRECEDENCE)
class RequestLogFilter(private val buffer: RequestLogBuffer, private val clock: Clock) : WebFilter {

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val requestId = UUID.randomUUID()
        val start = System.nanoTime()
        return ReactiveSecurityContextHolder.getContext()
            .mapNotNull<ProjectAuthentication> { it.authentication as? ProjectAuthentication }
            .filter { it!!.context.actor.startsWith(API_KEY) }
            .map { java.util.Optional.of(it!!) }.defaultIfEmpty(java.util.Optional.empty())
            .flatMap { auth ->
                if (auth.isEmpty) return@flatMap chain.filter(exchange)
                exchange.response.headers.set("X-Request-Id", requestId.toString())
                var failure: Throwable? = null
                chain.filter(exchange).doOnError { failure = it }.doFinally {
                    runCatching { buffer.record(entry(exchange, auth.get(), requestId, start, failure)) }
                }
            }
    }

    private fun entry(ex: ServerWebExchange, auth: ProjectAuthentication, requestId: UUID, start: Long, failure: Throwable?): RequestLog {
        val path = ex.request.path.value()
        val route = ex.getAttribute<PathPattern>(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)?.patternString ?: if (path == "/graphql") path else UNMATCHED
        val status = when (failure) {
            null -> ex.response.statusCode?.value() ?: 200
            is ErrorResponse -> failure.statusCode.value()
            else -> 500
        }
        return RequestLog(
            requestId, auth.context.projectId, runCatching { UUID.fromString(auth.context.actor.removePrefix(API_KEY)) }.getOrNull(),
            ex.request.method.name().take(8), route.take(200), path.take(500), status, ((System.nanoTime() - start) / 1_000_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            ex.response.headers.contentLength.coerceAtLeast(0), ex.request.headers.getFirst("User-Agent")?.replace("\u0000", "")?.take(255),
            failure?.javaClass?.simpleName?.take(200), clock.instant(),
        )
    }

    private companion object {
        const val API_KEY = "api-key:"
        const val UNMATCHED = "(sin ruta)"
    }
}
