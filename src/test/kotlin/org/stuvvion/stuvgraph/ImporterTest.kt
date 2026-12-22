package org.stuvvion.stuvgraph

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.content.domain.SchemaValidator
import org.stuvvion.stuvgraph.importer.application.ExistingAsset
import org.stuvvion.stuvgraph.importer.application.ExistingRows
import org.stuvvion.stuvgraph.importer.application.ImportOptions
import org.stuvvion.stuvgraph.importer.application.ImportSink
import org.stuvvion.stuvgraph.importer.application.ImportedAsset
import org.stuvvion.stuvgraph.importer.application.LegacyImporter
import org.stuvvion.stuvgraph.importer.application.MediaUploader
import org.stuvvion.stuvgraph.importer.domain.EntryDraft
import org.stuvvion.stuvgraph.importer.domain.LegacyApiKey
import org.stuvvion.stuvgraph.importer.domain.LegacyCategory
import org.stuvvion.stuvgraph.importer.domain.LegacyCptEntry
import org.stuvvion.stuvgraph.importer.domain.LegacyDocument
import org.stuvvion.stuvgraph.importer.domain.LegacyField
import org.stuvvion.stuvgraph.importer.domain.LegacyGroup
import org.stuvvion.stuvgraph.importer.domain.LegacyJson
import org.stuvvion.stuvgraph.importer.domain.LegacyLegal
import org.stuvvion.stuvgraph.importer.domain.LegacyMapping
import org.stuvvion.stuvgraph.importer.domain.LegacyMedia
import org.stuvvion.stuvgraph.importer.domain.LegacyPlanner
import org.stuvvion.stuvgraph.importer.domain.LegacySection
import org.stuvvion.stuvgraph.importer.domain.LegacySetting
import org.stuvvion.stuvgraph.importer.domain.LegacySnapshot
import org.stuvvion.stuvgraph.importer.domain.LegacyTeam
import org.stuvvion.stuvgraph.importer.domain.LegacyValue
import org.stuvvion.stuvgraph.importer.domain.LegacyWebhook
import org.stuvvion.stuvgraph.importer.domain.TypeDraft
import org.stuvvion.stuvgraph.shared.domain.SecretCipher
import org.stuvvion.stuvgraph.webhooks.domain.WebhookEvents

private val NOW: Instant = Instant.parse("2026-12-12T12:00:00Z")
private val ORG: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000aa")

