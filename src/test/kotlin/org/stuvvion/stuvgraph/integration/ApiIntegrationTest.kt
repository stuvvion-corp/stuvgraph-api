package org.stuvvion.stuvgraph.integration

import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.document.Document
import org.springframework.ai.embedding.Embedding
import org.springframework.ai.embedding.EmbeddingModel
import org.springframework.ai.embedding.EmbeddingRequest
import org.springframework.ai.embedding.EmbeddingResponse
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.http.MediaType
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.transaction.reactive.TransactionalOperator
import org.stuvvion.stuvgraph.access.adapter.output.security.HmacStudioTokenIssuer
import org.stuvvion.stuvgraph.access.application.SsoIdentity
import org.stuvvion.stuvgraph.access.domain.ApiKeyHasher
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.ai.application.AiBatchService
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.editorial.adapter.output.persistence.ReactiveUnitOfWork
import org.stuvvion.stuvgraph.observability.application.VariantEventBuffer
import org.stuvvion.stuvgraph.outbox.application.OutboxRelay
import org.stuvvion.stuvgraph.webhooks.application.WebhookDispatcher
import org.stuvvion.stuvgraph.webhooks.domain.WebhookSignature
import java.util.concurrent.CopyOnWriteArrayList
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/** API completa contra PostgreSQL 17 + pgvector reales. Bedrock se sustituye por modelos deterministas (sin red ni coste). */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.ai.model.chat=none", "spring.ai.model.embedding=none",
        "stuvgraph.management.enabled=false", "stuvgraph.security.jwks-uri=http://localhost:1/jwks",
        "stuvgraph.outbox.relay-delay-ms=600000", "stuvgraph.ai.jobs-delay-ms=600000", "stuvgraph.scheduling.publish-delay-ms=600000",
        "stuvgraph.webhooks.dispatch-delay-ms=600000", "stuvgraph.webhooks.allow-private-targets=true",
        "stuvgraph.security.encryption-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
    ],
)
class ApiIntegrationTest {

    companion object {
        val pg = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres")).apply { start() }

        @JvmStatic @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            r.add("DB_HOST") { pg.host }; r.add("DB_PORT") { pg.firstMappedPort }; r.add("DB_NAME") { pg.databaseName }
            r.add("DB_USER") { pg.username }; r.add("DB_PASSWORD") { pg.password }
            r.add("stuvgraph.commerce.base-url") { "http://localhost:${store.port()}" }
        }

