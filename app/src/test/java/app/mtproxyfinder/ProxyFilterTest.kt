package app.mtproxyfinder

import org.junit.Assert.assertEquals
import org.junit.Test

/** Search and filters narrow the visible list without reordering it. */
class ProxyFilterTest {

    private fun proxy(
        server: String,
        port: Int = 443,
        transport: String? = "secure",
        source: String = "feed-a",
    ) = Proxy(
        server = server,
        port = port,
        secret = "dd0123456789abcdef0123456789abcdef",
        source = source,
        sources = listOf(source),
        latencyMs = 200,
        transport = transport,
        probeOkSamples = 2,
        probeAttempts = 2,
        measuredAt = 1_000L,
    )

    private val tls = proxy("tls.example.com", 443, "fakeTLS", "GitHub SoliSpirit")
    private val secure = proxy("secure.example.com", 8443, "secure", "t.me/MTProtoProxies")
    private val classic = proxy("classic.example.com", 443, "obfuscated2", "GitHub ALIILAPRO")
    private val unknown = proxy("unknown.example.com", 443, null, "feed-x")
    private val all = listOf(tls, secure, classic, unknown)

    @Test
    fun transportFiltersSelectExactlyThatTransport() {
        assertEquals(listOf(tls), ProxyFilter.apply(all, "", ProxyFilterMode.FAKETLS))
        assertEquals(listOf(secure), ProxyFilter.apply(all, "", ProxyFilterMode.SECURE))
        assertEquals(listOf(classic), ProxyFilter.apply(all, "", ProxyFilterMode.CLASSIC))
        assertEquals(all, ProxyFilter.apply(all, "", ProxyFilterMode.ALL))
    }

    @Test
    fun aProxyWithUnknownTransportIsOnlyListedUnderAll() {
        assertEquals(listOf(unknown), ProxyFilter.apply(listOf(unknown), "", ProxyFilterMode.ALL))
        assertEquals(emptyList<Proxy>(), ProxyFilter.apply(listOf(unknown), "", ProxyFilterMode.FAKETLS))
    }

    @Test
    fun searchTermsMustAllMatchServerPortTransportOrFeed() {
        assertEquals(listOf(tls), ProxyFilter.apply(all, "tls 443", ProxyFilterMode.ALL))
        assertEquals(listOf(tls), ProxyFilter.apply(all, "SOLISPIRIT", ProxyFilterMode.ALL))
        assertEquals(listOf(secure), ProxyFilter.apply(all, "8443", ProxyFilterMode.ALL))
        assertEquals(listOf(secure), ProxyFilter.apply(all, "امن", ProxyFilterMode.ALL))
        assertEquals(listOf(classic), ProxyFilter.apply(all, "classic", ProxyFilterMode.ALL))
        assertEquals(all, ProxyFilter.apply(all, "   ", ProxyFilterMode.ALL))
        assertEquals(emptyList<Proxy>(), ProxyFilter.apply(all, "no-such-term", ProxyFilterMode.ALL))
    }

    @Test
    fun favoritesModeKeepsOnlyStarredKeys() {
        val favorites = setOf(secure.key, classic.key)

        val listed = ProxyFilter.apply(all, "", ProxyFilterMode.FAVORITES, favorites)

        assertEquals(listOf(secure, classic), listed)
        assertEquals(
            "a search still narrows the favorites",
            listOf(classic),
            ProxyFilter.apply(all, "classic", ProxyFilterMode.FAVORITES, favorites),
        )
        assertEquals(emptyList<Proxy>(), ProxyFilter.apply(all, "", ProxyFilterMode.FAVORITES))
    }

    @Test
    fun filteringKeepsTheRankedOrder() {
        val ranked = ProxyRanking.ranked(all)

        val filtered = ProxyFilter.apply(ranked, "example.com", ProxyFilterMode.ALL)

        assertEquals(ranked, filtered)
    }
}
