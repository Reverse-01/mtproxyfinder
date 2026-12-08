package app.mtproxyfinder

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Failure and abuse paths of the updater: tampered bytes, broken metadata,
 * transport failures, insecure or missing asset links, and the size/name guards.
 *
 * Every case asserts the same invariants the release gate depends on: no escaped
 * exception, a message the UI can show, no package left behind, and an existing
 * download never rewritten on a failed attempt.
 */
class UpdateFailurePathsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ------------------------------------------------------------ tampered bytes

    @Test
    fun aPackageThatDoesNotMatchThePublishedDigestNeverReplacesAnExistingDownload() {
        val target = File(temp.root, "updates/mtproxyfinder-2.3.apk")
        target.parentFile?.mkdirs()
        target.writeBytes("previous-good-build".toByteArray())
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))

        val error = assertThrows(IOException::class.java) {
            client().download(update(sha256 = "0".repeat(64)), target)
        }

        assertTrue("expected a checksum message: ${error.message}", error.message.orEmpty().contains("چک‌سام"))
        assertEquals(
            "a failed verification must not touch the package already on disk",
            "previous-good-build",
            target.readText(),
        )
        assertFalse("no partial file may survive", File("${target.path}.part").exists())
    }

    @Test
    fun aPackageWhoseSizeExceedsTheLimitIsRefusedBeforeAnyRequestOrWrite() {
        val target = File(temp.root, "updates/big.apk")

        val error = assertThrows(IOException::class.java) {
            client().download(update(size = UpdateChecker.MAX_APK_BYTES + 1), target)
        }

        assertTrue(error.message.orEmpty().contains("بیش از حد مجاز"))
        assertEquals("nothing may be fetched for an oversized asset", 0, server.requestCount)
        assertFalse(target.exists())
    }

    // ----------------------------------------------------------- transport errors

    @Test
    fun anHttp403OnTheAssetIsReportedAsRateLimitAndWritesNothing() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"rate limit"}"""))
        val target = File(temp.root, "app.apk")

        val error = assertThrows(IOException::class.java) { client().download(update(size = 0), target) }

        assertTrue("403 must be actionable, was '${error.message}'", error.message.orEmpty().contains("سهمیه"))
        assertFalse(target.exists())
        assertFalse(File("${target.path}.part").exists())
    }

    @Test
    fun anHttp404OnTheAssetSaysTheFileIsMissing() {
        server.enqueue(MockResponse().setResponseCode(404))
        val target = File(temp.root, "app.apk")

        val error = assertThrows(IOException::class.java) { client().download(update(size = 0), target) }

        assertTrue("was '${error.message}'", error.message.orEmpty().contains("پیدا نشد"))
        assertFalse(target.exists())
    }

    @Test
    fun aServerErrorOnTheAssetIsReportedWithoutAnEnglishSocketMessage() {
        // A 5xx is retried, so every attempt has to fail before the card reports it.
        repeat(3) { server.enqueue(MockResponse().setResponseCode(500)) }
        val target = File(temp.root, "app.apk")

        val error = assertThrows(IOException::class.java) { client().download(update(size = 0), target) }

        val message = error.message.orEmpty()
        assertTrue("the status must be named: $message", message.contains("500"))
        assertTrue("the message must be user-facing, was '$message'", message.contains("تلاش کن"))
        assertEquals("one attempt plus two retries", 3, server.requestCount)
        assertFalse(target.exists())
    }

    @Test
    fun aReadTimeoutOnTheAssetBecomesAGuidedError() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val target = File(temp.root, "app.apk")

        val error = assertThrows(IOException::class.java) {
            client(readTimeoutMs = 300).download(update(size = 0), target)
        }

        assertTrue("was '${error.message}'", error.message.orEmpty().contains("زمان دریافت"))
        assertFalse(target.exists())
    }

    @Test
    fun aReadTimeoutDuringTheCheckIsAFailureNotAnException() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val result = client(readTimeoutMs = 300).check()

        assertEquals(UpdateCheck.Failed("اتصال به GitHub برقرار نشد"), result)
    }

    @Test
    fun anOfflineDnsFailureIsReportedInPlainLanguage() {
        val result = UpdateClient(REPO, "2.2", apiBase = "http://mtproxyfinder-offline.invalid").check()

        assertEquals(UpdateCheck.Failed("اتصال به GitHub برقرار نشد"), result)
    }

    @Test
    fun aResponseCutOffMidBodyFailsClosed() {
        server.enqueue(MockResponse().setBody("""{"tag_name":"v2.4","assets":[{"name":"app.apk""""))

        val result = client().check()

        assertEquals(UpdateCheck.Failed("پاسخ GitHub قابل خواندن نبود"), result)
    }

    @Test
    fun aConnectionDroppedDuringTheReleaseBodyIsAFailure() {
        server.enqueue(
            MockResponse()
                .setBody("""{"tag_name":"v2.4","assets":[]}""")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )

        val result = client().check()

        // Exact reason, not merely "did not throw": the stream ends mid-body, so the
        // JSON never parses and the card says the answer was unreadable. (A drop that
        // raises IOException instead maps to the connection message; both are Failed.)
        assertEquals(UpdateCheck.Failed("پاسخ GitHub قابل خواندن نبود"), result)
    }

    @Test
    fun anHttpServerErrorDuringTheCheckIsNamedInPersian() {
        server.enqueue(MockResponse().setResponseCode(500))

        val result = client().check() as UpdateCheck.Failed

        assertTrue("was '${result.reason}'", result.reason.contains("500"))
        assertFalse(result.reason.startsWith("HTTP "))
    }

    // -------------------------------------------------------- insecure or missing

    @Test
    fun aPlainHttpAssetIsRefusedWithoutOpeningAConnection() {
        val target = File(temp.root, "app.apk")
        val insecure = update(size = APK_BYTES.size.toLong()).copy(
            apkUrl = "http://example.test/mtproxyfinder-2.3.apk",
        )

        val error = assertThrows(IOException::class.java) { client().download(insecure, target) }

        assertTrue("was '${error.message}'", error.message.orEmpty().contains("HTTPS"))
        assertEquals("no insecure URL may be contacted", 0, server.requestCount)
        assertFalse(target.exists())
    }

    @Test
    fun aMalformedAssetUrlIsRefusedNotGuessedAt() {
        val target = File(temp.root, "app.apk")
        val broken = update(size = 0).copy(apkUrl = "mtproxyfinder-2.3.apk")

        val error = assertThrows(IOException::class.java) { client().download(broken, target) }

        assertTrue("was '${error.message}'", error.message.orEmpty().contains("HTTPS"))
        assertFalse(target.exists())
    }

    @Test
    fun aReleaseWithoutAnApkNeverProducesADownload() {
        val error = assertThrows(IOException::class.java) {
            client().download(update(size = 0).copy(apkUrl = null), File(temp.root, "app.apk"))
        }

        assertTrue(error.message.orEmpty().contains("APK ندارد"))
    }

    @Test
    fun aNonHttpsAssetInTheReleaseIsNotOfferedAsADownload() {
        val body = releaseJson(
            """
            {"name":"mtproxyfinder-2.3.apk","browser_download_url":"http://example.test/app.apk","size":10}
            """.trimIndent(),
        )

        val update = (UpdateChecker.parseRelease(body, "2.2") as UpdateCheck.Available).update

        assertNull("a downgraded asset link must never become apkUrl", update.apkUrl)
        assertTrue(
            "only https or loopback test URLs may pass",
            update.apkUrl == null || UpdateChecker.isSecureAssetUrl(update.apkUrl),
        )
    }

    @Test
    fun aSecureAssetWinsOverAnInsecureOneInTheSameRelease() {
        val body = releaseJson(
            """
            {"name":"mtproxyfinder-2.3-insecure.apk","browser_download_url":"http://example.test/app.apk","size":10},
            {"name":"mtproxyfinder-2.3.apk","browser_download_url":"https://example.test/app.apk","size":20}
            """.trimIndent(),
        )

        val update = (UpdateChecker.parseRelease(body, "2.2") as UpdateCheck.Available).update

        assertEquals("https://example.test/app.apk", update.apkUrl)
    }

    // --------------------------------------------------------- corrupt metadata

    @Test
    fun malformedOrIncompleteMetadataAlwaysFailsClosedWithoutThrowing() {
        val bodies = listOf(
            "",
            "not json at all",
            "[]",
            "{}",
            """{"tag_name":""}""",
            """{"tag_name":null}""",
            """{"tag_name":"v2.4","assets":"not-an-array"}""",
            """{"tag_name":"v2.4","assets":{}}""",
            """{"tag_name":"v2.4","assets":[null]}""",
            """{"tag_name":"v2.4","assets":[{"name":"app.apk"}]}""",
            """{"tag_name":"v2.4","assets":[{"browser_download_url":"https://example.test/app.apk"}]}""",
            """{"tag_name":"v2.4","assets":[{"name":"app.apk","browser_download_url":"https://example.test/app.apk","size":"abc"}]}""",
            """{"tag_name":"v2.4","assets":[{"name":"app.apk","browser_download_url":"https://example.test/app.apk","size":-1}]}""",
            """{"tag_name":"v2.4","assets":[{"name":"app.apk","browser_download_url":"https://example.test/app.apk","digest":42}]}""",
            """{"tag_name":"v2.4","assets":[{"name":"app.apk","browser_download_url":"https://example.test/app.apk","digest":"sha1:abc"}]}""",
            """{"tag_name":"v2.4","assets":[{"name":"","browser_download_url":"","size":0}]}""",
        )

        bodies.forEach { body ->
            val result = runCatching { UpdateChecker.parseRelease(body, "2.2") }
            assertTrue("parseRelease threw on: $body", result.isSuccess)
            when (val parsed = result.getOrThrow()) {
                is UpdateCheck.Failed -> assertTrue(
                    "a failure must carry a reason for: $body",
                    parsed.reason.isNotBlank(),
                )

                is UpdateCheck.Available -> {
                    val url = parsed.update.apkUrl
                    assertTrue(
                        "an available update must never carry an insecure URL for: $body",
                        url == null || UpdateChecker.isSecureAssetUrl(url),
                    )
                    val digest = parsed.update.sha256
                    assertTrue(
                        "a digest this updater cannot verify must be dropped: $body",
                        digest == null || digest.length == 64,
                    )
                }

                UpdateCheck.UpToDate -> Unit
            }
        }
    }

    @Test
    fun anEmptyVersionNeverProducesADownload() {
        val update = (UpdateChecker.parseRelease("""{"tag_name":"v","assets":[]}""", "2.2"))
        assertEquals(UpdateCheck.UpToDate, update)
        assertFalse(UpdateChecker.isNewer("v", "2.2"))
    }

    @Test
    fun aVersionTagCannotEscapeTheDownloadDirectory() {
        val hostile = listOf("../../files/evil", "..", "/etc/passwd", "a/../../b", "..%2F..%2Fevil", "")

        hostile.forEach { version ->
            val name = UpdateChecker.downloadFileName(version)
            assertTrue("name must be a leaf: $name", !name.contains('/') && !name.contains('\\'))
            assertFalse("name must not start a traversal: $name", name.startsWith("."))
            assertTrue("name must stay an APK: $name", name.endsWith(".apk"))
            assertTrue("name must be bounded: $name", name.length <= 64 + "mtproxyfinder-".length + 4)
        }
        assertEquals("mtproxyfinder-update.apk", UpdateChecker.downloadFileName(""))
    }

    @Test
    fun aLoopbackTestServerIsTheOnlyPlainHttpUrlAccepted() {
        assertTrue(UpdateChecker.isSecureAssetUrl("https://example.test/app.apk"))
        assertTrue(UpdateChecker.isSecureAssetUrl("http://127.0.0.1:8080/app.apk"))
        assertTrue(UpdateChecker.isSecureAssetUrl("http://localhost:8080/app.apk"))
        assertFalse(UpdateChecker.isSecureAssetUrl("http://example.test/app.apk"))
        assertFalse(UpdateChecker.isSecureAssetUrl("ftp://example.test/app.apk"))
        assertFalse(UpdateChecker.isSecureAssetUrl("app.apk"))
        assertFalse(UpdateChecker.isSecureAssetUrl("https://"))
        assertFalse(UpdateChecker.isSecureAssetUrl(null))
    }

    // ------------------------------------------------------------------- helpers

    private fun client(readTimeoutMs: Int = 20_000) =
        UpdateClient(
            REPO,
            "2.2",
            apiBase = server.url("/").toString().trimEnd('/'),
            readTimeoutMs = readTimeoutMs,
            // No sleep between attempts: the retry path is exercised, not waited on.
            retryDelayMs = 0,
        )

    private fun update(size: Long = APK_BYTES.size.toLong(), sha256: String? = null) = AppUpdate(
        version = "2.3",
        releaseUrl = server.url("/releases/v2.3").toString(),
        apkUrl = server.url("/download/app.apk").toString(),
        apkName = "mtproxyfinder-2.3.apk",
        sizeBytes = size,
        notes = "",
        sha256 = sha256,
    )

    private fun releaseJson(assets: String): String = """
        {
          "tag_name": "v2.3",
          "html_url": "${server.url("/releases/v2.3")}",
          "body": "",
          "assets": [$assets]
        }
    """.trimIndent()

    private companion object {
        const val REPO = "Linux01/MTProxyFinder"
        val APK_BYTES = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x08, 0x00, 0x01, 0x02)
    }
}
