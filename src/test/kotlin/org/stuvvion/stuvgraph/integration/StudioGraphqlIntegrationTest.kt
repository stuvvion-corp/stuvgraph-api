package org.stuvvion.stuvgraph.integration

import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/** Módulos del panel por GraphQL (mismos permisos que REST) y forma del OpenAPI público. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(ApiIntegrationTest.FakeBedrock::class, WorkspaceIntegrationTest.FakeJwt::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.ai.model.chat=none", "spring.ai.model.embedding=none",
        "stuvgraph.management.enabled=false", "stuvgraph.security.jwks-uri=http://localhost:1/jwks",
        "stuvgraph.outbox.relay-delay-ms=600000", "stuvgraph.scheduling.publish-delay-ms=600000",
        "stuvgraph.webhooks.dispatch-delay-ms=600000",
        "stuvgraph.security.encryption-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "stuvgraph.docs.enabled=true", "springdoc.api-docs.enabled=true", "stuvgraph.docs.public-base-url=https://cms.example.com/v2",
    ],
)
class StudioGraphqlIntegrationTest {

    companion object {
        val pg = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres")).apply { start() }

        @JvmStatic @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            r.add("DB_HOST") { pg.host }; r.add("DB_PORT") { pg.firstMappedPort }; r.add("DB_NAME") { pg.databaseName }
            r.add("DB_USER") { pg.username }; r.add("DB_PASSWORD") { pg.password }
        }
    }

    @Value("\${local.server.port}") var port: Int = 0
    private lateinit var web: WebTestClient
    private val org = UUID.randomUUID()
    private val owner = "test|owner-1|$org|OWNER"
    private val editor = "test|editor-1|$org|EDITOR"
    private val stranger = "test|other|${UUID.randomUUID()}|OWNER"

    @BeforeAll fun init() { web = WebTestClient.bindToServer().baseUrl("http://localhost:$port").build() }

    private fun gql(token: String, query: String) = web.post().uri("/graphql").header("Authorization", "Bearer $token")
        .contentType(MediaType.APPLICATION_JSON).bodyValue(mapOf("query" to query)).exchange().expectStatus().isOk.expectBody()

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `an owner manages the project over GraphQL, others get the same limits as in REST`() {
        gql(owner, """mutation { createProject(input: {name: "Sitio", defaultLocale: "es", locales: ["en"]}) { slug locales } }""")
            .jsonPath("$.errors").doesNotExist().jsonPath("$.data.createProject.slug").isEqualTo("sitio").jsonPath("$.data.createProject.locales.length()").isEqualTo(2)
        gql(owner, "mutation { bootstrapContentTypes { apiId sortOrder } }").jsonPath("$.errors").doesNotExist().jsonPath("$.data.bootstrapContentTypes.length()").isEqualTo(4)

        val created = gql(owner, """mutation { createWebhook(input: {name: "Sitio", url: "https://hooks.example.com/x", events: ["entry.*"]}) { secret webhook { id active events environment } } }""")
            .jsonPath("$.errors").doesNotExist().returnResult().responseBody!!.toString(Charsets.UTF_8)
        assertTrue("whsec_" in created)
        val id = Regex("\"id\":\"([^\"]+)\"").find(created)!!.groupValues[1]
        gql(owner, """mutation { updateWebhook(id: "$id", input: {active: false}) { active name } }""").jsonPath("$.data.updateWebhook.active").isEqualTo(false).jsonPath("$.data.updateWebhook.name").isEqualTo("Sitio")
        // Las reglas de longitud de REST también se aplican aquí.
        gql(owner, """mutation { createWebhook(input: {name: "${"x".repeat(200)}", url: "https://hooks.example.com/x", events: ["entry.*"]}) { secret } }""")
            .jsonPath("$.errors[0].extensions.code").isEqualTo("validation_failed").jsonPath("$.errors[0].extensions.errors.name").exists()

        gql(owner, """mutation { updateSettings(section: "seo", values: {meta_title: "Hola", api_key: "s3cr3t"}) }""")
            .jsonPath("$.data.updateSettings.meta_title").isEqualTo("Hola").jsonPath("$.data.updateSettings.api_key_configured").isEqualTo(true).jsonPath("$.data.updateSettings.api_key").isEqualTo("")
        gql(owner, "mutation { runBackup { id sizeBytes types } detectInsights { id } }").jsonPath("$.errors").doesNotExist().jsonPath("$.data.runBackup.types").isEqualTo(4)
        gql(owner, """{ session { subject role canManage projectId abilities } projects { id name createdAt } webhooks { id createdAt } webhook(id: "$id") { url } webhookEvents
            webhookDeliveries(id: "$id") { id } apiKeys { id } backups { fileName createdAt } insights { kind } seoChecks { id } settings(section: "seo") aiCredits { planCap usedThisMonth overageMode } }""")
            .jsonPath("$.errors").doesNotExist().jsonPath("$.data.session.role").isEqualTo("OWNER").jsonPath("$.data.projects.length()").isEqualTo(1)
            .jsonPath("$.data.webhooks[0].id").isEqualTo(id).jsonPath("$.data.settings.meta_title").isEqualTo("Hola").jsonPath("$.data.backups.length()").isEqualTo(1)

        for (q in listOf("{ webhooks { id } }", "{ backups { id } }", "{ apiKeys { id } }", """mutation { updateSettings(section: "seo", values: {a: 1}) }"""))
            gql(editor, q).jsonPath("$.errors[0].extensions.code").isEqualTo("forbidden")
        gql(stranger, "{ projects { id } }").jsonPath("$.data.projects.length()").isEqualTo(0)
        gql(stranger, """{ webhook(id: "$id") { url } }""").jsonPath("$.errors[0].extensions.code").isEqualTo("forbidden")
        web.post().uri("/graphql").contentType(MediaType.APPLICATION_JSON).bodyValue(mapOf("query" to "{ projects { id } }")).exchange().expectStatus().isUnauthorized
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `the public OpenAPI uses the current routes, names its sections and titles every operation`() {
        val doc = web.get().uri("/v3/api-docs").header("Origin", "https://studio.example.com").exchange().expectStatus().isOk
            .expectHeader().valueEquals("Access-Control-Allow-Origin", "*").expectBody(Map::class.java).returnResult().responseBody as Map<String, Any>
        assertEquals("StuvGraph API", (doc["info"] as Map<*, *>)["title"])
        assertEquals(listOf("https://cms.example.com/v2"), (doc["servers"] as List<Map<String, Any>>).map { it["url"] })
        val paths = doc["paths"] as Map<String, Map<String, Map<String, Any>>>
        assertTrue(paths.keys.none { it.startsWith("/api/") || "{resource}" in it || "sso" in it }, paths.keys.toString())
        assertTrue(listOf("/entries/{type}", "/posts", "/cpt-entries/{id}", "/schema", "/public/media/{id}").all { it in paths }, paths.keys.toString())
        val untitled = paths.flatMap { (p, ops) -> ops.filterValues { it["summary"] == null || (it["tags"] as List<*>).single() == "Otros" }.keys.map { "${it.uppercase()} $p" } }
        assertEquals(emptyList(), untitled, "añade el título en OpenApiConfig.SUMMARIES")
        val ids = paths.values.flatMap { ops -> ops.values.map { it["operationId"] } }
        assertEquals(ids.size, ids.toSet().size, "operationId duplicados")
    }
}
