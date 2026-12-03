package app.mtproxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Revalidation merges fresh measurements and demotes proxies that stopped working. */
class ProxyRevalidationTest {

    private fun proxy(
        server: String,
        latency: Int?,
        transport: String = "secure",
        measuredAt: Long = 1_000L,
        ok: Int = 2,
        attempts: Int = 2,
    ) = Proxy(
        server = server,
        port = 443,
        secret = "dd0123456789abcdef0123456789abcdef",
        source = "cache",
        latencyMs = latency,
        transport = transport,
        probeOkSamples = ok,
        probeAttempts = attempts,
        measuredAt = measuredAt,
    )

    @Test
    fun aFreshMeasurementReplacesTheCachedEntryAndReranksTheList() {
        val cachedSlow = proxy("slow.example.com", latency = 900)
        val cachedFast = proxy("fast.example.com", latency = 200)
        val refreshedSlow = cachedSlow.copy(
            latencyMs = 180,
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = 5_000L,
        )

        val merge = ProxyRevalidation.merge(
            current = listOf(cachedFast, cachedSlow),
            candidates = listOf(cachedSlow),
            refreshed = listOf(refreshedSlow),
        )

        assertTrue(merge.changed)
        assertTrue(merge.removed.isEmpty())
        assertEquals(listOf("slow.example.com", "fast.example.com"), merge.proxies.map { it.server })
        assertEquals(180, merge.proxies.first().latencyMs)
        assertEquals(5_000L, merge.proxies.first().measuredAt)
    }

    @Test
    fun aProxyThatFailsRevalidationIsRemovedInsteadOfBeingSuggested() {
        val dead = proxy("dead.example.com", latency = 100)
        val alive = proxy("alive.example.com", latency = 700)

        val merge = ProxyRevalidation.merge(
            current = listOf(dead, alive),
            candidates = listOf(dead),
            refreshed = emptyList(),
        )

        assertTrue(merge.changed)
        assertEquals(listOf("dead.example.com"), merge.removed.map { it.server })
        assertEquals(listOf("alive.example.com"), merge.proxies.map { it.server })
        assertEquals("alive.example.com", ProxyRanking.best(merge.proxies)?.server)
    }

    @Test
    fun proxiesOutsideTheBatchKeepTheirOldMeasurementAndOrder() {
        val untouched = proxy("untouched.example.com", latency = null, measuredAt = 0L, ok = 0, attempts = 0)
        val candidate = proxy("candidate.example.com", latency = 900)

        val merge = ProxyRevalidation.merge(
            current = listOf(untouched, candidate),
            candidates = listOf(candidate),
            refreshed = listOf(candidate.copy(latencyMs = 250, measuredAt = 9_000L)),
        )

        assertTrue(merge.proxies.contains(untouched))
        assertEquals(listOf("candidate.example.com", "untouched.example.com"), merge.proxies.map { it.server })
        assertEquals(9_000L, merge.proxies.first().measuredAt)
        assertNull("an unmeasured proxy stays last after re-ranking", merge.proxies.last().latencyMs)
    }

    @Test
    fun anEmptyBatchLeavesTheListUntouched() {
        val cached = listOf(proxy("a.example.com", latency = 200))

        val merge = ProxyRevalidation.merge(cached, candidates = emptyList(), refreshed = emptyList())

        assertFalse(merge.changed)
        assertEquals(cached, merge.proxies)
        assertTrue(merge.removed.isEmpty())
    }

    @Test
    fun aDeadProxyNeverBecomesTheSuggestionEvenWhenNoReplacementIsLeft() {
        val only = proxy("only.example.com", latency = 120)

        val merge = ProxyRevalidation.merge(listOf(only), listOf(only), emptyList())

        assertTrue(merge.proxies.isEmpty())
        assertNull(ProxyRanking.best(merge.proxies))
    }
}