/** Datos de ejemplo con la forma real del CMS PHP: grupo con repetidor, campos traducibles y compartidos, CPT standalone. */
fun legacySample(): LegacySnapshot {
    val team = LegacyTeam(1, "Acme", "acme", ORG, "es", listOf("es", "en"))
    val orphan = LegacyTeam(2, "Sin org", "sin-org", null, "en", listOf("en"))
    val hero = LegacyGroup(10, 1, "Hero", "hero-banner", null, true, 1, false)
    val product = LegacyGroup(11, 1, "Productos", "products", "Catálogo", true, 2, true)
    val fields = listOf(
        LegacyField(100, 10, "Título", "heading", "text", true, true, 1, null, null),
        LegacyField(101, 10, "Color", "bg-color", "colorpicker", false, false, 2, null, null),
        LegacyField(102, 10, "Botones", "buttons", "repeater", false, false, 3, null, null),
        LegacyField(103, 10, "Texto", "label", "text", false, true, 1, 102, null),
        LegacyField(104, 10, "Enlace", "url", "text", false, false, 2, 102, null),
        LegacyField(105, 10, "Imagen", "image", "image", false, false, 4, null, null),
        LegacyField(110, 11, "Precio", "price", "number", false, false, 1, null, null),
        LegacyField(111, 11, "Etiquetas", "tags", "checkbox", true, false, 2, null, "Elige varias", listOf(mapOf("label" to "A", "value" to "a")), mapOf("max" to 3L), "a"),
    )
    val sections = listOf(
        LegacySection(1000, 10, "posts:1", 0, null),
        LegacySection(1001, 11, "cpt_entries:50", 0, null),
    )
    val values = listOf(
        LegacyValue(1000, 100, 0, "es", "Hola"), LegacyValue(1000, 100, 0, "en", "Hello"),
        LegacyValue(1000, 101, 0, null, "#ff0000"),
        LegacyValue(1000, 103, 0, "es", "Comprar"), LegacyValue(1000, 103, 0, "en", "Buy"), LegacyValue(1000, 104, 0, null, "/buy"),
        LegacyValue(1000, 103, 1, "es", "Ver"), LegacyValue(1000, 104, 1, null, "/see"),
        LegacyValue(1000, 105, 0, null, """{"id":7,"url":"/storage/7/a.png"}"""),
        LegacyValue(1001, 110, 0, null, "19.90"), LegacyValue(1001, 111, 0, null, """["a","b"]"""),
    )
    val docs = listOf(
        LegacyDocument("posts", 1, 1, mapOf("es" to "Primer post", "en" to "First post"), mapOf("es" to "<p>Hola</p>"), "Primer Post!", "published",
            Instant.parse("2026-01-01T00:00:00Z"), mapOf("title" to "SEO"), null, null),
        LegacyDocument("pages", 2, 1, mapOf("" to "Inicio"), emptyMap(), "inicio", "draft", null, null, null, null),
        LegacyDocument("pages", 3, 1, mapOf("es" to "Otra"), emptyMap(), "inicio", "published", Instant.parse("2027-01-01T00:00:00Z"), null, null, null),
        LegacyDocument("posts", 9, 2, mapOf("en" to "Orphan"), emptyMap(), "orphan", "draft", null, null, null, null),
    )
    return LegacySnapshot(
        teams = listOf(team, orphan),
        groups = listOf(hero, product),
        fields = fields, sections = sections, values = values, documents = docs,
        cptEntries = listOf(LegacyCptEntry(50, 1, 11, "Zapato", "zapato", "published", null, null)),
        legals = listOf(LegacyLegal(60, 1, "Privacidad", "privacidad", "<p>…</p>", true, null, null)),
        categories = listOf(
            LegacyCategory(70, 1, "Ropa", "ropa", null, 1, true, null, null, null, null),
            LegacyCategory(71, 1, "Camisas", "camisas", null, 2, true, 70, mapOf("color" to "azul"), null, null),
        ),
        apiKeys = listOf(
            LegacyApiKey(80, 1, "Sitio", "live", "cms_live_abcdefghijklmn", "a".repeat(64), listOf("*:read", "drafts:read"), null, null),
            LegacyApiKey(81, 1, "Usuarios", "live", "cms_live_x", "b".repeat(64), listOf("users:read"), null, null),
        ),
        webhooks = listOf(
            LegacyWebhook(90, 1, "Deploy", "live", "https://hooks.example.com/x", listOf("post.created", "page.updated", "user.created"), "s3cr3t", true),
            LegacyWebhook(91, 1, "Local", "live", "http://localhost/x", listOf("entry.deleted"), null, true),
        ),
        media = listOf(
            LegacyMedia(7, 1, "a.png", "Logo", "image/png", 4, "public", "/marca", "Logo de Acme", null),
            LegacyMedia(8, 1, "virus.exe", null, "application/x-msdownload", 4, "public", "/", null, null),
        ),
        settings = listOf(
            LegacySetting(1, "site", "name", "Acme"), LegacySetting(1, "seo", "meta_title", "Inicio"), LegacySetting(1, "seo", "og_image", null),
            LegacySetting(1, "email", "credentials", mapOf("password" to "s3cr3t")), LegacySetting(1, "email", "smtp", mapOf("host" to "mail", "password" to "s3cr3t")),
            LegacySetting(1, "shop", "currency", "USD"), LegacySetting(2, "site", "name", "Otro"),
        ),
    )
}

class ImporterTest {

