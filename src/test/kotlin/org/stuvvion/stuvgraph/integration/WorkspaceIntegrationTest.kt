package org.stuvvion.stuvgraph.integration

import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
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
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.stuvvion.stuvgraph.entitlements.api.OrgEntitlements
import org.stuvvion.stuvgraph.observability.application.Retention
import org.stuvvion.stuvgraph.observability.application.WebEventBuffer
import org.stuvvion.stuvgraph.observability.application.WebEventRepository
import org.stuvvion.stuvgraph.observability.application.RequestLogBuffer
import org.stuvvion.stuvgraph.observability.application.RequestLogRepository
import org.stuvvion.stuvgraph.observability.domain.LogFilter
import org.stuvvion.stuvgraph.observability.domain.RequestLog
import org.stuvvion.stuvgraph.observability.domain.WebEvent
import reactor.core.publisher.Mono

/** Flujo del panel con JWT de Management (decodificador de prueba): organización vacía → crear proyecto → claves API. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(ApiIntegrationTest.FakeBedrock::class, WorkspaceIntegrationTest.FakeJwt::class, WorkspaceIntegrationTest.FakePlan::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.ai.model.chat=none", "spring.ai.model.embedding=none",
        "stuvgraph.management.enabled=false", "stuvgraph.security.jwks-uri=http://localhost:1/jwks",
        "stuvgraph.outbox.relay-delay-ms=600000", "stuvgraph.scheduling.publish-delay-ms=600000",
        "stuvgraph.webhooks.dispatch-delay-ms=600000", "stuvgraph.observability.flush-delay-ms=600000",
        "stuvgraph.security.encryption-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
    ],
)
class WorkspaceIntegrationTest {

    companion object {
        val pg = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres")).apply { start() }

        val plans = ConcurrentHashMap<UUID, OrgEntitlements>()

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

    /** Plan por organización; sin entrada, ilimitado (como Management desactivado). */
    @TestConfiguration
    class FakePlan {
        @Bean @Primary fun fakeGate() = object : EntitlementsGate {
            override suspend fun forOrganization(organizationId: UUID) = plans[organizationId] ?: OrgEntitlements.UNLIMITED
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

    @Test
    fun `plan limits stop new projects, keys, webhooks and locales without touching what exists`() {
        val limited = UUID.randomUUID()
        val user = "test|owner-2|$limited|OWNER"
        fun plan(projects: Long, keys: Long, hooks: Long, locales: Long) {
            plans[limited] = OrgEntitlements.UNLIMITED.copy(projectsMax = projects, apiKeysMax = keys, webhooksMax = hooks, localesMax = locales)
        }
        fun WebTestClient.ResponseSpec.id() =
            Regex("\"id\":\"([0-9a-f-]{36})\"").find(expectStatus().isCreated.expectBody().returnResult().responseBody!!.decodeToString())!!.groupValues[1]
        fun WebTestClient.ResponseSpec.blockedBy(key: String) =
            expectStatus().isEqualTo(402).expectBody().jsonPath("$.code").isEqualTo("plan_required").jsonPath("$.message").value<String> { check(key in it) { it } }
        fun change(id: String, body: String) = web.patch().uri("/api/v1/projects/$id").header("Authorization", "Bearer $user")
            .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()

        plan(projects = 1, keys = 1, hooks = 1, locales = 2)
        post("/api/v1/projects", user, """{"name":"A","defaultLocale":"es","locales":["en","fr"]}""").blockedBy("cms.locales.max=2")
        val project = post("/api/v1/projects", user, """{"name":"A","defaultLocale":"es","locales":["en"]}""").id()
        post("/api/v1/projects", user, """{"name":"B"}""").blockedBy("cms.projects.max=1")

        val key = """{"name":"Web","abilities":["entries:read"]}"""
        val keyId = post("/api/v1/api-keys", user, key, project).id()
        post("/api/v1/api-keys", user, key, project).blockedBy("cms.api_keys.max=1")
        web.delete().uri("/api/v1/api-keys/$keyId").header("Authorization", "Bearer $user").header("X-Project-Id", project).exchange().expectStatus().isNoContent
        post("/api/v1/api-keys", user, key, project).id() // la revocada libera la plaza

        val hook = """{"name":"H","url":"https://hooks.example.com/x","events":["entry.published"]}"""
        post("/api/v1/webhooks", user, hook, project).id()
        post("/api/v1/webhooks", user, hook, project).blockedBy("cms.webhooks.max=1")

        // Bajar de plan: se puede renombrar y quitar idiomas, pero no añadir.
        plan(projects = 1, keys = 1, hooks = 1, locales = 1)
        change(project, """{"name":"A2","defaultLocale":"es","locales":["en"]}""").expectStatus().isOk
        change(project, """{"name":"A2","defaultLocale":"es","locales":["en","fr"]}""").blockedBy("cms.locales.max=1")

        plans[limited] = OrgEntitlements.NONE
        post("/api/v1/projects", user, """{"name":"C"}""").expectStatus().isEqualTo(402)
        get("/api/v1/projects", user).expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(1)
    }

    @Autowired lateinit var requestLogs: RequestLogRepository
    @Autowired lateinit var buffer: RequestLogBuffer
    @Autowired lateinit var retention: Retention
    @Autowired lateinit var webBuffer: WebEventBuffer
    @Autowired lateinit var webEvents: WebEventRepository

    @Test
    fun `requests made with an api key are logged, measured and pruned by plan`() = runBlocking<Unit> {
        val tenant = UUID.randomUUID()
        val user = "test|owner-3|$tenant|OWNER"
        fun id(body: String) = Regex("\"id\":\"([0-9a-f-]{36})\"").find(body)!!.groupValues[1]
        fun WebTestClient.ResponseSpec.text() = expectBody().returnResult().responseBody!!.decodeToString()
        val project = id(post("/api/v1/projects", user, """{"name":"Obs"}""").expectStatus().isCreated.text())
        val key = Regex("cms_live_[A-Za-z0-9]{40}").find(
            post("/api/v1/api-keys", user, """{"name":"Web","abilities":["content-types:read","entries:read"]}""", project).expectStatus().isCreated.text(),
        )!!.value

        get("/api/v1/content-types?email=persona@example.com", key).expectStatus().isOk.expectHeader().exists("X-Request-Id")
        get("/api/v1/entries/missing-type", key).expectStatus().isNotFound
        post("/graphql", key, """{"query":"{ contentLocales }"}""").expectStatus().isOk
        get("/api/v1/nope", key).expectStatus().isNotFound
        // El registro se anota al terminar la petición, que puede ser un instante después de que el cliente reciba la respuesta.
        withTimeout(5_000) { do { buffer.flush(); delay(50) } while (requestLogs.totals(UUID.fromString(project), Instant.EPOCH, Instant.now()).requests < 4) }

        get("/api/v1/observability/overview?period=1h", user, project).expectStatus().isOk.expectBody()
            .jsonPath("$.data.attributes.totals.requests").isEqualTo(4).jsonPath("$.data.attributes.totals.errors4xx").isEqualTo(2)
            .jsonPath("$.data.attributes.totals.errors5xx").isEqualTo(0).jsonPath("$.data.attributes.consumers[0].credential").isEqualTo("Web")
            .jsonPath("$.data.attributes.series.length()").value<Int> { check(it >= 60) }
            .jsonPath("$.data.attributes.routes[?(@.route=='/api/v1/entries/{type}')].requests").isEqualTo(1)
        val logs = get("/api/v1/observability/logs", user, project).expectStatus().isOk.text()
        check("persona@example.com" !in logs) { "la cadena de consulta no se guarda" }
        check("\"/graphql\"" in logs)
        get("/api/v1/observability/logs?status=4xx&method=get&q=missing_type", user, project).expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(0)
        get("/api/v1/observability/logs?status=404&q=missing-type", user, project).expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(1)
        val first = get("/api/v1/observability/logs?limit=3", user, project).expectStatus().isOk.text()
        val next = Regex("\"nextBeforeId\":(\\d+)").find(first)!!.groupValues[1]
        get("/api/v1/observability/logs?limit=3&beforeId=$next", user, project).expectStatus().isOk.expectBody()
            .jsonPath("$.data.length()").isEqualTo(1).jsonPath("$.meta.nextBeforeId").doesNotExist()
        get("/api/v1/observability/logs/$next", user, project).expectStatus().isOk
        get("/api/v1/observability/logs/$next", owner).expectStatus().value { check(it == 403 || it == 404) }
        get("/api/v1/observability/overview", key).expectStatus().isForbidden
        get("/api/v1/observability/overview?period=2d", user, project).expectStatus().isEqualTo(422)

        // Retención del plan: 7 días. Un periodo mayor es 402 y la limpieza borra solo lo antiguo.
        plans[tenant] = OrgEntitlements.UNLIMITED.copy(logRetentionDays = 7)
        get("/api/v1/observability/overview?period=30d", user, project).expectStatus().isEqualTo(402)
        val pid = UUID.fromString(project)
        fun old(days: Long) = RequestLog(UUID.randomUUID(), pid, null, "GET", "/x", "/x", 500, 10, 0, null, null, Instant.now().minusSeconds(days * 86_400))
        requestLogs.insert(listOf(old(8), old(6), old(1).copy(projectId = UUID.randomUUID())))
        val all = LogFilter(null, null, "/x", null, null)
        assertEquals(2, requestLogs.list(pid, Instant.EPOCH, all, 10).size)
        retention.prune(requestLogs)
        assertEquals(1, requestLogs.list(pid, Instant.EPOCH, all, 10).size)
        plans.remove(tenant)
    }

    @Test
    fun `a client site sends views and vitals only from its own domain`() = runBlocking<Unit> {
        val tenant = UUID.randomUUID()
        val user = "test|owner-4|$tenant|OWNER"
        plans[tenant] = OrgEntitlements.UNLIMITED.copy(sitesMax = 1, logRetentionDays = 7)
        fun WebTestClient.ResponseSpec.text() = expectBody().returnResult().responseBody!!.decodeToString()
        val project = Regex("\"id\":\"([0-9a-f-]{36})\"").find(post("/api/v1/projects", user, """{"name":"Web"}""").expectStatus().isCreated.text())!!.groupValues[1]

        post("/api/v1/observability/sites", user, """{"name":"Mal","domain":"localhost"}""", project).expectStatus().isEqualTo(422)
        post("/api/v1/observability/sites", "test|e|$tenant|EDITOR", """{"name":"No","domain":"example.com"}""", project).expectStatus().isForbidden
        val created = post("/api/v1/observability/sites", user, """{"name":"Tienda","domain":"https://www.Example.com/es"}""", project).expectStatus().isCreated.text()
        check("\"domain\":\"example.com\"" in created)
        val key = Regex("site_[A-Za-z0-9]{24}").find(created)!!.value
        val site = Regex("\"id\":\"([0-9a-f-]{36})\"").find(created)!!.groupValues[1]
        post("/api/v1/observability/sites", user, """{"name":"Otra","domain":"otra.com"}""", project).expectStatus().isEqualTo(402)

        web.get().uri("/api/v1/public/observability/sdk.js").exchange().expectStatus().isOk.expectHeader().contentTypeCompatibleWith("application/javascript")
            .expectHeader().valueMatches("Cache-Control", ".*max-age=3600.*")
        fun send(origin: String?, body: String) = web.post().uri("/api/v1/public/observability/events").contentType(MediaType.TEXT_PLAIN)
            .apply { if (origin != null) header("Origin", origin) }.bodyValue(body).exchange()
        val events = """[{"type":"view","path":"/es?email=persona@example.com","device":"mobile","entry":true,"referrer":"google.com"},
            {"type":"view","path":"/precios","device":"mobile"},{"type":"vital","name":"LCP","value":2000,"path":"/es","device":"mobile"},
            {"type":"vital","name":"LCP","value":5000,"path":"/es","device":"mobile"},{"type":"vital","name":"CLS","value":0.05,"path":"/es","device":"mobile"},
            {"type":"vital","name":"LCP","value":-1,"path":"/es","device":"mobile"},{"type":"vital","name":"XXX","value":1,"path":"/es","device":"mobile"},
            {"type":"view","path":"sin-barra","device":"mobile"},{"type":"view","path":"/x\u0000","device":"nevera"},{"type":"view","path":"/nul\u0000","device":"desktop"}]"""
        val body = """{"site":"$key","events":$events}"""
        send("https://shop.example.com", body).expectStatus().isAccepted.expectHeader().valueEquals("Access-Control-Allow-Origin", "*")
        send("https://evil-example.com", body).expectStatus().isForbidden
        send(null, body).expectStatus().isForbidden
        send("https://example.com", body.replace(key, "site_" + "x".repeat(24))).expectStatus().isUnauthorized
        send("https://example.com", "no es json").expectStatus().isBadRequest
        send("https://example.com", "x".repeat(70_000)).expectStatus().isEqualTo(413)
        webBuffer.flush()

        val overview = get("/api/v1/observability/web?period=1h&site=$site", user, project).expectStatus().isOk.text()
        check("persona@example.com" !in overview)
        get("/api/v1/observability/web?period=1h", user, project).expectStatus().isOk.expectBody()
            .jsonPath("$.data.attributes.totals.views").isEqualTo(3).jsonPath("$.data.attributes.totals.visits").isEqualTo(1)
            .jsonPath("$.data.attributes.previous.views").isEqualTo(0)
            .jsonPath("$.data.attributes.vitals.length()").isEqualTo(2)
            .jsonPath("$.data.attributes.vitals[0].name").isEqualTo("LCP").jsonPath("$.data.attributes.vitals[0].p75").isEqualTo(4250.0)
            .jsonPath("$.data.attributes.vitals[0].rating").isEqualTo("poor").jsonPath("$.data.attributes.vitals[0].good").isEqualTo(1)
            .jsonPath("$.data.attributes.pages[?(@.path=='/es')].lcpP75").isEqualTo(4250.0)
            .jsonPath("$.data.attributes.pages[?(@.path=='/nul')].views").isEqualTo(1)
            .jsonPath("$.data.attributes.referrers[0].name").isEqualTo("google.com")
            .jsonPath("$.data.attributes.devices[0].name").isEqualTo("mobile").jsonPath("$.data.attributes.devices[0].count").isEqualTo(2)
        get("/api/v1/observability/web?period=1h&site=${UUID.randomUUID()}", user, project).expectStatus().isOk.expectBody().jsonPath("$.data.attributes.totals.views").isEqualTo(0)
        get("/api/v1/observability/web?period=30d", user, project).expectStatus().isEqualTo(402)
        get("/api/v1/observability/sites", user, project).expectStatus().isOk.expectBody().jsonPath("$.data[0].attributes.lastSeenAt").exists()

        // Retención y borrado del sitio.
        val pid = UUID.fromString(project)
        fun old(days: Long) = WebEvent(pid, UUID.fromString(site), "/viejo", "desktop", true, null, null, null, Instant.now().minusSeconds(days * 86_400))
        webEvents.insert(listOf(old(8), old(6), old(1).copy(siteId = UUID.randomUUID())))
        assertEquals(5, webEvents.totals(pid, null, Instant.EPOCH, Instant.now()).views)
        retention.prune(webEvents)
        assertEquals(4, webEvents.totals(pid, null, Instant.EPOCH, Instant.now()).views)
        web.delete().uri("/api/v1/observability/sites/$site").header("Authorization", "Bearer $user").header("X-Project-Id", project).exchange().expectStatus().isNoContent
        assertEquals(0, webEvents.totals(pid, null, Instant.EPOCH, Instant.now()).views)
        send("https://example.com", body).expectStatus().isUnauthorized
        plans.remove(tenant)
    }
}
