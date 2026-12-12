package org.stuvvion.stuvgraph.integration

import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.BadJwtException
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import reactor.core.publisher.Mono

/** Flujo del panel con JWT de Management (decodificador de prueba): organización vacía → crear proyecto → claves API. */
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
    ],
)
class WorkspaceIntegrationTest {

    companion object {
        val pg = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres")).apply { start() }

        @JvmStatic @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            r.add("DB_HOST") { pg.host }; r.add("DB_PORT") { pg.firstMappedPort }; r.add("DB_NAME") { pg.databaseName }
            r.add("DB_USER") { pg.username }; r.add("DB_PASSWORD") { pg.password }
        }
    }

    /** Token de prueba `test|<sub>|<org>|<role>`; la firma real (JWKS) se cubre en el decodificador de producción. */
    @TestConfiguration
    class FakeJwt {
        @Bean @Primary fun fakeJwtDecoder(): ReactiveJwtDecoder = ReactiveJwtDecoder { token ->
            val p = token.split('|')
            if (p.size != 4 || p[0] != "test") Mono.error(BadJwtException("bad"))
            else Mono.just(Jwt.withTokenValue(token).header("alg", "none").subject(p[1]).claim("org_id", p[2]).claim("role", p[3])
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build())
        }
    }

    @Value("\${local.server.port}") var port: Int = 0
    private lateinit var web: WebTestClient
    private val org = UUID.randomUUID()
    private val owner = "test|owner-1|$org|OWNER"
    private val editor = "test|editor-1|$org|EDITOR"
    private val stranger = "test|other|${UUID.randomUUID()}|OWNER"

    @BeforeAll fun init() { web = WebTestClient.bindToServer().baseUrl("http://localhost:$port").build() }

    private fun get(path: String, token: String, project: String? = null) =
        web.get().uri(path).header("Authorization", "Bearer $token").apply { if (project != null) header("X-Project-Id", project) }.exchange()

    private fun post(path: String, token: String, body: String, project: String? = null) =
        web.post().uri(path).header("Authorization", "Bearer $token").apply { if (project != null) header("X-Project-Id", project) }
            .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()

    @Test
    fun `panel user without projects creates one, then manages api keys that work against the API`() {
        // Organización vacía: sesión de organización (sin proyecto) y lista vacía; el contenido aún no está disponible.
        get("/api/v1/session", owner).expectStatus().isOk.expectBody().jsonPath("$.data.attributes.projectId").doesNotExist()
            .jsonPath("$.data.attributes.canManage").isEqualTo(true)
        get("/api/v1/projects", owner).expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(0)
        get("/api/v1/content-types", owner).expectStatus().isForbidden
        post("/api/v1/projects", editor, """{"name":"No"}""").expectStatus().isForbidden

        val projectId = post("/api/v1/projects", owner, """{"name":"Sitio Web","defaultLocale":"es","locales":["en"]}""")
            .expectStatus().isCreated.expectBody().jsonPath("$.data.attributes.slug").isEqualTo("sitio-web")
            .jsonPath("$.data.attributes.locales.length()").isEqualTo(2)
            .returnResult().responseBody!!.decodeToString().let { Regex("\"id\":\"([0-9a-f-]{36})\"").find(it)!!.groupValues[1] }
        post("/api/v1/projects", owner, """{"name":"Sitio Web"}""").expectStatus().isEqualTo(409)

        // Con proyecto: la sesión lo resuelve solo; otra organización no lo ve ni con la cabecera.
        get("/api/v1/session", owner).expectStatus().isOk.expectBody().jsonPath("$.data.attributes.projectId").isEqualTo(projectId)
        get("/api/v1/projects", stranger).expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(0)
        get("/api/v1/content-types", stranger, projectId).expectStatus().isUnauthorized

        // Claves: solo admins del panel; el token se ve una vez y sirve contra la API de contenido.
        get("/api/v1/api-keys", editor, projectId).expectStatus().isForbidden
        val body = post("/api/v1/api-keys", owner, """{"name":"Web","abilities":["content-types:read","entries:read"]}""", projectId)
            .expectStatus().isCreated.expectBody().returnResult().responseBody!!.decodeToString()
        val token = Regex("\"token\":\"(cms_live_[A-Za-z0-9]{40})\"").find(body)!!.groupValues[1]
        val keyId = Regex("\"id\":\"([0-9a-f-]{36})\"").find(body)!!.groupValues[1]
        get("/api/v1/api-keys", owner, projectId).expectStatus().isOk.expectBody()
            .jsonPath("$.data[0].attributes.token").doesNotExist().jsonPath("$.data[0].attributes.prefix").isEqualTo(token.take(16))
        get("/api/v1/content-types", token).expectStatus().isOk
        get("/api/v1/api-keys", token).expectStatus().isForbidden
        post("/api/v1/projects", token, """{"name":"X"}""").expectStatus().isForbidden

        web.delete().uri("/api/v1/api-keys/$keyId").header("Authorization", "Bearer $owner").header("X-Project-Id", projectId).exchange().expectStatus().isNoContent
        get("/api/v1/content-types", token).expectStatus().isUnauthorized
    }
}
