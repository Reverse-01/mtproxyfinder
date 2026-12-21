package app.mtproxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyParserTest {

    private companion object {
        const val DD_SECRET = "dd0123456789abcdef0123456789abcdef"
        const val SIMPLE_SECRET = "7HQighJPBNMYVRNB6tdkVw"
    }

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "missing fixture $name" }
            .bufferedReader()
            .readText()

    @Test
    fun parsesRealTelegramLinksAndSkipsInvalidOnes() {
        val proxies = ProxyParser.parseText(fixture("telegram_page_sample.html"), "t.me/test")

        assertEquals(3, proxies.size)
        assertEquals("philadelphia.hezarto.info", proxies[0].server)
        assertEquals(5500, proxies[0].port)
        assertEquals("7HQighJPBNMYVRNB6tdkVw", proxies[0].secret)
        assertEquals("t.me/test", proxies[0].source)
        assertEquals("dd10400103324995b07c030386e886e7f1", proxies[1].secret)
        assertEquals("168.119.126.35", proxies[2].server)
        assertEquals(443, proxies[2].port)
    }

    @Test
    fun parsesPlainTextLinksAndDecodesHtmlEntities() {
        val text = """
            https://t.me/proxy?server=proxy.example.com&port=8443&amp;secret=dd0123456789abcdef0123456789abcdef
            tg://proxy?server=proxy2.example.com&port=443&secret=7HQighJPBNMYVRNB6tdkVw
        """.trimIndent()

        val proxies = ProxyParser.parseText(text, "raw")

        assertEquals(2, proxies.size)
        assertEquals(8443, proxies[0].port)
        assertEquals("proxy2.example.com", proxies[1].server)
    }

    @Test
    fun parsesJsonFeeds() {
        val json = """
            [
              {"host":"mtproto.example.com","port":443,"secret":"dd0123456789abcdef0123456789abcdef"},
              {"host":"bad host","port":443,"secret":"dd0123456789abcdef0123456789abcdef"},
              {"server":"second.example.com","port":"8443","secret":"7HQighJPBNMYVRNB6tdkVw"}
            ]
        """.trimIndent()

        val proxies = ProxyParser.parseJson(json, "api")

        assertEquals(2, proxies.size)
        assertEquals("mtproto.example.com", proxies[0].server)
        assertEquals(8443, proxies[1].port)
    }

    @Test
    fun validatesEntries() {
        assertNull(ProxyParser.build("proxy.example.com", 70000, "dd0123456789abcdef0123456789abcdef", "t"))
        assertNull(ProxyParser.build("proxy.example.com", 443, "tooshort", "t"))
        assertNull(ProxyParser.build("not a host", 443, "dd0123456789abcdef0123456789abcdef", "t"))
        assertNull(ProxyParser.build(null, 443, "dd0123456789abcdef0123456789abcdef", "t"))
        assertEquals(
            "proxy.example.com:443",
            ProxyParser.build("proxy.example.com.", 443, "dd0123456789abcdef0123456789abcdef", "t")?.address,
        )
    }

    @Test
    fun deduplicatesByEndpoint() {
        val a = ProxyParser.build("proxy.example.com", 443, "dd0123456789abcdef0123456789abcdef", "a")
        val b = ProxyParser.build("proxy.example.com", 443, "dd0123456789abcdef0123456789abcdef", "b")

        val unique = ProxyParser.dedupe(listOf(a!!, b!!))

        assertEquals(1, unique.size)
    }

    @Test
    fun dedupeMergesFeedsThatPublishTheSameEndpoint() {
        val first = ProxyParser.build("proxy.example.com", 443, DD_SECRET, "feed-a")!!
        val second = ProxyParser.build("proxy.example.com", 443, DD_SECRET, "feed-b")!!
        val again = ProxyParser.build("proxy.example.com", 443, DD_SECRET, "feed-a")!!

        val unique = ProxyParser.dedupe(listOf(first, second, again)).single()

        assertEquals("feed-a", unique.source)
        assertEquals(listOf("feed-a", "feed-b"), unique.sources)
        assertEquals(2, unique.sourceCount)
    }

    @Test
    fun dedupeKeepsDifferentSecretsOnTheSameEndpointApart() {
        val one = ProxyParser.build("proxy.example.com", 443, DD_SECRET, "feed-a")!!
        val two = ProxyParser.build("proxy.example.com", 443, SIMPLE_SECRET, "feed-b")!!

        val unique = ProxyParser.dedupe(listOf(one, two))

        assertEquals(2, unique.size)
        assertTrue(unique.all { it.sourceCount == 1 })
    }

    @Test
    fun parsesOnePastedProxyLinkOrRawLine() {
        val fromLink = ProxyParser.parseSingle(
            "tg://proxy?server=proxy.example.com&port=8443&secret=$DD_SECRET",
            "manual",
        )
        assertEquals("proxy.example.com", fromLink?.server)
        assertEquals(8443, fromLink?.port)
        assertEquals("manual", fromLink?.source)

        val fromWeb = ProxyParser.parseSingle(
            "https://t.me/proxy?server=web.example.com&port=443&secret=$SIMPLE_SECRET",
            "manual",
        )
        assertEquals("web.example.com", fromWeb?.server)

        val fromRaw = ProxyParser.parseSingle("  raw.example.com:443:$DD_SECRET  ", "manual")
        assertEquals("raw.example.com:443", fromRaw?.address)

        assertNull(ProxyParser.parseSingle("just some text", "manual"))
        assertNull(ProxyParser.parseSingle("raw.example.com:70000:$DD_SECRET", "manual"))
        assertNull(ProxyParser.parseSingle("raw.example.com:443:tooshort", "manual"))
    }

    @Test
    fun buildsTelegramDeepLink() {
        val proxy = Proxy("proxy.example.com", 443, "dd0123456789abcdef0123456789abcdef", "test")

        assertEquals(
            "tg://proxy?server=proxy.example.com&port=443&secret=dd0123456789abcdef0123456789abcdef",
            proxy.tgLink,
        )
        assertTrue(proxy.webLink.startsWith("https://t.me/proxy?"))
    }
}
