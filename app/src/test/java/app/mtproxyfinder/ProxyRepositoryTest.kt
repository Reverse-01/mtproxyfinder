package app.mtproxyfinder

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Feed-level behaviour of [ProxyRepository]: which HTTP answers count as a source
 * error, and whether a healthy feed next to a blocked one still contributes.
 *
 * mtpro.xyz/api used to be a JSON source and now returns 403 (Cloudflare challenge)
 * or 401 ({"error":"Forbidden"}) without a paid key, which is why the shipped feeds
 * were swapped. These tests keep both the failure and the replacement paths pinned.
 */
class ProxyRepositoryTest {

    private fun server(handler: (String) -> MockResponse): MockWebServer =
        MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    handler(request.path.orEmpty())
            }
            start()
        }

    @Test
    fun reportsHttp403AsSourceErrorAndKeepsHealthyFeedsWorking() = runBlocking {
        val blockedBody =
            "<!DOCTYPE html><title>Attention Required! | Cloudflare</title><h1>Sorry, you have been blocked</h1>"
        val web = server { path ->
            when (path) {
                "/blocked.json" -> MockResponse().setResponseCode(403).setBody(blockedBody)
                "/feed.txt" -> MockResponse().setResponseCode(200).setBody(
                    """
                    https://t.me/proxy?server=one.example.com&port=443&secret=7HQighJPBNMYVRNB6tdkVw
                    tg://proxy?server=two.example.com&port=8443&secret=dd0123456789abcdef0123456789abcdef
                    """.trimIndent(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            val base = web.url("/").toString().trimEnd('/')
            val result = ProxyRepository.fetchAll(
                listOf(
                    ProxySource("blocked-api", "$base/blocked.json", ProxySourceFormat.JSON),
                    ProxySource("healthy-feed", "$base/feed.txt", ProxySourceFormat.TEXT),
                ),
            )

            assertEquals("only the healthy feed parsed", 1, result.okSources)
            assertEquals(2, result.totalSources)
            assertEquals(2, result.proxies.size)
            assertEquals(1, result.errors.size)
            assertTrue(
                "403 must be reported as an HTTP failure, got ${result.errors}",
                result.errors.single().startsWith("blocked-api: HTTP 403"),
            )
            assertEquals(0, result.parsedBySource["blocked-api"])
            assertEquals(2, result.parsedBySource["healthy-feed"])
        } finally {
            web.shutdown()
        }
    }

    @Test
    fun unauthorizedJsonApiIsAnErrorNotAnEmptySuccess() = runBlocking {
        val web = server { path ->
            when (path) {
                "/keyed.json" -> MockResponse()
                    .setResponseCode(401)
                    .addHeader("Content-Type", "application/json")
                    .setBody("""{"error":"Forbidden. See https://mtpro.xyz"}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            val base = web.url("/").toString().trimEnd('/')
            val result = ProxyRepository.fetchAll(
                listOf(ProxySource("keyed-api", "$base/keyed.json", ProxySourceFormat.JSON)),
            )

            assertEquals(0, result.okSources)
            assertEquals(1, result.errors.size)
            assertTrue(result.errors.single().contains("HTTP 401"))
            assertTrue(result.proxies.isEmpty())
        } finally {
            web.shutdown()
        }
    }

    @Test
    fun parsesTheJsonShapePublicProxyApisReturn() = runBlocking {
        val payload = """
            {"proxies":[
              {"host":"api-one.example.com","port":443,"secret":"7HQighJPBNMYVRNB6tdkVw"},
              {"server":"api-two.example.com","port":8443,"secret":"dd0123456789abcdef0123456789abcdef"}
            ]}
        """.trimIndent()
        val web = server { path ->
            if (path == "/api.json") {
                MockResponse().setResponseCode(200).setBody(payload)
            } else {
                MockResponse().setResponseCode(404)
            }
        }
        try {
            val base = web.url("/").toString().trimEnd('/')
            val result = ProxyRepository.fetchAll(
                listOf(ProxySource("json-api", "$base/api.json", ProxySourceFormat.JSON)),
            )

            assertEquals(1, result.okSources)
            assertTrue(result.errors.isEmpty())
            assertEquals(2, result.proxies.size)
            assertEquals(2, result.parsedBySource["json-api"])
        } finally {
            web.shutdown()
        }
    }

    @Test
    fun shippedFeedsKeepTheWorkingReplacementsAndDropTheBlockedApi() {
        val urls = ProxyRepository.SOURCES.map { it.url }

        assertTrue(
            "SoliSpirit feed is missing from ${ProxyRepository.SOURCES.map { it.name }}",
            urls.any { it.contains("SoliSpirit/mtproto") },
        )
        assertTrue(
            "MTPROTO_PROXY_FREE channel is missing from ${ProxyRepository.SOURCES.map { it.name }}",
            urls.any { it.contains("t.me/s/MTPROTO_PROXY_FREE") },
        )
        assertFalse(
            "mtpro.xyz/api is key-gated and answers 403; it must not be a shipped feed",
            urls.any { it.contains("mtpro.xyz/api") },
        )
        assertEquals("a feed is listed twice", urls.size, urls.distinct().size)
    }
}
