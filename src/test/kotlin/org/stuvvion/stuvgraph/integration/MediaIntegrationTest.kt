package org.stuvvion.stuvgraph.integration

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.stuvvion.stuvgraph.access.domain.ApiKeyHasher
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/** Flujo de medios completo contra PostgreSQL real y un S3 compatible (S3Mock): firma, subida directa, verificación y entrega pública. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(ApiIntegrationTest.FakeBedrock::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.ai.model.chat=none", "spring.ai.model.embedding=none",
        "stuvgraph.management.enabled=false", "stuvgraph.security.jwks-uri=http://localhost:1/jwks",
        "stuvgraph.outbox.relay-delay-ms=600000", "stuvgraph.scheduling.publish-delay-ms=600000",
        "stuvgraph.webhooks.dispatch-delay-ms=600000",
        "stuvgraph.media.bucket=media", "stuvgraph.media.max-bytes=1024",
        "stuvgraph.media.public-base-url=https://cms.example.com/v2",
    ],
)
class MediaIntegrationTest {

    companion object {
        val pg = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres")).apply { start() }
        val s3 = GenericContainer(DockerImageName.parse("adobe/s3mock:latest")).withExposedPorts(9090)
            .waitingFor(Wait.forLogMessage(".*Started S3MockApplication.*", 1)).apply { start() }

        init {
            // Credenciales ficticias para la cadena por defecto del SDK (S3Mock no valida firmas).
            System.setProperty("aws.accessKeyId", "test"); System.setProperty("aws.secretAccessKey", "test")
        }

        @JvmStatic @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            r.add("DB_HOST") { pg.host }; r.add("DB_PORT") { pg.firstMappedPort }; r.add("DB_NAME") { pg.databaseName }
            r.add("DB_USER") { pg.username }; r.add("DB_PASSWORD") { pg.password }
            r.add("stuvgraph.media.endpoint") { "http://${s3.host}:${s3.getMappedPort(9090)}" }
        }
    }

    @Value("\${local.server.port}") var port: Int = 0
    @Autowired lateinit var db: DatabaseClient

    private lateinit var web: WebTestClient
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
    private val editorKey = "cms_live_" + "M".repeat(40)
    private val readerKey = "cms_live_" + "N".repeat(40)
    private val otherKey = "cms_live_" + "O".repeat(40)

    @BeforeAll
    fun seed() = runBlocking {
        web = WebTestClient.bindToServer().baseUrl("http://localhost:$port").build()
        // Bucket de pruebas.
        http.send(HttpRequest.newBuilder(URI("http://${s3.host}:${s3.getMappedPort(9090)}/media")).PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding())
        val p1 = insertProject("media-uno"); val p2 = insertProject("media-dos")
        insertKey(p1, editorKey, arrayOf("*")); insertKey(p1, readerKey, arrayOf("media:read")); insertKey(p2, otherKey, arrayOf("*"))
    }

    private suspend fun insertProject(slug: String): UUID =
        db.sql("INSERT INTO projects (organization_id, name, slug, locales) VALUES (:o, :n, :s, ARRAY['es','en']) RETURNING id")
            .bind("o", UUID.randomUUID()).bind("n", slug).bind("s", slug).map { r, _ -> r.get("id", UUID::class.java)!! }.one().awaitSingle()

    private suspend fun insertKey(project: UUID, plain: String, abilities: Array<String>) {
        db.sql("INSERT INTO api_keys (project_id, name, environment, key_prefix, token_hash, abilities) VALUES (:p, 'k', 'live', :pre, :h, :a)")
            .bind("p", project).bind("pre", plain.take(16)).bind("h", ApiKeyHasher.hash(plain)).bind("a", abilities).fetch().rowsUpdated().awaitSingle()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <S : WebTestClient.RequestHeadersSpec<*>> S.key(k: String): S = header("Authorization", "Bearer $k") as S

    @Suppress("UNCHECKED_CAST")
    private fun startUpload(key: String, body: Map<String, Any>) =
        web.post().uri("/api/v1/media/uploads").key(key).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `upload, verify, list, update, deliver publicly and delete`() {
        val content = "<p>hola</p>".toByteArray()

        // Validaciones: tipo no permitido, tamaño excesivo, permisos.
        startUpload(editorKey, mapOf("fileName" to "x.exe", "mimeType" to "application/x-msdownload", "size" to 10)).expectStatus().isEqualTo(422)
        startUpload(editorKey, mapOf("fileName" to "big.png", "mimeType" to "image/png", "size" to 4096)).expectStatus().isEqualTo(422)
        startUpload(readerKey, mapOf("fileName" to "a.txt", "mimeType" to "text/plain", "size" to content.size)).expectStatus().isForbidden

        // Paso 1: la API firma la subida.
        val started = startUpload(editorKey, mapOf("fileName" to "Mi Nota.txt", "mimeType" to "text/plain", "size" to content.size, "folder" to "/docs"))
            .expectStatus().isCreated.expectBody(Map::class.java).returnResult().responseBody!!
        val data = started["data"] as Map<String, Any>
        val id = data["id"] as String
        assertEquals("pending", (data["attributes"] as Map<String, Any>)["status"])
        val upload = (started["meta"] as Map<String, Any>)["upload"] as Map<String, Any>

        // Completar antes de subir → 422 (no existe el objeto).
        web.post().uri("/api/v1/media/$id/complete").key(editorKey).exchange().expectStatus().isEqualTo(422)

        // Repetimos la firma, ahora subiendo el archivo de verdad (paso 2) y completando (paso 3).
        val again = startUpload(editorKey, mapOf("fileName" to "Mi Nota.txt", "mimeType" to "text/plain", "size" to content.size, "folder" to "/docs"))
            .expectStatus().isCreated.expectBody(Map::class.java).returnResult().responseBody!!
        val id2 = (again["data"] as Map<String, Any>)["id"] as String
        val up2 = (again["meta"] as Map<String, Any>)["upload"] as Map<String, Any>
        assertEquals("PUT", up2["method"]); assertTrue(upload["url"] != up2["url"])
        val put = HttpRequest.newBuilder(URI(up2["url"] as String)).PUT(HttpRequest.BodyPublishers.ofByteArray(content))
        (up2["headers"] as Map<String, String>).forEach { (k, v) -> if (!k.equals("content-length", true) && !k.equals("host", true)) put.header(k, v) }
        val putRes = http.send(put.build(), HttpResponse.BodyHandlers.ofString())
        assertTrue(putRes.statusCode() in 200..299, "PUT a S3 falló: ${putRes.statusCode()} ${putRes.body()}")

        web.post().uri("/api/v1/media/$id2/complete").key(editorKey).exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.data.attributes.status").isEqualTo("ready")
            .jsonPath("$.data.attributes.folder").isEqualTo("/docs")
            .jsonPath("$.data.attributes.url").isEqualTo("https://cms.example.com/v2/api/v1/public/media/$id2/Mi-Nota.txt")

        // Lectura y aislamiento entre proyectos.
        web.get().uri("/api/v1/media/$id2").key(readerKey).exchange().expectStatus().isOk
        web.get().uri("/api/v1/media/$id2").key(otherKey).exchange().expectStatus().isNotFound
        web.get().uri { it.path("/api/v1/media").queryParam("filter[folder]", "/docs").build() }.key(readerKey).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(1).jsonPath("$.meta.page.total").isEqualTo(1)
        web.get().uri("/api/v1/media/folders").key(readerKey).exchange().expectStatus().isOk.expectBody().jsonPath("$.data[0]").isEqualTo("/docs")

        web.patch().uri("/api/v1/media/$id2").key(editorKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("title" to "Nota", "alt" to mapOf("es" to "Una nota"))).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.attributes.alt.es").isEqualTo("Una nota")

        // Entrega pública sin credencial: 302 a una URL temporal que sirve el contenido.
        val location = web.get().uri("/api/v1/public/media/$id2/Mi-Nota.txt").exchange()
            .expectStatus().isFound.returnResult(Void::class.java).responseHeaders.location!!
        val got = http.send(HttpRequest.newBuilder(location).GET().build(), HttpResponse.BodyHandlers.ofByteArray())
        assertEquals(200, got.statusCode()); assertTrue(got.body().contentEquals(content))
        // GraphQL ofrece la misma biblioteca, y las URLs /storage/{id}/… del CMS anterior siguen llegando al archivo.
        web.post().uri("/graphql").key(readerKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("query" to "{ media(folder: \"/docs\") { total items { id url alt status size } } mediaItem(id: \"$id2\") { fileName createdAt } mediaFolders }")).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.errors").doesNotExist().jsonPath("$.data.media.items[0].id").isEqualTo(id2)
            .jsonPath("$.data.media.items[0].alt.es").isEqualTo("Una nota").jsonPath("$.data.mediaFolders[0]").isEqualTo("/docs").jsonPath("$.data.mediaItem.fileName").isEqualTo("Mi-Nota.txt")
        web.post().uri("/graphql").key(readerKey).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("query" to "mutation { deleteMedia(id: \"$id2\") }")).exchange().expectStatus().isOk.expectBody().jsonPath("$.errors[0].extensions.code").isEqualTo("forbidden")
        runBlocking { db.sql("UPDATE assets SET legacy_id = 77 WHERE id = :id").bind("id", UUID.fromString(id2)).fetch().rowsUpdated().awaitSingle() }
        web.get().uri("/api/v1/public/media/legacy/77/Mi-Nota.txt").exchange().expectStatus().isFound
        web.get().uri("/api/v1/public/media/legacy/77/otro.txt").exchange().expectStatus().isNotFound
        // Archivos pendientes no se entregan.
        web.get().uri("/api/v1/public/media/$id").exchange().expectStatus().isNotFound

        // Evento en el outbox y borrado.
        val events = runBlocking {
            db.sql("SELECT count(*) AS c FROM outbox_events WHERE event_type = 'media.uploaded' AND payload->>'id' = :id").bind("id", id2)
                .map { r, _ -> (r.get("c") as Number).toLong() }.one().awaitSingle()
        }
        assertEquals(1, events)
        web.delete().uri("/api/v1/media/$id2").key(readerKey).exchange().expectStatus().isForbidden
        web.delete().uri("/api/v1/media/$id2").key(editorKey).exchange().expectStatus().isNoContent
        web.get().uri("/api/v1/media/$id2").key(editorKey).exchange().expectStatus().isNotFound
    }
}