    @Test
    fun `mapping helpers`() {
        assertEquals("heroBanner", LegacyMapping.apiId("hero-banner"))
        assertEquals("heroBannerSection", LegacyMapping.apiId("hero-banner", "Section"))
        assertEquals("t2024Promo", LegacyMapping.apiId("2024 promo"))
        assertEquals("bg_color", LegacyMapping.fieldName("bg-color"))
        assertEquals("f_1st", LegacyMapping.fieldName("1st"))
        assertEquals("primer-post", LegacyMapping.slug("Primer Post!"))
        assertEquals("cafe-con-leche", LegacyMapping.slug("Café con leche"))
        assertNull(LegacyMapping.slug("  "))
        assertEquals(19.9, LegacyMapping.value("19.90", "number"))
        assertEquals(listOf("a", "b"), LegacyMapping.value("""["a","b"]""", "checkbox"))
        assertEquals(mapOf("x" to 1L, "y" to listOf(true, null, "é\n")), LegacyJson.parse("""{"x":1,"y":[true,null,"é\n"]}"""))
        val (st, _, pub) = LegacyMapping.status("published", null, NOW)
        assertEquals(EntryStatus.PUBLISHED, st); assertEquals(NOW, pub)
        assertEquals(EntryStatus.SCHEDULED, LegacyMapping.status("published", NOW.plusSeconds(60), NOW).first)
        assertEquals(listOf("entries:read", "content-types:read", "media:read", "drafts:read") to emptyList(), LegacyMapping.abilities(listOf("*:read", "drafts:read")))
        assertEquals(emptyList<String>() to listOf("users:read"), LegacyMapping.abilities(listOf("users:read")))
        val (events, dropped) = LegacyMapping.webhookEvents(listOf("post.created", "page.created", "media.uploaded", "user.created"), WebhookEvents.CATALOG)
        assertEquals(setOf("entry.created", "media.uploaded"), events); assertEquals(listOf("user.created"), dropped)
    }

    @Test
    fun `planner builds valid types and entries in the shape of the PHP API`() {
        val snap = legacySample()
        val plan = LegacyPlanner(snap, NOW).plan(snap.teams[0])
        val byApi = plan.types.associateBy { it.apiId }
        assertEquals(ContentKind.COMPONENT, byApi.getValue("heroBannerSection").kind)
        val buttons = byApi.getValue("heroBannerSection").fields.first { it.name == "buttons" }
        assertEquals(FieldType.COMPONENT, buttons.type); assertTrue(buttons.repeatable); assertEquals("heroBannerButtonsItem", buttons.component)
        assertEquals(FieldType.JSON, byApi.getValue("heroBannerSection").fields.first { it.name == "image" }.type)
        assertEquals(ContentKind.COLLECTION, byApi.getValue("products").kind)
        assertTrue(listOf("post", "page", "legal", "category").all { it in byApi })

        // Todas las definiciones pasan la validación de esquema de StuvGraph 2.
        val componentIds = plan.types.filter { it.kind == ContentKind.COMPONENT }.map { it.apiId }.toSet()
        val typeIds = plan.types.map { it.apiId }.toSet()
        plan.types.forEach { t -> SchemaValidator.validateDefinitions(t.fields, componentIds, typeIds).let { assertTrue(it.isEmpty(), "${t.apiId}: $it") } }

        val post = plan.entries.first { it.legacyRef == "posts:1" }
        assertEquals("primer-post", post.slug); assertEquals(EntryStatus.PUBLISHED, post.status)
        val es = post.data.getValue("es"); val en = post.data.getValue("en")
        assertEquals("Primer post", es["title"]); assertEquals("First post", en["title"])
        @Suppress("UNCHECKED_CAST") val blockEs = (es["sections"] as List<Map<String, Any?>>).single()
        @Suppress("UNCHECKED_CAST") val blockEn = (en["sections"] as List<Map<String, Any?>>).single()
        assertEquals("heroBannerSection", blockEs["__component"])
        assertEquals("Hola", blockEs["heading"]); assertEquals("Hello", blockEn["heading"]); assertEquals("#ff0000", blockEn["bg_color"])
        assertEquals(listOf(mapOf("label" to "Comprar", "url" to "/buy"), mapOf("label" to "Ver", "url" to "/see")), blockEs["buttons"])
        assertEquals(listOf(mapOf("label" to "Buy", "url" to "/buy"), mapOf("url" to "/see")), blockEn["buttons"])
        assertEquals(mapOf("id" to 7L, "url" to "/storage/7/a.png"), blockEs["image"])

        // Los datos del idioma por defecto validan contra su tipo (lo que el panel exigirá al editar).
        val components = plan.types.filter { it.kind == ContentKind.COMPONENT }.associate { it.apiId to it.fields }
        for (e in plan.entries) {
            val type = byApi.getValue(e.typeApiId)
            for ((loc, values) in e.data) {
                val fields = if (loc == "es") type.fields else type.fields.filter { it.localized }
                assertEquals(emptyMap(), SchemaValidator.validateValues(fields, values, components, loc == "es"), "${e.legacyRef} $loc")
            }
        }

        val page = plan.entries.first { it.legacyRef == "pages:2" }
        assertEquals("Inicio", page.data.getValue("es")["title"])
        val dup = plan.entries.first { it.legacyRef == "pages:3" }
        assertEquals("inicio-3", dup.slug); assertEquals(EntryStatus.SCHEDULED, dup.status)
        val product = plan.entries.first { it.legacyRef == "cpt_entries:50" }
        @Suppress("UNCHECKED_CAST")
        assertEquals(mapOf("__component" to "productsSection", "price" to 19.9, "tags" to listOf("a", "b")), (product.data.getValue("es")["sections"] as List<Any?>).single())
        assertEquals(mapOf("parent" to "categories:70"), plan.entries.first { it.legacyRef == "categories:71" }.pendingReferences)
        assertTrue(plan.entries.none { it.legacyRef == "posts:9" })
    }

