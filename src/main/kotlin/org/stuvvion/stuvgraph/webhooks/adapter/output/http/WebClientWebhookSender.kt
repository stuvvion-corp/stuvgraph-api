package org.stuvvion.stuvgraph.webhooks.adapter.output.http

import io.netty.channel.ChannelOption
import io.netty.resolver.AddressResolver
import io.netty.resolver.AddressResolverGroup
import io.netty.resolver.InetNameResolver
import io.netty.util.concurrent.EventExecutor
import io.netty.util.concurrent.Promise
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.time.Duration
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.web.reactive.function.client.WebClient
import org.stuvvion.stuvgraph.webhooks.application.WebhookSender
import org.stuvvion.stuvgraph.webhooks.domain.WebhookUrlPolicy
import reactor.netty.http.client.HttpClient

/**
 * Cliente HTTP de webhooks: 5 s de conexión, 10 s de respuesta (como el CMS PHP), sin seguir redirecciones y con un
 * resolvedor DNS que rechaza nombres que resuelven a direcciones internas (comprobado en el momento de conectar).
 */
class WebClientWebhookSender(allowPrivateTargets: Boolean = false) : WebhookSender {
    private val web = WebClient.builder().clientConnector(
        ReactorClientHttpConnector(
            HttpClient.create()
                .resolver(PublicOnlyResolverGroup(allowPrivateTargets))
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000)
                .responseTimeout(Duration.ofSeconds(10))
                .followRedirect(false),
        ),
    ).build()

    override suspend fun post(url: String, headers: Map<String, String>, body: ByteArray): Int =
        web.post().uri(url).headers { h -> headers.forEach { (k, v) -> h.set(k, v) } }.bodyValue(body)
            .exchangeToMono { resp -> resp.releaseBody().thenReturn(resp.statusCode().value()) }
            .awaitSingle()
}

class PublicOnlyResolverGroup(private val allowPrivate: Boolean) : AddressResolverGroup<InetSocketAddress>() {
    override fun newResolver(executor: EventExecutor): AddressResolver<InetSocketAddress> = PublicOnlyNameResolver(executor, allowPrivate).asAddressResolver()
}

class PublicOnlyNameResolver(executor: EventExecutor, private val allowPrivate: Boolean) : InetNameResolver(executor) {
    private fun lookup(host: String): List<InetAddress> {
        val all = InetAddress.getAllByName(host).toList()
        if (!allowPrivate && all.any { !WebhookUrlPolicy.isPublic(it) }) throw UnknownHostException("$host resolves to a non-public address")
        return all
    }

    override fun doResolve(inetHost: String, promise: Promise<InetAddress>) {
        runCatching { lookup(inetHost).first() }.fold({ promise.setSuccess(it) }, { promise.setFailure(it) })
    }

    override fun doResolveAll(inetHost: String, promise: Promise<List<InetAddress>>) {
        runCatching { lookup(inetHost) }.fold({ promise.setSuccess(it) }, { promise.setFailure(it) })
    }
}
