package org.stuvvion.stuvgraph.content

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.application.TypeSettingsCommand
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.support.World

class ContentServiceTest {
    private val post = CreateTypeCommand("post", "Post", null, ContentKind.COLLECTION, listOf(
        FieldDefinition("title", type = FieldType.TEXT, required = true, localized = true),
        FieldDefinition("body", type = FieldType.MARKDOWN, localized = true),
        FieldDefinition("rating", type = FieldType.INTEGER),
    ))

    @Test fun `drafts are invisible without drafts read, in lists and by id`() = runTest {
        val w = World()
        w.content.createType(w.ctx(), post)
        val e = w.content.createEntry(w.ctx(), "post", SaveEntryCommand("hola", null, mapOf("title" to "Hola"), null))
        val reader = w.ctx(Abilities.ENTRIES_READ)
        assertEquals(0, w.content.listEntries(reader, "post", ListEntriesCommand(null, null, null, null, 1, 25)).total)
        assertFailsWith<NotFoundException> { w.content.getEntry(reader, "post", "hola") }
        w.content.publish(w.ctx(), e.id, null)
        assertEquals("Hola", w.content.getEntry(reader, "post", "hola").valuesFor("es", "es")["title"])
    }

    @Test fun `translations only accept localized fields and fall back per field`() = runTest {
        val w = World()
        w.content.createType(w.ctx(), post)
        val e = w.content.createEntry(w.ctx(), "post", SaveEntryCommand(null, "es", mapOf("title" to "Hola", "rating" to 4), null))
        assertFailsWith<InvalidInputException> { w.content.updateEntry(w.ctx(), "post", e.id, SaveEntryCommand(null, "en", mapOf("rating" to 5), null)) }
        val en = w.content.updateEntry(w.ctx(), "post", e.id, SaveEntryCommand(null, "en", mapOf("title" to "Hello"), null))
        assertEquals(mapOf("title" to "Hello", "rating" to 4), en.valuesFor("en", "es"))
        assertFailsWith<InvalidInputException> { w.content.updateEntry(w.ctx(), "post", e.id, SaveEntryCommand(null, "fr", mapOf("title" to "Salut"), null)) }
    }

    @Test fun `every save is a version, restore creates a new draft, stale writes conflict`() = runTest {
        val w = World()
        w.content.createType(w.ctx(), post)
        val e = w.content.createEntry(w.ctx(), "post", SaveEntryCommand(null, null, mapOf("title" to "v1"), null))
        w.content.updateEntry(w.ctx(), "post", e.id, SaveEntryCommand(null, null, mapOf("title" to "v2"), null, expectedVersion = 1))
        assertFailsWith<ConflictException> { w.content.updateEntry(w.ctx(), "post", e.id, SaveEntryCommand(null, null, mapOf("title" to "lost"), null, expectedVersion = 1)) }
        val restored = w.content.restore(w.ctx(), e.id, 1)
        assertEquals("v1", restored.data["es"]?.get("title"))
        assertEquals(listOf(3, 2, 1), w.content.versions(w.ctx(), e.id).map { it.version })
    }

    @Test fun `scheduled publication happens when due`() = runTest {
        val w = World()
        w.content.createType(w.ctx(), post)
        val e = w.content.createEntry(w.ctx(), "post", SaveEntryCommand(null, null, mapOf("title" to "Luego"), null))
        val s = w.content.publish(w.ctx(), e.id, w.clock.now.plusSeconds(3600))
        assertEquals(EntryStatus.SCHEDULED, s.status)
        assertEquals(0, w.content.publishDue())
        w.clock.now = w.clock.now.plusSeconds(3601)
        assertEquals(1, w.content.publishDue())
        assertEquals(EntryStatus.PUBLISHED, w.entries.items[e.id]!!.status)
        assertTrue(w.events.events.any { it.second == "entry.published" })
    }

