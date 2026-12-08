package app.mtproxyfinder

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The cache must keep measurement timestamps and migrate the old format safely. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProxyCacheTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        prefs().edit().clear().commit()
    }

    @Test
    fun roundTripKeepsTheMeasurementTimestamp() {
        val now = System.currentTimeMillis()
        val proxy = Proxy(
            server = "cached.example.com",
            port = 443,
            secret = SIMPLE_SECRET,
            source = "cache",
            latencyMs = 210,
            transport = "secure",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = now - 5 * 60_000L,
        )

        ProxyCache.save(app, listOf(proxy), scanned = 40, okSources = 7, totalSources = 8)
        val loaded = ProxyCache.load(app)

        val restored = requireNotNull(loaded).proxies.single()
        assertEquals(proxy.measuredAt, restored.measuredAt)
        assertEquals(proxy.latencyMs, restored.latencyMs)
        assertEquals(proxy.probeOkSamples, restored.probeOkSamples)
        assertEquals(proxy.probeAttempts, restored.probeAttempts)
        assertTrue(ProxyFreshness.isFresh(restored, System.currentTimeMillis()))
    }

    @Test
    fun anOldCacheWithoutTimestampsLoadsAndCountsAsStale() {
        // The pre-2.0 cache format: no measuredAt, no probe counters.
        val legacy = """
            {"savedAt":1700000000000,"scanned":30,"okSources":6,"totalSources":8,
             "proxies":[{"server":"legacy.example.com","port":443,
                         "secret":"$SIMPLE_SECRET","source":"cache","latencyMs":190}]}
        """.trimIndent()
        prefs().edit().putString("last_scan", legacy).commit()

        val loaded = ProxyCache.load(app)

        val restored = requireNotNull(loaded).proxies.single()
        assertEquals("legacy.example.com", restored.server)
        assertEquals(190, restored.latencyMs)
        assertEquals("old caches have no timestamp", 0L, restored.measuredAt)
        assertEquals(0, restored.probeAttempts)
        assertFalse(restored.measured)
        assertTrue(
            "a cache entry without timestamp must be revalidated before being trusted",
            ProxyFreshness.isStale(restored, System.currentTimeMillis()),
        )
    }

    @Test
    fun savingAgainMigratesTheLegacyEntryWithAFreshTimestamp() {
        val legacy = """
            {"savedAt":1700000000000,"scanned":30,"okSources":6,"totalSources":8,
             "proxies":[{"server":"legacy.example.com","port":443,
                         "secret":"$SIMPLE_SECRET","source":"cache","latencyMs":190}]}
        """.trimIndent()
        prefs().edit().putString("last_scan", legacy).commit()
        val restored = requireNotNull(ProxyCache.load(app)).proxies.single()
        val now = System.currentTimeMillis()

        ProxyCache.save(
            app,
            listOf(restored.copy(measuredAt = now, probeOkSamples = 2, probeAttempts = 2)),
            scanned = 30,
            okSources = 6,
            totalSources = 8,
        )

        val migrated = requireNotNull(ProxyCache.load(app)).proxies.single()
        assertEquals(now, migrated.measuredAt)
        assertTrue(ProxyFreshness.isFresh(migrated, now))
    }

    @Test
    fun roundTripKeepsEveryFeedThatCorroboratedTheProxy() {
        val proxy = Proxy(
            server = "multi.example.com",
            port = 443,
            secret = SIMPLE_SECRET,
            source = "first",
            sources = listOf("first", "second", "third"),
            latencyMs = 200,
            measuredAt = System.currentTimeMillis(),
        )

        ProxyCache.save(app, listOf(proxy), scanned = 1, okSources = 1, totalSources = 1)
        val restored = requireNotNull(ProxyCache.load(app)).proxies.single()

        assertEquals(listOf("first", "second", "third"), restored.sources)
        assertEquals(3, restored.sourceCount)
    }

    @Test
    fun theCacheKeepsTheWholeVerifiedListInsteadOfTruncatingIt() {
        val proxies = (1..150).map { index ->
            Proxy(
                server = "host$index.example.com",
                port = 443,
                secret = SIMPLE_SECRET,
                source = "bulk",
                latencyMs = index,
                measuredAt = System.currentTimeMillis(),
            )
        }

        ProxyCache.save(app, proxies, scanned = 150, okSources = 1, totalSources = 1)

        assertEquals(150, requireNotNull(ProxyCache.load(app)).proxies.size)
    }

    private fun prefs() = app.getSharedPreferences("scan_cache_v1", android.content.Context.MODE_PRIVATE)

    private companion object {
        const val SIMPLE_SECRET = "7HQighJPBNMYVRNB6tdkVw"
    }
}
