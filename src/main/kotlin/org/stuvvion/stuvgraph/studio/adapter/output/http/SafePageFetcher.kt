package org.stuvvion.stuvgraph.studio.adapter.output.http

import io.netty.channel.ChannelOption
import java.net.URI
import java.time.Duration
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.http.HttpHeaders
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.web.reactive.function.client.WebClient
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.studio.application.FetchedPage
import org.stuvvion.stuvgraph.studio.application.PageFetcher
import org.stuvvion.stuvgraph.webhooks.adapter.output.http.PublicOnlyResolverGroup
import org.stuvvion.stuvgraph.webhooks.domain.WebhookUrlPolicy
import reactor.netty.http.client.HttpClient

/**
 * Descarga una página pública para la auditoría SEO. Protección SSRF: solo http(s) hacia direcciones públicas
 * (comprobado al resolver DNS), hasta 3 redirecciones validadas una a una, 10 s y 2 MB como máximo.
 */
class SafePageFetcher(private val allowPrivate: Boolean = false) : PageFetcher {
    private val maxBytes = 2 * 1024 * 1024
    private val web = WebClient.builder()
        .codecs { it.defaultCodecs().maxInMemorySize(maxBytes) }
        .clientConnector(
            ReactorClientHttpConnector(
                HttpClient.create()
                    .resolver(PublicOnlyResolverGroup(allowPrivate))
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000)
                    .responseTimeout(Duration.ofSeconds(10))
                    .followRedirect(false),
            ),
        ).build()

    override suspend fun fetch(url: String): FetchedPage {
        var current = check(url)
        val start = System.nanoTime()
        repeat(4) { hop ->
            val (status, location, body, headers) = web.get().uri(current)
                .header(HttpHeaders.USER_AGENT, "StuvGraph-SEO/1.0 (+https://stuvvion.com)")
                .header(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml")
                .exchangeToMono { resp ->
                    val code = resp.statusCode().value()
                    val loc = resp.headers().header(HttpHeaders.LOCATION).firstOrNull()
                    val h = resp.headers().asHttpHeaders().headerNames().associate { it.lowercase() to resp.headers().header(it).joinToString(", ") }
                    if (code in 300..399) resp.releaseBody().thenReturn(Fetched(code, loc, "", h))
                    else resp.bodyToMono(String::class.java).defaultIfEmpty("").map { Fetched(code, loc, it, h) }
                }.awaitSingle()
            if (status in 300..399 && location != null) {
                current = check(URI(current).resolve(location).toString())
            } else {
                return FetchedPage(status, body.take(maxBytes), current, (System.nanoTime() - start) / 1_000_000, headers, hop)
            }
        }
        throw IllegalStateException("too many redirects")
    }

    private data class Fetched(val status: Int, val location: String?, val body: String, val headers: Map<String, String>)

    private fun check(raw: String): String = try {
        val uri = URI(raw.trim())
        if (uri.scheme?.lowercase() == "http") {
            // La auditoría acepta http (sitios sin TLS); la política de webhooks exige https, se valida el resto igual.
            WebhookUrlPolicy.check("https" + raw.trim().substring(4), allowPrivate)
            raw.trim()
        } else WebhookUrlPolicy.check(raw, allowPrivate)
    } catch (e: InvalidInputException) {
        throw InvalidInputException(e.message ?: "invalid url", mapOf("url" to (e.message ?: "invalid url")))
    }
}
