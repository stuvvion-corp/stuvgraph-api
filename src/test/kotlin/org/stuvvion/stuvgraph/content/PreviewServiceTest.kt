package org.stuvvion.stuvgraph.content

import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.stuvvion.stuvgraph.access.adapter.output.security.HmacPreviewTokens
import org.stuvvion.stuvgraph.access.adapter.output.security.HmacStudioTokenIssuer
import org.stuvvion.stuvgraph.access.application.PreviewGrant
import org.stuvvion.stuvgraph.access.application.SsoIdentity
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.application.PreviewService
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.support.World

class PreviewServiceTest {
    private val master = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private fun tokens(clock: Clock, key: String = master) = HmacPreviewTokens(HmacStudioTokenIssuer.deriveKey(key, HmacStudioTokenIssuer.PREVIEW_LABEL), clock)
    private val post = CreateTypeCommand("post", "Post", fields = listOf(FieldDefinition("title", type = FieldType.TEXT, localized = true)))

    @Test fun `a preview shows only its own draft, in lists and by slug`() = runTest {
        val w = World(); w.content.createType(w.ctx(), post)
        val draft = w.content.createEntry(w.ctx(), "post", SaveEntryCommand("borrador", null, mapOf("title" to "A"), null))
        w.content.createEntry(w.ctx(), "post", SaveEntryCommand("otro", null, mapOf("title" to "B"), null))
        val reader = w.ctx(Abilities.ENTRIES_READ).copy(previewEntryId = draft.id)
        assertEquals(draft.id, w.content.getEntry(reader, "post", "borrador").id)
        assertFailsWith<NotFoundException> { w.content.getEntry(reader, "post", "otro") }
        suspend fun slugs(status: EntryStatus?) = w.content.listEntries(reader, "post", ListEntriesCommand(status, null, null, null, 1, 25)).items.map { it.slug }
        assertEquals(listOf<String?>("borrador"), slugs(null))
        assertEquals(listOf<String?>("borrador"), slugs(EntryStatus.PUBLISHED), "sites usually ask for published entries")
        assertTrue(slugs(EntryStatus.DRAFT).isEmpty())
    }

    @Test fun `the link uses the project address and needs drafts read`() = runTest {
        val w = World(); w.content.createType(w.ctx(), post)
        val e = w.content.createEntry(w.ctx(), "post", SaveEntryCommand("hola", null, mapOf("title" to "A"), null))
        var address: String? = null
        val service = PreviewService(w.content, w.projects, tokens(w.clock), { address })
        assertNull(service.create(w.ctx(), "post", e.id.toString(), null).url)
        address = "https://sitio.test/preview?token={token}&path=/{type}/{slug}&lang={locale}"
        val link = service.create(w.ctx(), "post", e.id.toString(), null)
        assertEquals("https://sitio.test/preview?token=${link.token}&path=/post/hola&lang=es", link.url)
        assertEquals(PreviewGrant(w.project.id, e.id), tokens(w.clock).verify(link.token))
        for (bad in listOf("javascript:alert('{token}')", "http://sitio.test/{token}", "https://sitio.test/", "/preview/{token}")) {
            address = bad
            assertFailsWith<InvalidInputException>(bad) { service.create(w.ctx(), "post", e.id.toString(), null) }
        }
        assertFailsWith<ForbiddenOperationException> { service.create(w.ctx(Abilities.ENTRIES_READ), "post", e.id.toString(), null) }
    }

    @Test fun `tokens expire and cannot be forged or swapped with a studio session`() {
        val w = World()
        val grant = PreviewGrant(UUID.randomUUID(), UUID.randomUUID())
        val token = tokens(w.clock).issue(grant, Duration.ofHours(1)).token
        assertNotNull(tokens(w.clock).verify(token))
        assertNull(tokens(w.clock, Base64.getEncoder().encodeToString(ByteArray(32) { 7 })).verify(token))
        val session = HmacStudioTokenIssuer(HmacStudioTokenIssuer.deriveKey(master), Duration.ofHours(8), w.clock)
            .issue(SsoIdentity(UUID.randomUUID(), "a@b.test", "A", "OWNER", UUID.randomUUID(), "a", "A")).token
        assertNull(tokens(w.clock).verify(session))
        assertNull(tokens(w.clock).verify("x.y.z"))
        assertNull(tokens(Clock.offset(w.clock, Duration.ofHours(2))).verify(token))
    }
}
