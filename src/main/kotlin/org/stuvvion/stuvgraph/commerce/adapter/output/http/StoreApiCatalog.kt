package org.stuvvion.stuvgraph.commerce.adapter.output.http

import io.netty.channel.ChannelOption
import java.time.Duration
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientException
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.client.awaitBody
import org.springframework.web.util.UriBuilder
import org.stuvvion.stuvgraph.commerce.application.CommerceCatalog
import org.stuvvion.stuvgraph.commerce.application.CommerceProduct
import org.stuvvion.stuvgraph.commerce.application.CommerceProductPage
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException
import org.stuvvion.stuvgraph.studio.domain.CommerceSettings
import reactor.netty.http.client.HttpClient

/** `GET /store/v1/products` de StuvCommerce. La dirección la fija la plataforma, nunca el proyecto. */
class StoreApiCatalog(baseUrl: String) : CommerceCatalog {
    private val log = LoggerFactory.getLogger(javaClass)
    private val web = WebClient.builder().baseUrl(baseUrl.trimEnd('/')).clientConnector(
        ReactorClientHttpConnector(HttpClient.create().option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 3000).responseTimeout(Duration.ofSeconds(8))),
    ).build()

    private data class Image(val url: String? = null)
    private data class Product(
        val id: String, val slug: String, val name: String, val brand: String? = null, val currency: String,
        val priceCents: Long, val maxPriceCents: Long, val image: Image? = null, val available: Boolean = false, val sku: String? = null,
    )
    private data class Page(val items: List<Product> = emptyList(), val nextPage: Int? = null)

    override suspend fun search(storeKey: String, query: String?, page: Int) = read(storeKey) {
        // Como variable y no pegado en la dirección: así los «&», «+» o «{» del texto buscado llegan enteros.
        if (query == null) queryParam("page", page).build() else queryParam("page", page).queryParam("query", "{query}").build(query)
    }

    override suspend fun byIds(storeKey: String, ids: List<UUID>) = read(storeKey) { queryParam("ids", ids.joinToString(",")).build() }.items

    private suspend fun read(storeKey: String, uri: UriBuilder.() -> java.net.URI): CommerceProductPage = try {
        val page = web.get().uri { it.path("/store/v1/products").uri() }.header("X-Store-Key", storeKey).retrieve().awaitBody<Page>()
        CommerceProductPage(page.items.map { CommerceProduct(it.id, it.slug, it.name, it.brand, it.currency, it.priceCents, it.maxPriceCents, it.image?.url, it.available, it.sku) }, page.nextPage)
    } catch (e: WebClientResponseException) {
        if (e.statusCode.value() in setOf(401, 403)) throw InvalidInputException("store key rejected", mapOf(CommerceSettings.STORE_KEY to "StuvCommerce does not accept this key"))
        unavailable(e)
    } catch (e: WebClientException) {
        unavailable(e)
    }

    private fun unavailable(e: Exception): Nothing {
        log.warn("StuvCommerce catalog unavailable: {}", e.message)
        throw UpstreamUnavailableException("StuvCommerce is not available right now")
    }
}
