package org.stuvvion.stuvgraph.integration

import java.nio.file.Files
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Clock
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
import org.stuvvion.stuvgraph.config.ImporterConfig
import org.stuvvion.stuvgraph.importer.adapter.output.files.LocalLegacyFiles
import org.stuvvion.stuvgraph.importer.adapter.output.legacy.JdbcLegacySource
import org.stuvvion.stuvgraph.importer.adapter.output.persistence.R2dbcImportSink
import org.stuvvion.stuvgraph.importer.application.ImportOptions
import org.stuvvion.stuvgraph.importer.application.LegacyImporter
import org.stuvvion.stuvgraph.media.application.MediaStorage
import org.stuvvion.stuvgraph.shared.domain.SecretCipher
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/**
 * Importación real: una base con el esquema Laravel (mismas tablas y columnas que el CMS PHP), archivos en disco
 * y S3Mock. Se ejecuta dos veces para comprobar idempotencia y después se lee el contenido por la API nueva
 * con la clave API heredada (mismo token).
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(ApiIntegrationTest.FakeBedrock::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.ai.model.chat=none", "spring.ai.model.embedding=none",
        "stuvgraph.management.enabled=false", "stuvgraph.security.jwks-uri=http://localhost:1/jwks",
        "stuvgraph.outbox.relay-delay-ms=600000", "stuvgraph.scheduling.publish-delay-ms=600000",
        "stuvgraph.webhooks.dispatch-delay-ms=600000", "stuvgraph.media.bucket=media",
        "stuvgraph.security.encryption-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
    ],
)
class ImporterIntegrationTest {

    companion object {
        val pg = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres")).apply { start() }
        val s3 = GenericContainer(DockerImageName.parse("adobe/s3mock:latest")).withExposedPorts(9090)
            .waitingFor(Wait.forLogMessage(".*Started S3MockApplication.*", 1)).apply { start() }

        init { System.setProperty("aws.accessKeyId", "test"); System.setProperty("aws.secretAccessKey", "test") }

        @JvmStatic @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            r.add("DB_HOST") { pg.host }; r.add("DB_PORT") { pg.firstMappedPort }; r.add("DB_NAME") { pg.databaseName }
            r.add("DB_USER") { pg.username }; r.add("DB_PASSWORD") { pg.password }
            r.add("stuvgraph.media.endpoint") { "http://${s3.host}:${s3.getMappedPort(9090)}" }
        }
    }

    @Value("\${local.server.port}") var port: Int = 0
    @Autowired lateinit var db: DatabaseClient
    @Autowired lateinit var storage: MediaStorage
    @Autowired lateinit var cipher: SecretCipher

    private val legacyUrl get() = "jdbc:postgresql://${pg.host}:${pg.firstMappedPort}/laravel"
    private val siteKey = "cms_live_" + "S".repeat(40)
    private val storageDir = Files.createTempDirectory("cms-storage")

    @BeforeAll
    fun legacy() {
        java.net.http.HttpClient.newHttpClient().send(
            java.net.http.HttpRequest.newBuilder(java.net.URI("http://${s3.host}:${s3.getMappedPort(9090)}/media")).PUT(java.net.http.HttpRequest.BodyPublishers.noBody()).build(),
            java.net.http.HttpResponse.BodyHandlers.discarding(),
        )
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { it.createStatement().execute("CREATE DATABASE laravel") }
        val tokenHash = MessageDigest.getInstance("SHA-256").digest(siteKey.toByteArray()).joinToString("") { "%02x".format(it) }
        DriverManager.getConnection(legacyUrl, pg.username, pg.password).use { c ->
            c.createStatement().execute(
                """
                CREATE TABLE teams (id bigserial PRIMARY KEY, name varchar, slug varchar UNIQUE, is_personal boolean DEFAULT false, management_organization_id uuid,
                  created_at timestamp, updated_at timestamp, deleted_at timestamp);
                CREATE TABLE settings (id bigserial PRIMARY KEY, "group" varchar, key varchar, value json, type varchar DEFAULT 'string', team_id bigint);
                CREATE TABLE cpts (id bigserial PRIMARY KEY, team_id bigint, title varchar, slug varchar, description text, content_type varchar, is_active boolean DEFAULT true,
                  "order" int DEFAULT 0, is_standalone boolean DEFAULT false, standalone_label varchar, standalone_icon varchar, created_at timestamp, updated_at timestamp, deleted_at timestamp);
                CREATE TABLE cpt_definitions (id bigserial PRIMARY KEY, cpt_id bigint, label varchar, name varchar, type varchar, options json, settings json, instructions text,
                  required boolean DEFAULT false, translatable boolean DEFAULT false, default_value varchar, "order" int DEFAULT 0, parent_id bigint, team_id bigint, created_at timestamp, updated_at timestamp);
                CREATE TABLE cpt_entries (id bigserial PRIMARY KEY, team_id bigint, cpt_id bigint, title varchar, slug varchar, status varchar DEFAULT 'draft', created_at timestamp, updated_at timestamp, deleted_at timestamp);
                CREATE TABLE content_sections (id bigserial PRIMARY KEY, team_id bigint, cpt_id bigint, cpt_entry_id bigint, sectionable_id bigint, sectionable_type varchar, "order" int DEFAULT 0, created_at timestamp, updated_at timestamp);
                CREATE TABLE content_section_values (id bigserial PRIMARY KEY, content_section_id bigint, cpt_definition_id bigint, row_index int DEFAULT 0, locale varchar(10), value text, created_at timestamp, updated_at timestamp);
                CREATE TABLE posts (id bigserial PRIMARY KEY, team_id bigint, title json, content json, slug varchar, status varchar DEFAULT 'draft', user_id bigint, published_at timestamp, seo json, created_at timestamp, updated_at timestamp);
                CREATE TABLE pages (id bigserial PRIMARY KEY, team_id bigint, title json, content json, slug varchar, status varchar DEFAULT 'draft', user_id bigint, seo json, created_at timestamp, updated_at timestamp);
                CREATE TABLE legals (id bigserial PRIMARY KEY, team_id bigint, title varchar, slug varchar, content text, is_enabled boolean DEFAULT false, created_at timestamp, updated_at timestamp);
                CREATE TABLE categories (id bigserial PRIMARY KEY, team_id bigint, name varchar, slug varchar, description text, position smallint DEFAULT 0, is_enabled boolean DEFAULT false,
                  parent_id bigint, metadata jsonb, created_at timestamp, updated_at timestamp);
                CREATE TABLE api_keys (id bigserial PRIMARY KEY, name varchar, environment varchar(8) DEFAULT 'live', key_prefix varchar(20), token varchar UNIQUE, abilities json,
                  last_used_at timestamp, expires_at timestamp, user_id bigint, team_id bigint, personal_access_token_id bigint, created_at timestamp, updated_at timestamp);
                CREATE TABLE webhooks (id bigserial PRIMARY KEY, team_id bigint, name varchar, environment varchar(8) DEFAULT 'live', url varchar, events json, secret varchar, is_active boolean DEFAULT true, created_at timestamp, updated_at timestamp);
                CREATE TABLE media_folders (id bigserial PRIMARY KEY, team_id bigint, parent_id bigint, name varchar, slug varchar, sort_order int DEFAULT 0, created_at timestamp, updated_at timestamp, deleted_at timestamp);
                CREATE TABLE media (id bigserial PRIMARY KEY, team_id bigint, model_type varchar, model_id bigint, folder_id bigint, uuid uuid, collection_name varchar, name varchar, file_name varchar,
                  mime_type varchar, disk varchar, conversions_disk varchar, size bigint, manipulations json, custom_properties json, generated_conversions json, responsive_images json,
                  order_column int, created_at timestamp, updated_at timestamp);

                INSERT INTO teams (id, name, slug, management_organization_id) VALUES (1, 'Acme', 'acme', '00000000-0000-0000-0000-0000000000aa');
                INSERT INTO settings ("group", key, value, team_id) VALUES ('localization', 'default_locale', '"es"', 1), ('localization', 'locales', '["es","en"]', 1);
                INSERT INTO cpts (id, team_id, title, slug, content_type, "order", is_standalone) VALUES (10, 1, 'Hero', 'hero-banner', 'any', 1, false), (11, 1, 'Productos', 'products', 'any', 2, true);
                INSERT INTO cpt_definitions (id, cpt_id, label, name, type, required, translatable, "order", parent_id) VALUES
                  (100, 10, 'Título', 'heading', 'text', true, true, 1, NULL), (102, 10, 'Botones', 'buttons', 'repeater', false, false, 2, NULL),
                  (103, 10, 'Texto', 'label', 'text', false, true, 1, 102), (104, 10, 'Enlace', 'url', 'text', false, false, 2, 102),
                  (105, 10, 'Imagen', 'image', 'image', false, false, 3, NULL), (106, 10, 'Opciones', 'opts', 'checkbox', false, false, 4, NULL),
                  (110, 11, 'Precio', 'price', 'number', false, false, 1, NULL);
                UPDATE cpt_definitions SET options = '[{"label":"Uno","value":"uno"}]', instructions = 'Elige' WHERE id = 106;
                INSERT INTO posts (id, team_id, title, content, slug, status, published_at, seo) VALUES
                  (1, 1, '{"es":"Primer post","en":"First post"}', '{"es":"<p>Hola</p>","en":"<p>Hello</p>"}', 'primer-post', 'published', '2026-01-01 10:00:00', '{"title":"SEO"}'),
                  (2, 1, '{"es":"Borrador"}', NULL, 'borrador', 'draft', NULL, NULL);
                INSERT INTO pages (id, team_id, title, slug, status) VALUES (5, 1, '{"es":"Inicio"}', 'inicio', 'published');
                INSERT INTO content_sections (id, team_id, cpt_id, sectionable_id, sectionable_type, "order") VALUES
                  (1000, 1, 10, 1, 'App\Models\Post', 0), (1001, 1, 11, 50, 'App\Models\CptEntry', 0);
                INSERT INTO content_section_values (content_section_id, cpt_definition_id, row_index, locale, value) VALUES
                  (1000, 100, 0, 'es', 'Hola'), (1000, 100, 0, 'en', 'Hello'), (1000, 103, 0, 'es', 'Comprar'), (1000, 104, 0, NULL, '/buy'), (1001, 110, 0, NULL, '19.90'),
                  (1000, 105, 0, NULL, '{"id":7,"url":"/storage/7/logo.png"}');
                INSERT INTO cpt_entries (id, team_id, cpt_id, title, slug, status) VALUES (50, 1, 11, 'Zapato', 'zapato', 'published'), (51, 1, 11, 'Borrado', 'borrado', 'published');
                UPDATE cpt_entries SET deleted_at = now() WHERE id = 51;
                INSERT INTO legals (team_id, title, slug, content, is_enabled) VALUES (1, 'Privacidad', 'privacidad', '<p>Datos</p>', true);
                INSERT INTO categories (id, team_id, name, slug, is_enabled, parent_id) VALUES (70, 1, 'Ropa', 'ropa', true, NULL), (71, 1, 'Camisas', 'camisas', true, 70);
                INSERT INTO api_keys (name, key_prefix, token, abilities, team_id) VALUES ('Sitio', 'cms_live_SSSSSSSS', '$tokenHash', '["*:read","drafts:read"]', 1);
                INSERT INTO webhooks (team_id, name, url, events, secret) VALUES (1, 'Deploy', 'https://hooks.example.com/deploy', '["post.created","post.updated"]', 'php-secret');
                INSERT INTO media_folders (id, team_id, name, slug) VALUES (1, 1, 'Marca', 'marca');
                INSERT INTO media (id, team_id, model_type, model_id, folder_id, collection_name, name, file_name, mime_type, disk, size, manipulations, custom_properties, generated_conversions, responsive_images)
                  VALUES (7, 1, 'App\Models\MediaLibrary', 1, 1, 'default', 'Logo', 'logo.png', 'image/png', 'public', 4, '[]', '{"alt":"Logo de Acme"}', '[]', '[]');
                """.trimIndent(),
            )
        }
        Files.createDirectories(storageDir.resolve("public/7"))
        Files.write(storageDir.resolve("public/7/logo.png"), byteArrayOf(1, 2, 3, 4))
    }

    private fun importer() = LegacyImporter(
        JdbcLegacySource(legacyUrl, pg.username, pg.password), R2dbcImportSink(db), LocalLegacyFiles(storageDir.toString()),
        ImporterConfig.uploader(storage), cipher, Clock.systemUTC(),
    )

    @Test
    fun `imports the Laravel CMS idempotently and serves it through the new API with the old key`() = runBlocking<Unit> {
        val first = importer().run()
        val team = first.teams.single()
        assertTrue(first.ok, "informe: $team")
        assertEquals(mapOf("contentTypes" to 8, "entries" to 7, "apiKeys" to 1, "webhooks" to 1, "media" to 1), team.imported)
        val second = importer().run()
        assertTrue(second.ok); assertEquals(team.target, second.teams.single().target)
        assertEquals(7L, second.teams.single().target["entries"])

        val web = WebTestClient.bindToServer().baseUrl("http://localhost:$port").build()
        web.get().uri("/api/v1/entries/post/primer-post").header("Authorization", "Bearer $siteKey").header("X-Locale", "en").exchange()
            .expectStatus().isOk.expectBody()
            .jsonPath("$.data.attributes.values.title").isEqualTo("First post")
            .jsonPath("$.data.attributes.values.sections[0].__component").isEqualTo("heroBannerSection")
            .jsonPath("$.data.attributes.values.sections[0].heading").isEqualTo("Hello")
            .jsonPath("$.data.attributes.values.sections[0].buttons[0].url").isEqualTo("/buy")
            .jsonPath("$.data.attributes.status").isEqualTo("PUBLISHED")
        web.get().uri("/api/v1/entries/products/zapato").header("Authorization", "Bearer $siteKey").exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.attributes.values.sections[0].price").isEqualTo(19.9)
        web.get().uri("/api/v1/entries/products/borrado").header("Authorization", "Bearer $siteKey").exchange().expectStatus().isNotFound

        val (enc, active) = db.sql("SELECT secret_enc, active FROM webhooks WHERE legacy_id IS NOT NULL")
            .map { r, _ -> r.get("secret_enc", String::class.java)!! to r.get("active", java.lang.Boolean::class.java)!! }.one().awaitSingle()
        assertEquals("php-secret", cipher.decrypt(enc)); assertEquals(true, active.booleanValue())
        val folder = db.sql("SELECT folder FROM assets WHERE legacy_id = 7").map { r, _ -> r.get("folder", String::class.java)!! }.one().awaitSingle()
        assertEquals("/marca", folder)
        val parentRefs = db.sql("SELECT count(*) AS c FROM entry_references WHERE field = 'parent'").map { r, _ -> (r.get("c") as Number).toLong() }.one().awaitSingle()
        assertEquals(1L, parentRefs)
        val webhookEvents = db.sql("SELECT count(*) AS c FROM outbox_events WHERE event_type LIKE 'entry.%'").map { r, _ -> (r.get("c") as Number).toLong() }.one().awaitSingle()
        assertEquals(0L, webhookEvents, "la importación no dispara webhooks")

        // ---- Capa de compatibilidad: mismas rutas, ids y forma que el PHP.
        web.get().uri("/api/v1/posts?locale=en&sort=createdAt").header("Authorization", "Bearer $siteKey").exchange()
            .expectStatus().isOk.expectHeader().contentType("application/vnd.api+json").expectBody()
            .jsonPath("$.data.length()").isEqualTo(2)
            .jsonPath("$.data[?(@.id == '1')].attributes.title").isEqualTo("First post")
            .jsonPath("$.data[?(@.id == '1')].attributes.status").isEqualTo("published")
            .jsonPath("$.data[?(@.id == '1')].attributes.sections[0].group_slug").isEqualTo("hero-banner")
            .jsonPath("$.data[?(@.id == '1')].attributes.sections[0].cpt_id").isEqualTo(10)
            .jsonPath("$.data[?(@.id == '1')].attributes.sections[0].data.heading").isEqualTo("Hello")
            .jsonPath("$.data[?(@.id == '1')].attributes.sections[0].data.buttons[0].url").isEqualTo("/buy")
            .jsonPath("$.data[?(@.id == '1')].attributes.sections[0].data.opts.length()").isEqualTo(0)
            .jsonPath("$.data[?(@.id == '1')].links.self").isEqualTo("/api/v1/posts/1")
        val assetId = db.sql("SELECT id FROM assets WHERE legacy_id = 7").map { r, _ -> r.get("id", java.util.UUID::class.java)!! }.one().awaitSingle()
        web.get().uri("/api/v1/posts/1").header("Authorization", "Bearer $siteKey").header("Accept-Language", "es-ES,es;q=0.9").exchange()
            .expectStatus().isOk.expectBody()
            .jsonPath("$.data.id").isEqualTo("1").jsonPath("$.data.type").isEqualTo("posts")
            .jsonPath("$.data.attributes.title").isEqualTo("Primer post")
            .jsonPath("$.data.attributes.sections[0].data.buttons[0].label").isEqualTo("Comprar")
            .jsonPath("$.data.attributes.sections[0].data.image.id").isEqualTo(7)
            .jsonPath("$.data.attributes.sections[0].data.image.url").isEqualTo("/api/v1/public/media/$assetId/logo.png")
            .jsonPath("$.data.attributes.publishedAt").isEqualTo("2026-01-01T10:00:00.000000Z")
        web.get().uri("/api/v1/posts?filter[slug]=primer-post&page[number]=1&page[size]=1").header("Authorization", "Bearer $siteKey").exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.meta.page.total").isEqualTo(1).jsonPath("$.meta.page.perPage").isEqualTo(1)
            .jsonPath("$.data[0].id").isEqualTo("1")
        web.get().uri("/api/v1/cpt-entries?filter[cptId]=11").header("Authorization", "Bearer $siteKey").exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(1).jsonPath("$.data[0].id").isEqualTo("50")
            .jsonPath("$.data[0].relationships.cpts.data.id").isEqualTo("11")
            .jsonPath("$.data[0].attributes.sections[0].data.price").isEqualTo(19.9)
        web.get().uri("/api/v1/categories?filter[id]=71").header("Authorization", "Bearer $siteKey").exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data[0].attributes.name").isEqualTo("Camisas").jsonPath("$.data[0].attributes.isEnabled").isEqualTo(true)
            .jsonPath("$.data[0].relationships.parent.data.id").isEqualTo("70")
        web.get().uri("/api/v1/legals").header("Authorization", "Bearer $siteKey").exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data[0].attributes.title").isEqualTo("Privacidad")

        // GraphQL: secciones tipadas, archivos heredados con URL pública, categorías con jerarquía y opciones de los campos.
        web.post().uri("/graphql").header("Authorization", "Bearer $siteKey").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("query" to "{ post(slug: \"primer-post\") { title seoMeta { title noindex } availableLocales type { apiId } sections { order component group { slug fieldDefinitions { name widget required localized options instructions subFields { name localized } } } media { field url } } } " +
                "category(slug: \"camisas\") { name parent { name children { slug } } } categories { slug } legals { total } }")).exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.errors").doesNotExist()
            .jsonPath("$.data.post.title").isEqualTo("Primer post").jsonPath("$.data.post.seoMeta.title").isEqualTo("SEO").jsonPath("$.data.post.seoMeta.noindex").isEqualTo(false)
            .jsonPath("$.data.post.type.apiId").isEqualTo("post").jsonPath("$.data.post.availableLocales.length()").isEqualTo(2)
            .jsonPath("$.data.post.sections[0].group.slug").isEqualTo("hero-banner")
            .jsonPath("$.data.post.sections[0].media[0].field").isEqualTo("image")
            .jsonPath("$.data.post.sections[0].media[0].url").isEqualTo("/api/v1/public/media/legacy/7/logo.png")
            .jsonPath("$.data.post.sections[0].group.fieldDefinitions[?(@.name == 'heading')].required").isEqualTo(true)
            .jsonPath("$.data.post.sections[0].group.fieldDefinitions[?(@.name == 'heading')].localized").isEqualTo(true)
            .jsonPath("$.data.post.sections[0].group.fieldDefinitions[?(@.name == 'opts')].options[0].value").isEqualTo("uno")
            .jsonPath("$.data.post.sections[0].group.fieldDefinitions[?(@.name == 'opts')].instructions").isEqualTo("Elige")
            .jsonPath("$.data.post.sections[0].group.fieldDefinitions[?(@.name == 'buttons')].subFields.length()").isEqualTo(2)
            .jsonPath("$.data.category.parent.name").isEqualTo("Ropa").jsonPath("$.data.category.parent.children[0].slug").isEqualTo("camisas")
            .jsonPath("$.data.categories.length()").isEqualTo(2).jsonPath("$.data.legals.total").isEqualTo(1)
        web.get().uri("/api/v1/schema").header("Authorization", "Bearer $siteKey").exchange().expectStatus().isOk.expectBody()
            .jsonPath("$.default_locale").isEqualTo("es").jsonPath("$.groups[0].slug").isEqualTo("hero-banner")
            .jsonPath("$.groups[0].fields[1].sub_fields.length()").isEqualTo(2)
        val ts = web.get().uri("/api/v1/schema?format=typescript").header("Authorization", "Bearer $siteKey").exchange().expectStatus().isOk
            .expectBody(String::class.java).returnResult().responseBody!!
        assertTrue("__component: 'heroBannerSection'" in ts && "buttons?: Array<{ label?: string; url?: string }>" in ts, ts)

        // «Solo lo que falta» respeta lo editado y lo borrado en el panel nuevo, y completa metadatos y ajustes que falten.
        db.sql("UPDATE entries SET data = jsonb_set(data, '{es,title}', '\"Editado\"') WHERE legacy_ref = 'posts:1'").fetch().rowsUpdated().awaitSingle()
        db.sql("UPDATE entries SET deleted_at = now() WHERE legacy_ref = 'pages:5'").fetch().rowsUpdated().awaitSingle()
        db.sql("UPDATE content_types SET meta = '{\"fields\": {\"opts\": {\"ui\": \"radio\", \"options\": null}, \"nuevo\": {\"ui\": \"text\"}}}' WHERE api_id = 'heroBannerSection'").fetch().rowsUpdated().awaitSingle()
        importer().run(ImportOptions(onlyMissing = true))
        suspend fun text(sql: String) = db.sql(sql).map { r, _ -> r.get(0, String::class.java)!! }.one().awaitSingle()
        assertEquals("Editado", text("SELECT data->'es'->>'title' FROM entries WHERE legacy_ref = 'posts:1'"))
        assertEquals("true", text("SELECT (deleted_at IS NOT NULL)::text FROM entries WHERE legacy_ref = 'pages:5'"))
        val meta = "FROM content_types WHERE api_id = 'heroBannerSection'"
        assertEquals("radio", text("SELECT meta->'fields'->'opts'->>'ui' $meta")); assertEquals("uno", text("SELECT meta->'fields'->'opts'->'options'->0->>'value' $meta"))
        assertEquals("text", text("SELECT meta->'fields'->'nuevo'->>'ui' $meta")); assertEquals("hero-banner", text("SELECT meta->'group'->>'slug' $meta"))
        assertEquals("text", text("SELECT meta->'fields'->'heading'->>'ui' $meta"))

        // Clave sin `drafts:read`: el borrador no aparece (igual que ScopesToVisible del PHP).
        val publicKey = "cms_live_" + "P".repeat(40)
        val projectId = team.projectId!!
        db.sql("INSERT INTO api_keys (project_id, name, environment, key_prefix, token_hash, abilities) VALUES (:p, 'pub', 'live', :pre, :h, ARRAY['entries:read'])")
            .bind("p", projectId).bind("pre", publicKey.take(16))
            .bind("h", MessageDigest.getInstance("SHA-256").digest(publicKey.toByteArray()).joinToString("") { "%02x".format(it) })
            .fetch().rowsUpdated().awaitSingle()
        web.get().uri("/api/v1/posts").header("Authorization", "Bearer $publicKey").exchange()
            .expectStatus().isOk.expectBody().jsonPath("$.data.length()").isEqualTo(1)
        web.get().uri("/api/v1/posts/2").header("Authorization", "Bearer $publicKey").exchange().expectStatus().isNotFound
        web.get().uri("/api/v1/posts").exchange().expectStatus().isUnauthorized
    }
}