    @Test
    fun `importer is idempotent, skips unlinked teams and reports what it could not migrate`() = runBlocking<Unit> {
        val sink = FakeSink(); val uploaded = mutableMapOf<String, ByteArray>()
        val uploader = object : MediaUploader {
            override val configured = true
            override suspend fun put(key: String, bytes: ByteArray, contentType: String) { uploaded[key] = bytes }
        }
        val cipher = object : SecretCipher { override fun encrypt(plain: String) = "enc:$plain"; override fun decrypt(encrypted: String) = encrypted.removePrefix("enc:") }
        val importer = LegacyImporter({ legacySample() }, sink, { m -> if (m.id == 7L) byteArrayOf(1, 2, 3, 4) else null }, uploader, cipher, Clock.fixed(NOW, ZoneOffset.UTC))

        val dry = importer.run(ImportOptions(dryRun = true))
        assertTrue(sink.entries.isEmpty()); assertEquals(true, dry.dryRun)

        val first = importer.run()
        val acme = first.teams.first { it.teamId == 1L }
        assertEquals("el equipo no está vinculado a una organización de Management (teams.management_organization_id)", first.teams.first { it.teamId == 2L }.skipped)
        assertEquals(acme.source["entries"], acme.imported["entries"])
        assertEquals(1, acme.imported["apiKeys"]); assertEquals(listOf("entries:read", "content-types:read", "media:read", "drafts:read"), sink.keys.values.single())
        assertEquals(1, uploaded.size); assertEquals(1, acme.imported["media"])
        assertTrue(acme.warnings.any { "virus.exe" in it }); assertTrue(acme.warnings.any { "user.created" in it }); assertTrue(acme.warnings.any { "URL no permitida" in it })
        assertEquals(setOf("entry.created", "entry.updated") to true, sink.hooks.getValue(90L).let { it.first to it.second })
        assertEquals(false, sink.hooks.getValue(91L).second)
        assertEquals("enc:s3cr3t", sink.hooks.getValue(90L).third)
        assertEquals(sink.entries.getValue("categories:70"), sink.refs.getValue("categories:71" to "parent"))
        assertEquals(listOf("es", "en"), sink.projects.values.single().locales)

        // Ajustes: sin secretos, sin grupos ajenos y sin mezclar equipos.
        assertEquals(mapOf("general" to mapOf("name" to "Acme"), "seo" to mapOf("meta_title" to "Inicio"), "email" to mapOf("smtp" to mapOf("host" to "mail"))), sink.settings.toMap())
        assertTrue(acme.warnings.any { "email.credentials" in it && "shop.currency" in it }); assertTrue(acme.warnings.none { "s3cr3t" in it })

        val second = importer.run()
        assertEquals(1, sink.projects.size); assertEquals(acme.imported, second.teams.first { it.teamId == 1L }.imported)
        assertEquals(1, uploaded.size, "el archivo ya importado no se vuelve a subir")
        assertEquals(sink.entries.size, legacySample().documents.count { it.teamId == 1L } + 1 + 1 + 2)

        // Solo lo que falta: no reescribe lo que ya existe (pudo editarse en el panel nuevo) y crea lo que no está.
        sink.written.clear(); sink.entries.remove("posts:1"); sink.settings["general"] = mapOf("name" to "Editado")
        val catchUp = importer.run(ImportOptions(onlyMissing = true)).teams.first { it.teamId == 1L }
        assertEquals(listOf("posts:1"), sink.written.toList()); assertEquals(sink.types.keys, sink.filled.toSet())
        assertEquals("Editado", sink.settings.getValue("general")["name"])
        assertEquals(acme.imported, catchUp.imported)
    }

