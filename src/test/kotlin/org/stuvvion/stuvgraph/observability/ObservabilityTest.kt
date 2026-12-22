package org.stuvvion.stuvgraph.observability

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.stuvvion.stuvgraph.observability.domain.Period
import org.stuvvion.stuvgraph.observability.domain.Rating
import org.stuvvion.stuvgraph.observability.domain.Site
import org.stuvvion.stuvgraph.observability.domain.SiteRules
import org.stuvvion.stuvgraph.observability.domain.StatusRange
import org.stuvvion.stuvgraph.observability.domain.Vital
import org.stuvvion.stuvgraph.observability.domain.errorRate
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

class ObservabilityTest {
    @Test fun `filters accept a code or a class and reject the rest`() {
        assertEquals(StatusRange(500, 599), StatusRange.of("5xx"))
        assertEquals(StatusRange(404, 404), StatusRange.of("404"))
        assertNull(StatusRange.of(" "))
        listOf("6xx", "abc", "99", "1000").forEach { assertFailsWith<InvalidInputException>(it) { StatusRange.of(it) } }
        assertEquals(Period.DAY, Period.of(null))
        assertFailsWith<InvalidInputException> { Period.of("2d") }
    }

    @Test fun `error rate has two decimals and no division by zero`() {
        assertEquals(0.0, errorRate(0, 0))
        assertEquals(33.33, errorRate(1, 3))
    }

    @Test fun `site domain accepts a pasted url and only matches itself and its subdomains`() {
        assertEquals("example.com", SiteRules.domain(" https://WWW.example.com:443/es?x=1 "))
        listOf("localhost", "com", "10.0.0.1", "ex ample.com", "-a.com", "*.example.com", "").forEach { assertFailsWith<InvalidInputException>(it) { SiteRules.domain(it) } }
        val site = Site(UUID.randomUUID(), UUID.randomUUID(), "x", "example.com", "k", Instant.EPOCH)
        listOf("example.com", "shop.example.com").forEach { assertTrue(site.accepts(it), it) }
        listOf("evil-example.com", "example.com.evil.io", null).forEach { assertFalse(site.accepts(it), "$it") }
    }

    @Test fun `vitals are rated with the public thresholds`() {
        assertEquals(listOf(Rating.GOOD, Rating.FAIR, Rating.POOR), listOf(2500.0, 4000.0, 4000.1).map(Vital.LCP::rating))
        assertEquals(Rating.FAIR, Vital.CLS.rating(0.2))
        assertFalse(Vital.LCP.valid(Double.NaN))
    }
}