    @Test fun `references must point to entries of allowed types in the same project`() = runTest {
        val w = World()
        w.content.createType(w.ctx(), CreateTypeCommand("author", "Autor", null, ContentKind.COLLECTION, listOf(FieldDefinition("name", type = FieldType.TEXT))))
        w.content.createType(w.ctx(), post.copy(fields = post.fields + FieldDefinition("authors", type = FieldType.REFERENCE, references = listOf("author"), many = true)))
        val a = w.content.createEntry(w.ctx(), "author", SaveEntryCommand(null, null, mapOf("name" to "Ana"), null))
        val ok = w.content.createEntry(w.ctx(), "post", SaveEntryCommand(null, null, mapOf("title" to "x", "authors" to listOf(a.id.toString())), null))
        assertEquals(listOf(a.id), w.entries.refs[ok.id]?.get("authors"))

        val other = w.projects.add()
        val otherCtx = w.ctx(project = other)
        w.content.createType(otherCtx, CreateTypeCommand("author", "Autor", null, ContentKind.COLLECTION, listOf(FieldDefinition("name", type = FieldType.TEXT))))
        val foreign = w.content.createEntry(otherCtx, "author", SaveEntryCommand(null, null, mapOf("name" to "Eve"), null))
        assertFailsWith<InvalidInputException> {
            w.content.createEntry(w.ctx(), "post", SaveEntryCommand(null, null, mapOf("title" to "x", "authors" to listOf(foreign.id.toString())), null))
        }
        assertFailsWith<NotFoundException>("other project's entry is a 404") { w.content.getEntryById(w.ctx(), foreign.id) }
    }

    @Test fun `abilities and slugs are enforced`() = runTest {
        val w = World()
        w.content.createType(w.ctx(), post)
        assertFailsWith<ForbiddenOperationException> { w.content.createEntry(w.ctx(Abilities.ENTRIES_READ), "post", SaveEntryCommand(null, null, mapOf("title" to "x"), null)) }
        assertFailsWith<ForbiddenOperationException> { w.content.createEntry(w.ctx("*", readOnly = true), "post", SaveEntryCommand(null, null, mapOf("title" to "x"), null)) }
        w.content.createEntry(w.ctx(), "post", SaveEntryCommand("uno", null, mapOf("title" to "x"), null))
        assertFailsWith<ConflictException> { w.content.createEntry(w.ctx(), "post", SaveEntryCommand("uno", null, mapOf("title" to "y"), null)) }
        assertFailsWith<InvalidInputException> { w.content.createEntry(w.ctx(), "post", SaveEntryCommand("No Valido", null, mapOf("title" to "y"), null)) }
        assertFailsWith<NotFoundException> { w.content.createEntry(w.ctx(), "missing", SaveEntryCommand(null, null, emptyMap(), null)) }
        assertEquals(UUID::class, w.content.listTypes(w.ctx()).first().id::class)
    }

    @Test fun `public delivery needs an opted in type and only shows published entries`() = runTest {
        val w = World()
        val type = w.content.createType(w.ctx(), post)
        val project = w.projects.find(w.ctx().projectId)!!
        val e = w.content.createEntry(w.ctx(), "post", SaveEntryCommand("hola", null, mapOf("title" to "Hola"), null))
        w.content.publish(w.ctx(), e.id, null)
        w.content.createEntry(w.ctx(), "post", SaveEntryCommand("borrador", null, mapOf("title" to "Borrador"), null))
        assertFailsWith<NotFoundException> { w.content.getPublic(project, "post", "hola") }

        w.content.updateType(w.ctx(), "post", type.name, null, type.fields, TypeSettingsCommand(null, null, null, publicRead = true))
        assertEquals(e.id, w.content.getPublic(project, "post", "hola").id)
        assertFailsWith<NotFoundException> { w.content.getPublic(project, "post", "borrador") }
        val all = ListEntriesCommand(null, null, null, null, 1, 25)
        assertEquals(1, w.content.listPublic(project, "post", all).total)
        assertEquals(0, w.content.listPublic(project, "post", all.copy(status = EntryStatus.DRAFT)).total)

        w.content.updateType(w.ctx(), "post", "Otro nombre", null, type.fields, TypeSettingsCommand(null, null, null))
        assertEquals(1, w.content.listPublic(project, "post", all).total) // guardar otros cambios no lo apaga
        w.content.updateType(w.ctx(), "post", type.name, null, type.fields, TypeSettingsCommand(null, null, null, publicRead = false))
        assertFailsWith<NotFoundException> { w.content.listPublic(project, "post", all) }
    }
}
