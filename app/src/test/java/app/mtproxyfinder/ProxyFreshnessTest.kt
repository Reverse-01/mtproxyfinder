package app.mtproxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A measurement is valid for one hour; anything older (or untimestamped) is stale. */
class ProxyFreshnessTest {

    private val now = 1_700_000_000_000L

    private fun measured(ageMs: Long) = Proxy(
        server = "fresh.example.com",
        port = 443,
        secret = "dd0123456789abcdef0123456789abcdef",
        source = "cache",
        latencyMs = 200,
        transport = "secure",
        probeOkSamples = 2,
        probeAttempts = 2,
        measuredAt = now - ageMs,
    )

    @Test
    fun aJustMeasuredProxyIsFresh() {
        val proxy = measured(ageMs = 0)

        assertTrue(ProxyFreshness.isFresh(proxy, now))
        assertEquals(0L, ProxyFreshness.ageMinutes(proxy, now))
    }

    @Test
    fun aMeasurementInsideTheWindowIsStillFresh() {
        val proxy = measured(ageMs = ProxyFreshness.STALE_AFTER_MS - 1)

        assertFalse(ProxyFreshness.isStale(proxy, now))
        assertEquals(59L, ProxyFreshness.ageMinutes(proxy, now))
    }

    @Test
    fun theThresholdItselfIsStale() {
        val proxy = measured(ageMs = ProxyFreshness.STALE_AFTER_MS)

        assertTrue(ProxyFreshness.isStale(proxy, now))
        assertEquals(60L, ProxyFreshness.ageMinutes(proxy, now))
    }

    @Test
    fun cachedEntriesWithoutATimestampAreStale() {
        val proxy = measured(ageMs = 0).copy(measuredAt = 0L)

        assertTrue(ProxyFreshness.isStale(proxy, now))
        assertEquals("an unknown timestamp has an unbounded age", Long.MAX_VALUE, ProxyFreshness.ageMs(proxy, now))
    }

    @Test
    fun aClockSkewedFutureTimestampDoesNotProduceANegativeAge() {
        val proxy = measured(ageMs = 0).copy(measuredAt = now + 5 * 60_000L)

        assertEquals(0L, ProxyFreshness.ageMs(proxy, now))
        assertTrue(ProxyFreshness.isFresh(proxy, now))
    }
}
