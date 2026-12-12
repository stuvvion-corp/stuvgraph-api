package org.stuvvion.stuvgraph.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.content.domain.FieldValidation
import org.stuvvion.stuvgraph.content.domain.SchemaValidator

class SchemaValidatorTest {
    private val title = FieldDefinition("title", type = FieldType.TEXT, required = true, validation = FieldValidation(maxLength = 10))
    private val hero = listOf(FieldDefinition("heading", type = FieldType.TEXT, required = true), FieldDefinition("cta", type = FieldType.URL))
    private val components = mapOf("hero" to hero, "quote" to listOf(FieldDefinition("text", type = FieldType.TEXT, required = true)))

    @Test fun `required and length are enforced only where they apply`() {
        assertEquals("required", SchemaValidator.validateValues(listOf(title), emptyMap(), components, requireAll = true)["title"])
        assertTrue(SchemaValidator.validateValues(listOf(title), emptyMap(), components, requireAll = false).isEmpty())
        assertEquals("max length 10", SchemaValidator.validateValues(listOf(title), mapOf("title" to "x".repeat(11)), components, true)["title"])
    }

    @Test fun `unknown fields are rejected`() {
        assertEquals("unknown field", SchemaValidator.validateValues(listOf(title), mapOf("title" to "ok", "evil" to 1), components, true)["evil"])
    }

    @Test fun `scalar types are checked`() {
        val fields = listOf(
            FieldDefinition("n", type = FieldType.INTEGER, validation = FieldValidation(min = 1.0, max = 5.0)),
            FieldDefinition("d", type = FieldType.DATE), FieldDefinition("c", type = FieldType.COLOR),
            FieldDefinition("e", type = FieldType.ENUM, validation = FieldValidation(options = listOf("a", "b"))),
            FieldDefinition("loc", type = FieldType.LOCATION), FieldDefinition("mail", type = FieldType.EMAIL),
        )
        val errors = SchemaValidator.validateValues(fields, mapOf("n" to 9, "d" to "12/12/2026", "c" to "red", "e" to "z", "loc" to mapOf("lat" to 99, "lng" to 0), "mail" to "nope"), emptyMap(), true)
        assertEquals(setOf("n", "d", "c", "e", "loc", "mail"), errors.keys)
        assertTrue(SchemaValidator.validateValues(fields, mapOf("n" to 3, "d" to "2026-12-12", "c" to "#aabbcc", "e" to "a", "loc" to mapOf("lat" to -0.18, "lng" to -78.47), "mail" to "a@b.ec"), emptyMap(), true).isEmpty())
    }

    @Test fun `components and dynamic zones validate nested values with paths`() {
        val fields = listOf(
            FieldDefinition("hero", type = FieldType.COMPONENT, component = "hero"),
            FieldDefinition("blocks", type = FieldType.DYNAMIC_ZONE, components = listOf("hero", "quote")),
        )
        val errors = SchemaValidator.validateValues(fields, mapOf(
            "hero" to mapOf("cta" to "ftp://x"),
            "blocks" to listOf(mapOf("__component" to "quote", "text" to "hola"), mapOf("__component" to "gallery")),
        ), components, true)
        assertEquals("required", errors["hero.heading"])
        assertEquals("invalid url", errors["hero.cta"])
        assertEquals("not allowed here", errors["blocks[1].__component"])
    }

    @Test fun `definitions need valid names, options and known targets`() {
        val errors = SchemaValidator.validateDefinitions(listOf(
            FieldDefinition("Bad Name", type = FieldType.TEXT),
            FieldDefinition("kind", type = FieldType.ENUM),
            FieldDefinition("author", type = FieldType.REFERENCE, references = listOf("person")),
            FieldDefinition("body", type = FieldType.DYNAMIC_ZONE, components = listOf("hero")),
        ), componentApiIds = setOf("hero"), typeApiIds = setOf("post"))
        assertEquals(setOf("fields[0].name", "fields[1].validation.options", "fields[2].references"), errors.keys)
    }
}
