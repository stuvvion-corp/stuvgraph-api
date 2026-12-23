package org.stuvvion.stuvgraph.studio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.application.TypeSettingsCommand
import org.stuvvion.stuvgraph.content.domain.BaseStructure
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.studio.domain.PluginRules
import org.stuvvion.stuvgraph.studio.domain.SeoAnalyzer
import org.stuvvion.stuvgraph.studio.domain.SeoInput
import org.stuvvion.stuvgraph.studio.domain.SettingsPolicy
import org.stuvvion.stuvgraph.support.World

class StudioTest {
    @Test fun `bootstrap creates the base structure once`() = runTest {
        val w = World()
        val first = w.content.bootstrap(w.ctx())
        assertEquals(BaseStructure.API_IDS, first.map { it.apiId }.toSet())
        assertEquals(4, w.content.bootstrap(w.ctx()).size)
        assertFailsWith<ForbiddenOperationException> { w.content.bootstrap(w.ctx(Abilities.ENTRIES_READ)) }
    }

    @Test fun `types keep editor meta and cannot be deleted while in use`() = runTest {
        val w = World()
        w.content.bootstrap(w.ctx())
        val hero = w.content.createType(w.ctx(), CreateTypeCommand("heroSection", "Hero", null, ContentKind.COMPONENT,
            listOf(FieldDefinition("headline", type = FieldType.TEXT)), mapOf("contentType" to "page", "fields" to mapOf("headline" to mapOf("ui" to "textarea")))))
        assertEquals("page", hero.meta["contentType"])
        val page = w.content.getType(w.ctx(), "page")
        w.content.updateType(w.ctx(), "page", page.name, null, page.fields + FieldDefinition("sections", type = FieldType.DYNAMIC_ZONE, components = listOf("heroSection")))
        assertFailsWith<ConflictException> { w.content.deleteType(w.ctx(), "heroSection") }
        assertFailsWith<ConflictException> { w.content.deleteType(w.ctx(), "post") }
        w.content.updateType(w.ctx(), "page", page.name, null, page.fields)
        val off = w.content.updateType(w.ctx(), "heroSection", "Hero", null, hero.fields, TypeSettingsCommand(null, false, 7))
        assertEquals(false, off.active); assertEquals(7, off.sortOrder)
        w.content.deleteType(w.ctx(), "heroSection")
        assertTrue(w.content.listTypes(w.ctx()).none { it.apiId == "heroSection" })
    }

    @Test fun `settings split secrets and reject unknown sections`() {
        val (public, secrets) = SettingsPolicy.split(mapOf("host" to "smtp.example.com", "password" to "s3cr3t", "api_key" to ""))
        assertEquals(mapOf("host" to "smtp.example.com"), public)
        assertEquals(mapOf("password" to "s3cr3t"), secrets)
        val view = SettingsPolicy.view(public, secrets.keys)
        assertEquals("", view["password"]); assertEquals(true, view["password_configured"])
        assertFailsWith<InvalidInputException> { SettingsPolicy.section("../etc") }
    }

    @Test fun `seo analyzer scores a good page above a bad one`() {
        val body = (1..320).joinToString(" ") { "palabra" }
        val good = SeoAnalyzer.analyze(SeoInput(null, null, """
            <html lang="es"><head><title>Guía completa de café de especialidad en casa</title>
            <meta name="description" content="Aprende a preparar café de especialidad en casa con métodos sencillos, molienda correcta y agua a la temperatura ideal.">
            <meta name="viewport" content="width=device-width"><link rel="canonical" href="https://x.com/cafe">
            <meta property="og:title" content="Café"><meta property="og:image" content="https://x.com/a.jpg">
            <script type="application/ld+json">{}</script></head>
            <body><h1>Café</h1><h2>Métodos</h2><p>$body</p><img src="a.jpg" alt="Taza"><a href="/otra">otra</a></body></html>""".trimIndent(), url = "https://x.com/cafe"))
        val bad = SeoAnalyzer.analyze(SeoInput(null, null, "<html><body><img src=a.jpg><p>hola</p></body></html>", url = "https://x.com"))
        assertTrue(good.score >= 90, "good=${good.score} ${good.checks}")
        assertTrue(bad.score < 30, "bad=${bad.score}")
        assertEquals(1, bad.stats["imagesWithoutAlt"])
    }


    @Test fun `plugins need a unique slug, a name and an https address`() {
        fun plugin(vararg p: Pair<String, Any?>) = mapOf<String, Any?>("slug" to "reloj", "name" to "Reloj", "url" to "https://plugins.example.com/reloj") + p
        PluginRules.check(listOf(plugin(), plugin("slug" to "local", "url" to "http://localhost:4000/x"), mapOf("slug" to "heredado", "name" to "Del CMS")))
        listOf(plugin("url" to "http://example.com"), plugin("url" to "javascript:alert(1)"), plugin("url" to "http://localhost.evil.com"), plugin("url" to "https://u:p@example.com"), plugin("slug" to "Reloj X"), plugin("name" to " "))
            .forEach { assertFailsWith<InvalidInputException>(it.toString()) { PluginRules.check(listOf(it)) } }
        assertFailsWith<InvalidInputException> { PluginRules.check(listOf(plugin(), plugin())) }
    }
}
