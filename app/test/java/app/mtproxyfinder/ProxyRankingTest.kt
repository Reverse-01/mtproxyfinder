package app.mtproxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ranking must be meaningful, total and stable, including for unmeasured proxies. */
class ProxyRankingTest {

    private fun proxy(
        server: String,
        latency: Int?,
        transport: String? = "secure",
        ok: Int = 2,
        attempts: Int = 2,
    ) = Proxy(
        server = server,
        port = 443,
        secret = "dd0123456789abcdef0123456789abcdef",
        source = "test",
        latencyMs = latency,
        transport = transport,
        probeOkSamples = ok,
        probeAttempts = attempts,
    )

    @Test
    fun sortsByMeasuredLatencyFirst() {
        val ranked = ProxyRanking.ranked(
            listOf(
                proxy("slow.example.com", latency = 620),
                proxy("fast.example.com", latency = 180),
                proxy("mid.example.com", latency = 400),
            ),
        )

        assertEquals(
            listOf("fast.example.com", "mid.example.com", "slow.example.com"),
            ranked.map { it.server },
        )
        assertEquals("fast.example.com", ProxyRanking.best(ranked)?.server)
    }

    @Test
    fun proxiesWithoutALatencySortLastAndNeverBecomeTheSuggestion() {
        val ranked = ProxyRanking.ranked(
            listOf(
                proxy("unmeasured.example.com", latency = null, ok = 0, attempts = 0),
                proxy("measured.example.com", latency = 900),
            ),
        )

        assertEquals("measured.example.com", ranked.first().server)
        assertEquals("unmeasured.example.com", ranked.last().server)
        assertEquals("measured.example.com", ProxyRanking.best(ranked)?.server)
        assertNull(ProxyRanking.best(emptyList()))
    }

    @Test
    fun equalLatencyPrefersTheMoreCensorshipResistantTransport() {
        val ranked = ProxyRanking.ranked(
            listOf(
                proxy("classic.example.com", latency = 300, transport = "obfuscated2"),
                proxy("padded.example.com", latency = 300, transport = "secure"),
                proxy("tls.example.com", latency = 300, transport = "fakeTLS"),
                proxy("unknown.example.com", latency = 300, transport = null),
            ),
        )

        assertEquals(
            listOf("tls.example.com", "padded.example.com", "classic.example.com", "unknown.example.com"),
            ranked.map { it.server },
        )
    }

    @Test
    fun equalLatencyAndTransportPrefersTheMoreStableProxy() {
        val ranked = ProxyRanking.ranked(
            listOf(
                proxy("one-of-two.example.com", latency = 250, ok = 1, attempts = 2),
                proxy("two-of-two.example.com", latency = 250, ok = 2, attempts = 2),
            ),
        )

        assertEquals("two-of-two.example.com", ranked.first().server)
    }

    @Test
    fun equalQualityPrefersTheEndpointConfirmedByMoreFeeds() {
        val ranked = ProxyRanking.ranked(
            listOf(
                proxy("single.example.com", latency = 250),
                proxy("triple.example.com", latency = 250)
                    .copy(sources = listOf("a", "b", "c")),
                proxy("double.example.com", latency = 250)
                    .copy(sources = listOf("a", "b")),
            ),
        )

        assertEquals(
            listOf("triple.example.com", "double.example.com", "single.example.com"),
            ranked.map { it.server },
        )
    }

    @Test
    fun aCompleteTieFallsBackToTheAddressSoSortingIsDeterministic() {
        val first = ProxyRanking.ranked(
            listOf(
                proxy("b.example.com", latency = 250),
                proxy("a.example.com", latency = 250),
                proxy("c.example.com", latency = 250),
            ),
        )
        val second = ProxyRanking.ranked(first.reversed())

        assertEquals(listOf("a.example.com", "b.example.com", "c.example.com"), first.map { it.server })
        assertEquals("re-ranked list changed order", first, second)
        assertEquals("ranking must be idempotent", first, ProxyRanking.ranked(first))
    }

    @Test
    fun sortingIsStableForEqualKeysWithDifferentSources() {
        val fromA = proxy("same.example.com", latency = 250).copy(source = "a")
        val fromB = proxy("same.example.com", latency = 250).copy(source = "b")

        val ranked = ProxyRanking.ranked(listOf(fromB, fromA))

        assertEquals("b", ranked.first().source)
        assertTrue("both entries must survive", ranked.size == 2)
    }
}