        /** Tienda de StuvCommerce de mentira: guarda lo que le piden y solo acepta [STORE_KEY]. */
        const val STORE_KEY = "sck_abcdefghijklmnopqrstuvwxyz"
        val storeQueries = CopyOnWriteArrayList<String>()
        private val store = HttpServer.create().port(0).route { r ->
            r.get("/store/v1/products") { req, res ->
                storeQueries += URLDecoder.decode(req.uri().substringAfter('?'), Charsets.UTF_8)
                if (req.requestHeaders()["X-Store-Key"] != STORE_KEY) res.status(401).send()
                else res.header("Content-Type", "application/json").sendString(Mono.just(
                    """{"items":[{"id":"0b7f6a52-7f0e-4a5e-9d3c-1c2d3e4f5a6b","slug":"taza","name":"Taza","brand":null,"currency":"USD","priceCents":1250,"maxPriceCents":1500,
                       "compareAtCents":null,"image":{"url":"https://cdn.example/taza.webp","alt":"Taza"},"variantCount":2,"available":true,"sku":"TZ-1"}],"nextPage":2}"""))
            }
        }.bindNow()
    }

    @TestConfiguration
    class FakeBedrock {
        /** Responde con JSON si el prompt lo pide; si no, eco corto. */
        @Bean fun chatModel(): ChatModel = object : ChatModel {
            override fun call(prompt: Prompt): ChatResponse {
                val system = prompt.instructions.first().text.orEmpty()
                val text = if ("JSON" in system) """{"title":"Título SEO","description":"Descripción","slug":"titulo-seo","keywords":["cms"]}""" else "Texto generado"
                return ChatResponse(listOf(Generation(AssistantMessage(text))))
            }
        }

        /** Bolsa de palabras con hash en 1024 dimensiones: textos con palabras comunes quedan cerca. */
        @Bean fun embeddingModel(): EmbeddingModel = object : EmbeddingModel {
            fun vec(t: String) = FloatArray(1024).also { v -> t.lowercase().split(Regex("\\W+")).filter { it.length > 2 }.forEach { w -> v[abs(w.hashCode()) % 1024] += 1f } }
            override fun call(request: EmbeddingRequest) = EmbeddingResponse(request.instructions.mapIndexed { i, t -> Embedding(vec(t), i) })
            override fun embed(document: Document) = vec(document.text.orEmpty())
        }
    }

    @Value("\${local.server.port}") var port: Int = 0
    @Autowired lateinit var db: DatabaseClient
    @Autowired lateinit var relay: OutboxRelay
    @Autowired lateinit var webhookDispatcher: WebhookDispatcher

    @Autowired lateinit var tokens: HmacStudioTokenIssuer
    @Autowired lateinit var content: ContentService
    @Autowired lateinit var tx: TransactionalOperator
    @Autowired lateinit var batch: AiBatchService
    @Autowired lateinit var variantEvents: VariantEventBuffer

    private lateinit var web: WebTestClient
    private val adminKey = "cms_live_" + "A".repeat(40)
    private val readerKey = "cms_live_" + "B".repeat(40)
    private val otherKey = "cms_live_" + "C".repeat(40)
    /** Proyecto aparte para vista previa y MCP: sus eventos no llegan a los webhooks de las otras pruebas. */
    private val ownerKey = "cms_live_" + "D".repeat(40)
    private val siteKey = "cms_live_" + "E".repeat(40)

    @BeforeAll
    fun seed() = runBlocking {
        web = WebTestClient.bindToServer().baseUrl("http://localhost:$port").build()
        val org = UUID.randomUUID()
        val p1 = insertProject(org, "uno"); val p2 = insertProject(UUID.randomUUID(), "dos")
        insertKey(p1, adminKey, arrayOf("*")); insertKey(p1, readerKey, arrayOf("entries:read", "content-types:read")); insertKey(p2, otherKey, arrayOf("*"))
        val p3 = insertProject(UUID.randomUUID(), "tres")
        insertKey(p3, ownerKey, arrayOf("*")); insertKey(p3, siteKey, arrayOf("entries:read", "content-types:read"))
    }

    private suspend fun insertProject(org: UUID, slug: String): UUID =
        db.sql("INSERT INTO projects (organization_id, name, slug, locales) VALUES (:o, :n, :s, ARRAY['es','en']) RETURNING id")
            .bind("o", org).bind("n", slug).bind("s", slug).map { r, _ -> r.get("id", UUID::class.java)!! }.one().awaitSingle()

    private suspend fun insertKey(project: UUID, plain: String, abilities: Array<String>) {
        db.sql("INSERT INTO api_keys (project_id, name, environment, key_prefix, token_hash, abilities) VALUES (:p, 'k', 'live', :pre, :h, :a)")
            .bind("p", project).bind("pre", plain.take(16)).bind("h", ApiKeyHasher.hash(plain)).bind("a", abilities).fetch().rowsUpdated().awaitSingle()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <S : WebTestClient.RequestHeadersSpec<*>> S.key(k: String): S = header("Authorization", "Bearer $k") as S

    @Test
    fun `full content flow over REST and GraphQL with isolation, visibility and AI`() {
        // Sin credencial → 401; health es público.
        web.get().uri("/api/v1/content-types").exchange().expectStatus().isUnauthorized
        web.get().uri("/actuator/health").exchange().expectStatus().isOk

        // Tipo con relaciones y validaciones.
        web.post().uri("/api/v1/content-types").key(adminKey).contentType(MediaType.APPLICATION_JSON).bodyValue(mapOf(
            "apiId" to "article", "name" to "Artículo",
            "fields" to listOf(
                mapOf("name" to "title", "type" to "TEXT", "required" to true, "localized" to true, "validation" to mapOf("maxLength" to 120)),
                mapOf("name" to "body", "type" to "MARKDOWN", "localized" to true),
                mapOf("name" to "related", "type" to "REFERENCE", "references" to listOf("article"), "many" to true),
            ),
        )).exchange().expectStatus().isCreated

        // Validación → 422 con errores por campo.
        web.post().uri("/api/v1/entries/article").key(adminKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("values" to mapOf("body" to "sin título"))).exchange()
            .expectStatus().isEqualTo(422).expectBody().jsonPath("$.errors['es.title']").isEqualTo("required")

        val id = web.post().uri("/api/v1/entries/article").key(adminKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("slug" to "cms-headless", "values" to mapOf("title" to "Guía de CMS headless", "body" to "Un CMS headless entrega contenido por API REST y GraphQL")))
            .exchange().expectStatus().isCreated.expectBody(Map::class.java).returnResult().responseBody!!.let { ((it["data"] as Map<*, *>)["id"] as String) }

        // Traducción parcial en inglés con caída al español campo a campo.
        web.patch().uri("/api/v1/entries/article/$id").key(adminKey).header("X-Locale", "en").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("values" to mapOf("title" to "Headless CMS guide"))).exchange().expectStatus().isOk

        // Borrador invisible para la clave de lectura, visible tras publicar.
        web.get().uri("/api/v1/entries/article/cms-headless").key(readerKey).exchange().expectStatus().isNotFound
        web.post().uri("/api/v1/entries/article/$id/publish").key(adminKey).exchange().expectStatus().isOk
        web.get().uri("/api/v1/entries/article/cms-headless").key(readerKey).header("Accept-Language", "en-US,en;q=0.9").exchange()
            .expectStatus().isOk.expectBody()
            .jsonPath("$.data.attributes.values.title").isEqualTo("Headless CMS guide")
            .jsonPath("$.data.attributes.values.body").isEqualTo("Un CMS headless entrega contenido por API REST y GraphQL")
            .jsonPath("$.data.attributes.locale").isEqualTo("en")

        // Aislamiento: otro proyecto no ve nada (404 uniforme) y no puede referenciar entradas ajenas.
        web.get().uri("/api/v1/entries/article/$id").key(otherKey).exchange().expectStatus().isNotFound

        // GraphQL: misma visibilidad; mutación y versiones.
        web.post().uri("/graphql").key(readerKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("query" to """{ entries(type: "article") { total items { slug values } } }""")).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.entries.total").isEqualTo(1).jsonPath("$.data.entries.items[0].slug").isEqualTo("cms-headless")
        web.post().uri("/graphql").key(adminKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("query" to """mutation { createEntry(type: "article", slug: "segunda", values: {title: "Segunda", related: ["$id"]}) { id status } }""")).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.createEntry.status").isEqualTo("DRAFT")
        web.post().uri("/graphql").key(adminKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("query" to """{ entry(type: "article", idOrSlug: "segunda") { references(field: "related") { slug } } entryVersions(id: "$id") { version } }""")).exchange()
            .expectStatus().isOk.expectBody()
            .jsonPath("$.data.entry.references[0].slug").isEqualTo("cms-headless")
            .jsonPath("$.data.entryVersions.length()").isEqualTo(3)
        web.post().uri("/graphql").key(otherKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("query" to """{ entry(type: "article", idOrSlug: "$id") { id } }""")).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.entry").isEmpty()

        // IA: SEO estructurado (requiere ai:use: la clave de lectura no lo tiene).
        web.post().uri("/api/v1/ai/seo").key(readerKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("title" to "t", "body" to "b")).exchange().expectStatus().isForbidden
        web.post().uri("/api/v1/ai/seo").key(adminKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("title" to "Guía", "body" to "Contenido")).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.result.slug").isEqualTo("titulo-seo").jsonPath("$.generationId").exists()

        // Embeddings vía outbox + búsqueda semántica (pgvector) sobre lo publicado.
        runBlocking { repeat(3) { relay.relayOnce() } }
        val stored = runBlocking { db.sql("SELECT count(*) AS c FROM entry_embeddings").map { r, _ -> r.get("c", java.lang.Long::class.java)!!.toLong() }.one().awaitSingle() }
        assertTrue(stored >= 1, "published entry was embedded")
        web.get().uri("/api/v1/search?q=contenido por API GraphQL&type=article").key(adminKey).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data[0].id").isEqualTo(id).jsonPath("$.data.length()").isEqualTo(1)
        val generations = runBlocking { db.sql("SELECT count(*) AS c FROM ai_generations WHERE status = 'SUCCEEDED'").map { r, _ -> r.get("c", java.lang.Long::class.java)!!.toLong() }.one().awaitSingle() }
        assertEquals(true, generations >= 3, "SEO + indexing + search are recorded for quota and billing")
    }

    @Test
    fun `webhooks are created with a one-time secret, fan out from the outbox and arrive signed`() {
        val received = CopyOnWriteArrayList<Pair<Map<String, String>, ByteArray>>()
        val server = HttpServer.create().port(0).route { r ->
            r.post("/hook") { req, res ->
                req.receive().aggregate().asByteArray().doOnNext { body ->
                    received += req.requestHeaders().entries().associate { it.key.lowercase() to it.value } to body
                }.then(res.status(204).send())
            }
        }.bindNow()
        try {
            web.post().uri("/api/v1/webhooks").key(readerKey).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(mapOf("name" to "x", "url" to "http://localhost:${server.port()}/hook", "events" to listOf("entry.*")))
                .exchange().expectStatus().isForbidden
            val created = web.post().uri("/api/v1/webhooks").key(adminKey).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(mapOf("name" to "Sitio", "url" to "http://localhost:${server.port()}/hook", "events" to listOf("entry.*")))
                .exchange().expectStatus().isCreated.expectBody(Map::class.java).returnResult().responseBody!!["data"] as Map<*, *>
            val hookId = created["id"] as String
            val secret = (created["attributes"] as Map<*, *>)["secret"] as String
            web.get().uri("/api/v1/webhooks/$hookId").key(adminKey).exchange().expectStatus().isOk.expectBody().jsonPath("$.data.attributes.secret").doesNotExist()
            web.get().uri("/api/v1/webhooks/$hookId").key(otherKey).exchange().expectStatus().isNotFound
            val stored = runBlocking { db.sql("SELECT secret_enc FROM webhooks WHERE id = :id").bind("id", UUID.fromString(hookId)).map { r, _ -> r.get("secret_enc", String::class.java)!! }.one().awaitSingle() }
            assertTrue(stored.startsWith("v1:") && secret !in stored, "secret is encrypted at rest")

            web.post().uri("/api/v1/webhooks/$hookId/test").key(adminKey).exchange().expectStatus().isOk.expectBody().jsonPath("$.data.attributes.delivered").isEqualTo(true)

            web.post().uri("/api/v1/content-types").key(adminKey).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(mapOf("apiId" to "note", "name" to "Nota", "fields" to listOf(mapOf("name" to "title", "type" to "TEXT"))))
                .exchange().expectStatus().isCreated
            web.post().uri("/api/v1/entries/note").key(adminKey).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(mapOf("values" to mapOf("title" to "Hola"))).exchange().expectStatus().isCreated
            runBlocking { repeat(3) { relay.relayOnce() }; repeat(3) { webhookDispatcher.dispatchOnce() } }

            val created2 = received.map { (h, b) -> h["x-cms-event"] to (h to b) }.filter { it.first == "entry.created" }
            assertEquals(1, created2.size, "one delivery per event, events: ${received.map { it.first["x-cms-event"] }}")
            val (headers, body) = created2.single().second
            assertEquals(WebhookSignature.hex(secret, body), headers["x-cms-signature"])
            web.get().uri("/api/v1/webhooks/$hookId/deliveries").key(adminKey).exchange().expectStatus().isOk
                .expectBody().jsonPath("$.data[0].attributes.delivered").isEqualTo(true)
        } finally {
            server.disposeNow()
        }
    }

    private fun json(path: String, key: String, body: Any, vararg headers: Pair<String, String>) =
        web.post().uri(path).key(key).contentType(MediaType.APPLICATION_JSON).headers { h -> headers.forEach { (k, v) -> h.set(k, v) } }.bodyValue(body).exchange()

    @Suppress("UNCHECKED_CAST")
    private fun draft(type: String, slug: String): String {
        json("/api/v1/content-types", ownerKey, mapOf("apiId" to type, "name" to type, "fields" to listOf(
            mapOf("name" to "title", "type" to "TEXT", "required" to true, "localized" to true), mapOf("name" to "body", "type" to "MARKDOWN", "localized" to true),
        ))).expectStatus().isCreated
        val r = json("/api/v1/entries/$type", ownerKey, mapOf("slug" to slug, "values" to mapOf("title" to "Borrador"))).expectStatus().isCreated.expectBody(Map::class.java).returnResult().responseBody!!
        return (r["data"] as Map<String, Any?>)["id"] as String
    }

    @Test
    fun `a preview token opens one draft to the site key, only in its project`() {
        val id = draft("landing", "nueva")
        json("/api/v1/entries/landing/$id/preview", siteKey, mapOf<String, Any>()).expectStatus().isForbidden
        val token = (json("/api/v1/entries/landing/$id/preview", ownerKey, mapOf("locale" to "es")).expectStatus().isOk
            .expectBody(Map::class.java).returnResult().responseBody!!["data"] as Map<*, *>)["token"] as String
        fun get(path: String, key: String, preview: String?) = web.get().uri(path).key(key).headers { h -> preview?.let { h.set("X-Preview-Token", it) } }.exchange()

        get("/api/v1/entries/landing/nueva", siteKey, null).expectStatus().isNotFound
        get("/api/v1/entries/landing/nueva", siteKey, token).expectStatus().isOk.expectBody().jsonPath("$.data.attributes.status").isEqualTo("DRAFT")
        get("/api/v1/entries/landing?filter[status]=published&filter[slug]=nueva", siteKey, token).expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(1)
        get("/api/v1/entries/landing?filter[slug]=nueva", siteKey, null).expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(0)
        json("/graphql", siteKey, mapOf("query" to """{ entry(type: "landing", idOrSlug: "nueva") { status } }"""), "X-Preview-Token" to token)
            .expectStatus().isOk.expectBody().jsonPath("$.data.entry.status").isEqualTo("DRAFT")
        get("/api/v1/entries/landing/nueva", otherKey, token).expectStatus().isUnauthorized
        get("/api/v1/entries/landing/nueva", siteKey, "x.y.z").expectStatus().isUnauthorized
        web.get().uri("/api/v1/entries/landing/nueva").header("X-Preview-Token", token).exchange().expectStatus().isUnauthorized
        // El token no sirve como credencial.
        get("/api/v1/entries/landing/nueva", token, null).expectStatus().isUnauthorized

        json("/graphql", ownerKey, mapOf("query" to """mutation { createEntryPreview(type: "landing", id: "$id") { token url expiresAt } }"""))
            .expectStatus().isOk.expectBody().jsonPath("$.data.createEntryPreview.token").exists().jsonPath("$.data.createEntryPreview.url").isEmpty()
    }

    // ------------------------------------------------------------------ MCP
    private fun mcp(key: String, method: String, params: Map<String, Any?> = emptyMap(), vararg override: Pair<String, String>): WebTestClient.ResponseSpec {
        val meta = mapOf("io.modelcontextprotocol/protocolVersion" to "2026-07-28", "io.modelcontextprotocol/clientCapabilities" to emptyMap<String, Any>())
        val headers = linkedMapOf("Accept" to "application/json, text/event-stream", "MCP-Protocol-Version" to "2026-07-28", "Mcp-Method" to method)
        (params["name"] as? String)?.let { headers["Mcp-Name"] = it }
        headers += override
        return json("/api/v1/mcp", key, mapOf("jsonrpc" to "2.0", "id" to 1, "method" to method, "params" to params + ("_meta" to meta)), *headers.toList().toTypedArray())
    }
    private fun tool(key: String, name: String, vararg args: Pair<String, Any?>) = mcp(key, "tools/call", mapOf("name" to name, "arguments" to mapOf(*args))).expectStatus().isOk.expectBody()

    @Test
    fun `an assistant writes drafts over MCP with the permissions of its key`() {
        val id = draft("news", "primera")
        mcp(siteKey, "server/discover").expectStatus().isOk.expectBody()
            .jsonPath("$.result.resultType").isEqualTo("complete").jsonPath("$.result.supportedVersions[0]").isEqualTo("2026-07-28").jsonPath("$.result.cacheScope").isEqualTo("private")
        mcp(ownerKey, "tools/list").expectStatus().isOk.expectBody().jsonPath("$.result.tools.length()").isEqualTo(9)
        mcp(siteKey, "tools/list").expectStatus().isOk.expectBody().jsonPath("$.result.tools[*].name")
            .value<List<String>> { assertEquals(listOf("list_content_types", "get_content_type", "search_entries", "get_entry"), it) }

        tool(ownerKey, "get_content_type", "type" to "news").jsonPath("$.result.structuredContent.fields[0].name").isEqualTo("title").jsonPath("$.result.isError").isEqualTo(false)
        // Solo cambia lo enviado y sigue en borrador.
        tool(ownerKey, "update_entry", "type" to "news", "id" to id, "values" to mapOf("body" to "Texto"))
            .jsonPath("$.result.structuredContent.values.title").isEqualTo("Borrador").jsonPath("$.result.structuredContent.values.body").isEqualTo("Texto")
            .jsonPath("$.result.structuredContent.status").isEqualTo("DRAFT")
        tool(ownerKey, "create_entry", "type" to "news", "values" to mapOf("body" to "sin título"))
            .jsonPath("$.result.isError").isEqualTo(true).jsonPath("$.result.content[0].text").value<String> { assertTrue("es.title: required" in it, it) }
        tool(ownerKey, "search_entries", "type" to "news", "page" to "dos").jsonPath("$.result.isError").isEqualTo(true)
        tool(siteKey, "search_entries", "type" to "news").jsonPath("$.result.structuredContent.total").isEqualTo(0)
        // Herramienta no permitida a la clave = desconocida; otro proyecto no ve la entrada.
        tool(siteKey, "publish_entry", "type" to "news", "id" to id).jsonPath("$.error.code").isEqualTo(-32602)
        tool(otherKey, "get_entry", "type" to "news", "idOrSlug" to id).jsonPath("$.result.isError").isEqualTo(true)
        tool(ownerKey, "publish_entry", "type" to "news", "id" to id).jsonPath("$.result.structuredContent.status").isEqualTo("PUBLISHED")
        tool(siteKey, "search_entries", "type" to "news").jsonPath("$.result.structuredContent.entries[0].title").isEqualTo("Borrador")
    }

    @Test
    fun `MCP follows the current revision and still serves clients that initialize`() {
        mcp(ownerKey, "tools/list", emptyMap(), "Mcp-Method" to "tools/call").expectStatus().isBadRequest.expectBody().jsonPath("$.error.code").isEqualTo(-32020).jsonPath("$.id").isEqualTo(1)
        mcp(ownerKey, "tools/list", emptyMap(), "MCP-Protocol-Version" to "2025-11-25").expectStatus().isBadRequest.expectBody().jsonPath("$.error.code").isEqualTo(-32020)
        mcp(ownerKey, "resources/list").expectStatus().isNotFound.expectBody().jsonPath("$.error.code").isEqualTo(-32601)
        val old = mapOf("jsonrpc" to "2.0", "id" to "a", "method" to "initialize", "params" to mapOf("protocolVersion" to "2025-06-18", "capabilities" to emptyMap<String, Any>()))
        json("/api/v1/mcp", ownerKey, old).expectStatus().isOk.expectBody().jsonPath("$.result.protocolVersion").isEqualTo("2025-06-18").jsonPath("$.result.serverInfo.name").isEqualTo("stuvgraph")
        json("/api/v1/mcp", ownerKey, mapOf("jsonrpc" to "2.0", "method" to "notifications/initialized")).expectStatus().isAccepted.expectBody().isEmpty
        json("/api/v1/mcp", ownerKey, mapOf("jsonrpc" to "2.0", "id" to 2, "method" to "tools/list"), "MCP-Protocol-Version" to "2025-06-18")
            .expectStatus().isOk.expectBody().jsonPath("$.result.tools.length()").isEqualTo(9).jsonPath("$.result.resultType").doesNotExist()
        json("/api/v1/mcp", ownerKey, old, "MCP-Protocol-Version" to "1900-01-01").expectStatus().isBadRequest.expectBody().jsonPath("$.error.code").isEqualTo(-32022).jsonPath("$.error.data.supported[0]").isEqualTo("2026-07-28")
        json("/api/v1/mcp", ownerKey, "no es json").expectStatus().isBadRequest.expectBody().jsonPath("$.error.code").isEqualTo(-32700)
        web.get().uri("/api/v1/mcp").key(ownerKey).exchange().expectStatus().isEqualTo(405)
        json("/api/v1/mcp", ownerKey, old, "Origin" to "https://atacante.test").expectStatus().isForbidden
        web.post().uri("/api/v1/mcp").contentType(MediaType.APPLICATION_JSON).bodyValue(old).exchange().expectStatus().isUnauthorized
    }

    @Test fun `public content is cacheable, conditional and opt in`() {
        val project = runBlocking { db.sql("SELECT id FROM projects WHERE slug = 'tres'").map { r, _ -> r.get("id", UUID::class.java)!! }.one().awaitSingle() }
        val fields = listOf(mapOf("name" to "title", "type" to "TEXT", "required" to true))
        web.post().uri("/api/v1/content-types").key(ownerKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("apiId" to "notice", "name" to "Aviso", "fields" to fields)).exchange().expectStatus().isCreated
        val id = web.post().uri("/api/v1/entries/notice").key(ownerKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("slug" to "hola", "values" to mapOf("title" to "Hola"))).exchange().expectStatus().isCreated
            .expectBody(Map::class.java).returnResult().responseBody!!.let { (it["data"] as Map<*, *>)["id"] as String }
        web.post().uri("/api/v1/entries/notice/$id/publish").key(ownerKey).exchange().expectStatus().isOk

        val url = "/api/v1/public/content/$project/notice/hola"
        web.get().uri(url).exchange().expectStatus().isNotFound
        web.put().uri("/api/v1/content-types/notice").key(ownerKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("name" to "Aviso", "fields" to fields, "publicRead" to true)).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.attributes.publicRead").isEqualTo(true)

        val etag = web.get().uri(url).header("Origin", "https://sitio.example").exchange().expectStatus().isOk
            .expectHeader().valueEquals("Access-Control-Allow-Origin", "*")
            .expectHeader().valueMatches("Cache-Control", ".*max-age=60.*public.*stale-while-revalidate=3600.*")
            .expectBody().jsonPath("$.data.attributes.values.title").isEqualTo("Hola").returnResult().responseHeaders.eTag!!
        web.get().uri(url).header("If-None-Match", etag).exchange().expectStatus().isNotModified
        web.get().uri("/api/v1/public/content/$project/notice?locale=fr").exchange().expectStatus().isEqualTo(422)
        web.post().uri(url).exchange().expectStatus().is4xxClientError
    }

    @Test fun `editorial flow over REST - pending changes, approvals, releases and comments`() {
        val org = UUID.randomUUID()
        val project = runBlocking { insertProject(org, "redaccion") }
        val reader = "cms_live_" + "F".repeat(40)
        runBlocking { insertKey(project, reader, arrayOf("entries:read", "content-types:read")) }
        fun person(name: String, role: String) = tokens.issue(SsoIdentity(UUID.randomUUID(), "$name@example.test", name, role, org, "org", "Org")).token
        val owner = person("Olga", "OWNER"); val editor = person("Edu", "EDITOR")
        fun post(path: String, who: String, body: Any = emptyMap<String, Any>()) = json("/api/v1$path", who, body)
        fun WebTestClient.ResponseSpec.data() = expectStatus().is2xxSuccessful.expectBody(Map::class.java).returnResult().responseBody!!["data"]
        fun create(slug: String) = (post("/entries/news", owner, mapOf("slug" to slug, "values" to mapOf("title" to "original $slug"))).data() as Map<*, *>)["id"] as String
        fun title(id: String) = web.get().uri("/api/v1/entries/news/$id").key(reader).exchange().expectStatus().isOk.expectBody().jsonPath("$.data.attributes.values.title")

        post("/content-types", owner, mapOf("apiId" to "news", "name" to "Noticias", "fields" to listOf(mapOf("name" to "title", "type" to "TEXT", "required" to true)))).data()
        val a = create("a"); val b = create("b")
        post("/entries/news/$a/publish", owner).data()

        // Cambios pendientes: el lector sigue viendo (y encontrando) lo publicado.
        web.patch().uri("/api/v1/entries/news/$a").key(editor).contentType(MediaType.APPLICATION_JSON).bodyValue(mapOf("values" to mapOf("title" to "embargado"), "pending" to true)).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.attributes.pendingChanges").isEqualTo(true).jsonPath("$.data.attributes.status").isEqualTo("PUBLISHED")
        title(a).isEqualTo("original a")
        fun found(word: String, who: String) = web.get().uri("/api/v1/entries/news?filter[search]={w}", word).key(who).exchange().expectStatus().isOk.expectBody().jsonPath("$.meta.page.total")
        found("embargado", reader).isEqualTo(0); found("original", reader).isEqualTo(1); found("embargado", owner).isEqualTo(1)

        // Etapas: solo un administrador las define; después nadie publica sin aprobación.
        val stages = mapOf("stages" to listOf(mapOf("key" to "legal", "name" to "Legal", "role" to "ADMIN")))
        web.put().uri("/api/v1/workflow").key(editor).contentType(MediaType.APPLICATION_JSON).bodyValue(stages).exchange().expectStatus().isForbidden
        web.put().uri("/api/v1/workflow").key(owner).contentType(MediaType.APPLICATION_JSON).bodyValue(stages).exchange().expectStatus().isOk
        post("/entries/news/$a/publish", owner).expectStatus().isEqualTo(409)

        // Grupo: con una entrada sin aprobar no sale ninguna.
        val release = (post("/releases", owner, mapOf("name" to "Campaña")).data() as Map<*, *>)["id"] as String
        post("/releases/$release/entries", editor, mapOf("entryId" to a)).data()
        post("/releases/$release/entries", editor, mapOf("entryId" to b)).data()
        post("/releases/$release/publish", owner).expectStatus().isEqualTo(422).expectBody().jsonPath("$.errors['$b']").exists()
        post("/entries/news/$b/status", editor, mapOf("status" to "IN_REVIEW")).data()
        for (id in listOf(a, b)) {
            val progress = web.get().uri("/api/v1/entries/news/$id/approvals").key(editor).exchange().data() as Map<*, *>
            assertEquals(false, progress["canDecide"])
            val decision = mapOf("decision" to "APPROVED", "version" to progress["version"])
            post("/entries/news/$id/approvals", editor, decision).expectStatus().isForbidden
            post("/entries/news/$id/approvals", owner, decision).expectStatus().isOk.expectBody().jsonPath("$.data.canPublish").isEqualTo(true).jsonPath("$.data.stages[0].approval.by").isEqualTo("Olga")
        }
        post("/releases/$release/publish", owner).expectStatus().isOk.expectBody().jsonPath("$.data.status").isEqualTo("PUBLISHED").jsonPath("$.data.entryCount").isEqualTo(2)
        title(a).isEqualTo("embargado"); title(b).isEqualTo("original b")
        post("/releases/$release/publish", owner).expectStatus().isEqualTo(409)

        // Comentarios: visibles para el equipo, nunca con una clave de lectura.
        val comment = (post("/entries/news/$a/comments", editor, mapOf("body" to "Revisar titular", "field" to "title")).data() as Map<*, *>)["id"] as String
        web.patch().uri("/api/v1/comments/$comment").key(owner).contentType(MediaType.APPLICATION_JSON).bodyValue(mapOf("resolved" to true)).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.resolved").isEqualTo(true).jsonPath("$.data.author").isEqualTo("Edu").jsonPath("$.data.mine").isEqualTo(false)
        web.get().uri("/api/v1/entries/news/$a/comments").key(reader).exchange().expectStatus().isForbidden
    }

    @Test fun `a unit of work that fails leaves nothing published`() = runBlocking<Unit> {
        val org = UUID.randomUUID()
        val ctx = ProjectContext(insertProject(org, "atomico"), org, "test", setOf("*"))
        content.createType(ctx, CreateTypeCommand("note", "Nota", fields = listOf(FieldDefinition("title", type = FieldType.TEXT))))
        val e = content.createEntry(ctx, "note", SaveEntryCommand(null, null, mapOf("title" to "x"), null))
        runCatching { ReactiveUnitOfWork(tx).run<Unit> { content.publish(ctx, e.id, null); error("falla la segunda entrada") } }
        assertEquals(EntryStatus.DRAFT, content.getEntryById(ctx, e.id).status)
    }

    /** Proyecto nuevo con una clave de todo permitido, y un tipo público con una entrada publicada. */
    private fun landing(slug: String, key: String): Pair<UUID, String> {
        val project = runBlocking { insertProject(UUID.randomUUID(), slug).also { insertKey(it, key, arrayOf("*")) } }
        val fields = listOf(mapOf("name" to "title", "type" to "TEXT", "required" to true, "localized" to true), mapOf("name" to "body", "type" to "RICH_TEXT", "localized" to true))
        json("/api/v1/content-types", key, mapOf("apiId" to "landing", "name" to "Landing", "fields" to fields)).expectStatus().isCreated
        web.put().uri("/api/v1/content-types/landing").key(key).contentType(MediaType.APPLICATION_JSON).bodyValue(mapOf("name" to "Landing", "fields" to fields, "publicRead" to true)).exchange().expectStatus().isOk
        val id = json("/api/v1/entries/landing", key, mapOf("slug" to "inicio", "values" to mapOf("title" to "Largo", "body" to "<p>Texto</p>"))).expectStatus().isCreated
            .expectBody(Map::class.java).returnResult().responseBody!!.let { (it["data"] as Map<*, *>)["id"] as String }
        json("/api/v1/entries/landing/$id/publish", key, emptyMap<String, Any>()).expectStatus().isOk
        return project to id
    }

    @Test fun `ai jobs propose in the background and apply on request`() {
        val key = "cms_live_" + "G".repeat(40)
        val (_, id) = landing("lotes", key)
        val job = json("/api/v1/ai/jobs", key, mapOf("kind" to "SEO", "contentType" to "landing")).expectStatus().isCreated
            .expectBody().jsonPath("$.data.running").isEqualTo(true).jsonPath("$.data.total").isEqualTo(1).returnResult()
            .let { String(it.responseBody!!).substringAfter("\"id\":\"").substringBefore('"') }
        runBlocking { assertEquals(1, batch.processNext()); assertEquals(0, batch.processNext()) }
        web.get().uri("/api/v1/ai/jobs/$job").key(key).exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.data.ready").isEqualTo(1).jsonPath("$.data.entries[0].changes[0].path").isEqualTo("seo.title").jsonPath("$.data.entries[0].changes[0].after").isEqualTo("Título SEO")
        web.get().uri("/api/v1/ai/jobs/$job").key(readerKey).exchange().expectStatus().isForbidden
        json("/api/v1/ai/jobs/$job/apply", key, mapOf("entryIds" to listOf(id))).expectStatus().isOk.expectBody().jsonPath("$.data.applied").isEqualTo(1)
        web.get().uri("/api/v1/entries/landing/$id").key(key).exchange().expectBody()
            .jsonPath("$.data.attributes.seo.description").isEqualTo("Descripción").jsonPath("$.data.attributes.pendingChanges").isEqualTo(true).jsonPath("$.data.attributes.values.title").isEqualTo("Largo")
        web.get().uri("/api/v1/ai/jobs").key(key).exchange().expectBody().jsonPath("$.data.length()").isEqualTo(1)
        web.delete().uri("/api/v1/ai/jobs/$job").key(key).exchange().expectStatus().isNoContent
    }

    @Test fun `experiments are delivered with public content and count what the browser reports`() {
        val key = "cms_live_" + "H".repeat(40)
        val (project, id) = landing("pruebas", key)
        fun body(name: String) = mapOf("entryId" to id, "name" to name, "goal" to mapOf("type" to "PATH", "value" to "/gracias"), "variants" to listOf(
            mapOf("key" to "original", "name" to "Original", "weight" to 50), mapOf("key" to "corto", "name" to "Corto", "weight" to 50, "values" to mapOf("es" to mapOf("title" to "Corto"))),
        ))
        fun create(name: String) = json("/api/v1/experiments", key, body(name)).expectStatus().isCreated.expectBody(Map::class.java).returnResult().responseBody!!.let { (it["data"] as Map<*, *>)["id"] as String }
        val x = create("Título"); val other = create("Otra")
        json("/api/v1/experiments/$x/start", key, emptyMap<String, Any>()).expectStatus().isOk.expectBody().jsonPath("$.data.status").isEqualTo("RUNNING")
        json("/api/v1/experiments/$other/start", key, emptyMap<String, Any>()).expectStatus().isEqualTo(409)
        web.get().uri("/api/v1/public/content/$project/landing/inicio").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.data.attributes.values.title").isEqualTo("Largo").jsonPath("$.meta.experiment.id").isEqualTo(x)
            .jsonPath("$.meta.experiment.variants[1].values.title").isEqualTo("Corto").jsonPath("$.meta.experiment.goal.type").isEqualTo("PATH")

        val site = json("/api/v1/observability/sites", key, mapOf("name" to "Sitio", "domain" to "tienda.example")).expectStatus().isCreated
            .expectBody().returnResult().let { String(it.responseBody!!).substringAfter("\"siteKey\":\"").substringBefore('"') }
        fun event(type: String, experiment: String, variant: String) = """{"type":"$type","path":"/","device":"mobile","experiment":"$experiment","variant":"$variant"}"""
        val events = listOf(event("exposure", x, "corto"), event("exposure", x, "corto"), event("conversion", x, "corto"), event("exposure", x, "original"),
            event("exposure", x, "inventada"), event("exposure", other, "corto"), event("exposure", "nada", "corto"))
        web.post().uri("/api/v1/public/observability/events").header("Origin", "https://www.tienda.example").contentType(MediaType.TEXT_PLAIN)
            .bodyValue("""{"site":"$site","events":[${events.joinToString(",")}]}""").exchange().expectStatus().isAccepted
        runBlocking { variantEvents.flush(); variantEvents.flush() }
        // El planificador vacía la misma cola cada 2 s: puede estar terminando de guardar lo que ya sacó.
        var result = ""
        for (i in 1..20) {
            result = String(web.get().uri("/api/v1/experiments/$x").key(key).exchange().expectBody().returnResult().responseBody!!)
            if ("\"exposures\":2" in result) break
            Thread.sleep(100)
        }
        assertTrue(""""key":"corto","exposures":2,"conversions":1,"rate":0.5""" in result, result)
        assertTrue(""""key":"original","exposures":1,"conversions":0""" in result && "inventada" !in result, result)
        web.get().uri("/api/v1/experiments/$other").key(key).exchange().expectBody().jsonPath("$.data.results[1].exposures").isEqualTo(0)

        json("/api/v1/experiments/$x/stop", key, mapOf("winner" to "corto")).expectStatus().isOk.expectBody().jsonPath("$.data.winner").isEqualTo("corto")
        web.get().uri("/api/v1/entries/landing/$id").key(key).exchange().expectBody().jsonPath("$.data.attributes.values.title").isEqualTo("Corto").jsonPath("$.data.attributes.pendingChanges").isEqualTo(true)
    }

    @Test
    fun `products of the connected store can be searched and resolved by id`() {
        val key = "cms_live_" + "S".repeat(40); val reader = "cms_live_" + "T".repeat(40)
        runBlocking { insertProject(UUID.randomUUID(), "tienda").let { insertKey(it, key, arrayOf("*")); insertKey(it, reader, arrayOf("entries:read")) } }
        fun products(query: String = "") = web.get().uri(URI("http://localhost:$port/api/v1/commerce/products$query")).key(reader).exchange()
        fun connect(storeKey: String, enabled: Boolean = true) = web.patch().uri("/api/v1/settings/integrations").key(key).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("stuvcommerce_enabled" to enabled, "stuvcommerce_store_key" to storeKey)).exchange()

        products().expectStatus().isEqualTo(409)
        connect("pk_live_otra").expectStatus().isEqualTo(422).expectBody().jsonPath("$.errors.stuvcommerce_store_key").exists()
        connect(STORE_KEY).expectStatus().isOk.expectBody().jsonPath("$.data.stuvcommerce_store_key").isEqualTo(STORE_KEY)

        products("?query=taza%20%26%20%7Bplato%7D&page=3").expectStatus().isOk.expectBody()
            .jsonPath("$.data[0].id").isEqualTo("0b7f6a52-7f0e-4a5e-9d3c-1c2d3e4f5a6b").jsonPath("$.data[0].attributes.imageUrl").isEqualTo("https://cdn.example/taza.webp")
            .jsonPath("$.data[0].attributes.priceCents").isEqualTo(1250).jsonPath("$.meta.nextPage").isEqualTo(2)
        assertEquals("page=3&query=taza & {plato}", storeQueries.last())
        val a = UUID.randomUUID(); val b = UUID.randomUUID()
        products("?ids=$b,$a,$b").expectStatus().isOk.expectBody().jsonPath("$.meta.nextPage").isEmpty
        assertEquals("ids=$b,$a", storeQueries.last())
        products("?ids=" + List(51) { UUID.randomUUID() }.joinToString(",")).expectStatus().isEqualTo(422)

        connect("sck_" + "x".repeat(30)).expectStatus().isOk
        products().expectStatus().isEqualTo(422).expectBody().jsonPath("$.errors.stuvcommerce_store_key").exists()
        connect(STORE_KEY, enabled = false).expectStatus().isOk
        products().expectStatus().isEqualTo(409)
    }
}
