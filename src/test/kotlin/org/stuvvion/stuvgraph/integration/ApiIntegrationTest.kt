package org.stuvvion.stuvgraph.integration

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
import org.stuvvion.stuvgraph.access.domain.ApiKeyHasher
import org.stuvvion.stuvgraph.outbox.application.OutboxRelay
import org.stuvvion.stuvgraph.webhooks.application.WebhookDispatcher
import org.stuvvion.stuvgraph.webhooks.domain.WebhookSignature
import java.util.concurrent.CopyOnWriteArrayList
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
        "stuvgraph.outbox.relay-delay-ms=600000", "stuvgraph.scheduling.publish-delay-ms=600000",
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
        }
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

    private lateinit var web: WebTestClient
    private val adminKey = "cms_live_" + "A".repeat(40)
    private val readerKey = "cms_live_" + "B".repeat(40)
    private val otherKey = "cms_live_" + "C".repeat(40)

    @BeforeAll
    fun seed() = runBlocking {
        web = WebTestClient.bindToServer().baseUrl("http://localhost:$port").build()
        val org = UUID.randomUUID()
        val p1 = insertProject(org, "uno"); val p2 = insertProject(UUID.randomUUID(), "dos")
        insertKey(p1, adminKey, arrayOf("*")); insertKey(p1, readerKey, arrayOf("entries:read", "content-types:read")); insertKey(p2, otherKey, arrayOf("*"))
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
}