    @Test
    fun `field groups keep everything the editor of the PHP CMS defined`() {
        val snap = legacySample()
        val products = LegacyPlanner(snap, NOW).plan(snap.teams[0]).types.first { it.apiId == "productsSection" }
        val tags = (products.meta["fields"] as Map<*, *>)["tags"]
        assertEquals(mapOf("ui" to "checkbox", "options" to listOf(mapOf("label" to "A", "value" to "a")), "settings" to mapOf("max" to 3L), "default" to "a", "translatable" to false, "required" to true), tags)
        assertEquals("Elige varias", products.fields.first { it.name == "tags" }.description)
    }
}

class FakeSink : ImportSink {
    val projects = mutableMapOf<Long, LegacyTeam>(); val projectIds = mutableMapOf<Long, UUID>()
    val types = mutableMapOf<String, UUID>(); val entries = mutableMapOf<String, UUID>()
    val refs = mutableMapOf<Pair<String, String>, UUID>(); val keys = mutableMapOf<String, List<String>>()
    val hooks = mutableMapOf<Long, Triple<Set<String>, Boolean, String>>(); val assets = mutableMapOf<Long, ImportedAsset>()
    val settings = mutableMapOf<String, Map<String, Any?>>(); val filled = mutableListOf<String>(); val written = mutableListOf<String>()
    override suspend fun existing(team: LegacyTeam) = projectIds[team.id]?.let { ExistingRows(it, types.toMap(), entries.toMap(), keys.keys.toSet(), hooks.keys.toSet()) }
    override suspend fun fillTypeMeta(projectId: UUID, type: TypeDraft) { filled += type.apiId }
    override suspend fun fillSettings(projectId: UUID, section: String, values: Map<String, Any?>) { settings[section] = values + settings[section].orEmpty() }
    override suspend fun upsertProject(team: LegacyTeam, organizationId: UUID): UUID { projects[team.id] = team; return projectIds.getOrPut(team.id) { UUID.randomUUID() } }
    override suspend fun upsertType(projectId: UUID, type: TypeDraft) = types.getOrPut(type.apiId) { UUID.randomUUID() }
    override suspend fun upsertEntry(projectId: UUID, typeId: UUID, entry: EntryDraft): UUID { written += entry.legacyRef; return entries.getOrPut(entry.legacyRef) { UUID.randomUUID() } }
    override suspend fun setReference(projectId: UUID, entryId: UUID, locale: String, field: String, targetId: UUID) {
        refs[entries.entries.first { it.value == entryId }.key to field] = targetId
    }
    override suspend fun upsertApiKey(projectId: UUID, key: LegacyApiKey, abilities: List<String>): Boolean { keys[key.tokenHash] = abilities; return true }
    override suspend fun upsertWebhook(projectId: UUID, hook: LegacyWebhook, events: Set<String>, active: Boolean, secretEnc: String, replaceSecret: Boolean) {
        val keep = hooks[hook.id]?.third
        hooks[hook.id] = Triple(events, active, if (replaceSecret || keep == null) secretEnc else keep)
    }
    override suspend fun findAsset(projectId: UUID, legacyId: Long) = assets[legacyId]?.let { ExistingAsset(it.id, it.size, true) }
    override suspend fun upsertAsset(projectId: UUID, asset: ImportedAsset) { assets[asset.legacyId] = asset }
    override suspend fun requestIndex(projectId: UUID, entryId: UUID) {}
    override suspend fun counts(projectId: UUID) = mapOf("entries" to entries.size.toLong())
}
