package org.stuvvion.stuvgraph.access

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.stuvvion.stuvgraph.access.application.AccessService
import org.stuvvion.stuvgraph.access.application.ApiKeyRepository
import org.stuvvion.stuvgraph.access.domain.ApiKey
import org.stuvvion.stuvgraph.access.domain.ApiKeyHasher
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.support.FakeProjects
import org.stuvvion.stuvgraph.support.MutableClock

class AccessTest {
    @Test fun `hash is sha256 hex of the full key, like the Laravel CMS`() {
        assertEquals(ApiKeyHasher.hash("x"), "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881")
        assertTrue(ApiKeyHasher.looksValid("cms_test_" + "A1".repeat(20)))
        assertFalse(ApiKeyHasher.looksValid("cms_prod_" + "a".repeat(40)))
    }

    @Test fun `abilities, wildcards and read-only test keys`() {
        val ctx = ProjectContext(UUID.randomUUID(), UUID.randomUUID(), "k", setOf("entries:*", "drafts:read"))
        assertTrue(ctx.can("entries:create")); assertFalse(ctx.can("content-types:create")); assertTrue(ctx.canReadDrafts)
        val test = ctx.copy(abilities = setOf("*"), readOnly = true)
        assertTrue(test.can("entries:read")); assertFalse(test.can("entries:create"))
    }

    @Test fun `keys resolve only while valid, users only inside their organization`() = runTest {
        val clock = MutableClock()
        val projects = FakeProjects()
        val p = projects.add()
        val plain = "cms_live_" + "b".repeat(40)
        val key = ApiKey(UUID.randomUUID(), p.id, p.organizationId, "live", setOf("entries:read"), clock.now.plusSeconds(60), null)
        val repo = object : ApiKeyRepository {
            override suspend fun findByHash(tokenHash: String) = key.takeIf { tokenHash == ApiKeyHasher.hash(plain) }
            override suspend fun touch(id: UUID, at: Instant) = Unit
        }
        val access = AccessService(repo, projects, clock)
        assertEquals(p.id, access.fromApiKey(plain)?.projectId)
        assertNull(access.fromApiKey("cms_live_" + "c".repeat(40)))
        clock.now = clock.now.plusSeconds(120)
        assertNull(access.fromApiKey(plain), "expired key")

        assertNotNull(access.fromManagementUser("u1", p.organizationId, "EDITOR", p.id))
        assertNull(access.fromManagementUser("u1", UUID.randomUUID(), "OWNER", p.id), "project of another organization")
    }
}
