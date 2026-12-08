package app.mtproxyfinder

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** The updater's network half, driven by a local server instead of GitHub. */
class UpdateClientTest {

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

    @Test
    fun checkReadsTheLatestReleaseAndReportsAnUpdate() {
        server.enqueue(MockResponse().setBody(releaseJson("v2.3")))

        val result = UpdateClient(REPO, "2.2", apiBase = apiBase()).check()

        val update = (result as UpdateCheck.Available).update
        assertEquals("2.3", update.version)
        assertEquals(APK_BYTES.size.toLong(), update.sizeBytes)
        assertEquals(server.url("/download/app.apk").toString(), update.apkUrl)
        val request = server.takeRequest()
        assertEquals("/repos/$REPO/releases/latest", request.path)
        assertTrue(
            "GitHub rejects requests without its media type",
            request.getHeader("Accept").orEmpty().contains("vnd.github"),
        )
    }

    @Test
    fun anEqualTagMeansNoUpdate() {
        server.enqueue(MockResponse().setBody(releaseJson("v2.2")))
        assertEquals(UpdateCheck.UpToDate, UpdateClient(REPO, "2.2", apiBase = apiBase()).check())
    }

    @Test
    fun aMissingRepositoryIsReportedInPlainLanguage() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))

        val failure = UpdateClient(REPO, "2.2", apiBase = apiBase()).check() as UpdateCheck.Failed
        assertEquals("مخزن بروزرسانی ($REPO) پیدا نشد", failure.reason)
        assertEquals("/repos/$REPO/releases/latest", server.takeRequest().path)
        assertEquals("a 404 must be disambiguated with one repository lookup", "/repos/$REPO", server.takeRequest().path)
    }

    @Test
    fun aRepositoryWithoutReleasesIsNotReportedAsMissing() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        server.enqueue(MockResponse().setBody("""{"full_name":"$REPO","has_downloads":true}"""))

        val failure = UpdateClient(REPO, "2.2", apiBase = apiBase()).check() as UpdateCheck.Failed
        assertEquals("مخزن $REPO هست ولی هنوز ریلیزی منتشر نشده است", failure.reason)
    }

    @Test
    fun aRateLimitDuringTheRepositoryLookupIsStillReportedAsRateLimit() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"message":"rate limit"}"""))

        val failure = UpdateClient(REPO, "2.2", apiBase = apiBase()).check() as UpdateCheck.Failed
        assertTrue(failure.reason.contains("سهمیه"))
    }

    @Test
    fun rateLimitingIsReportedInPlainLanguage() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"rate limit"}"""))

        val failure = UpdateClient(REPO, "2.2", apiBase = apiBase()).check() as UpdateCheck.Failed
        assertTrue(failure.reason.contains("سهمیه"))
    }

    @Test
    fun aBlankRepositoryFailsWithoutAnyRequest() {
        val failure = UpdateClient("", "2.2", apiBase = apiBase()).check() as UpdateCheck.Failed
        assertTrue(failure.reason.contains("تنظیم نشده"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun downloadWritesTheApkAndReportsProgress() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/vnd.android.package-archive")
                .setBody(Buffer().write(APK_BYTES)),
        )
        val target = File(temp.root, "updates/mtproxyfinder-2.3.apk")
        val percents = mutableListOf<Int>()

        val file = UpdateClient(REPO, "2.2", apiBase = apiBase())
            .download(update(size = APK_BYTES.size.toLong()), target) { percents += it }

        assertArrayEquals(APK_BYTES, file.readBytes())
        assertEquals(100, percents.last())
        assertEquals("the download must not leave a partial file", false, File("${target.path}.part").exists())
    }

    @Test
    fun downloadFollowsGitHubsRedirectToTheAssetHost() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/objects/app.apk")))
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))
        val target = File(temp.root, "app.apk")

        val file = UpdateClient(REPO, "2.2", apiBase = apiBase())
            .download(update(size = APK_BYTES.size.toLong()), target)

        assertArrayEquals(APK_BYTES, file.readBytes())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aRedirectThatDowngradesToPlainHttpIsRefusedBeforeTheHopIsRequested() {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "http://mirror.example.test/app.apk"),
        )
        val target = File(temp.root, "app.apk")

        val error = assertThrows(IOException::class.java) {
            UpdateClient(REPO, "2.2", apiBase = apiBase(), retryDelayMs = 0)
                .download(update(size = APK_BYTES.size.toLong()), target)
        }

        assertTrue("was '${error.message}'", error.message.orEmpty().contains("امن نیست"))
        assertEquals("the downgraded hop must never be contacted", 1, server.requestCount)
        assertFalse(target.exists())
        assertFalse(File("${target.path}.part").exists())
    }

    @Test
    fun anEndlessRedirectChainStopsAtTheHopLimit() {
        repeat(6) { index ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", server.url("/hop$index")),
            )
        }
        val target = File(temp.root, "app.apk")

        val error = assertThrows(IOException::class.java) {
            UpdateClient(REPO, "2.2", apiBase = apiBase(), retryDelayMs = 0)
                .download(update(size = APK_BYTES.size.toLong()), target)
        }

        assertTrue("was '${error.message}'", error.message.orEmpty().contains("بیش از حد مجاز"))
        assertEquals("the first request plus five hops", 6, server.requestCount)
    }

    @Test
    fun aTransientServerErrorOnTheAssetIsRetriedAndTheDownloadStillSucceeds() {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))
        val target = File(temp.root, "app.apk")

        val file = UpdateClient(REPO, "2.2", apiBase = apiBase(), retryDelayMs = 0)
            .download(update(size = APK_BYTES.size.toLong()), target)

        assertArrayEquals(APK_BYTES, file.readBytes())
        assertEquals("a 5xx must be retried once here", 2, server.requestCount)
    }

    @Test
    fun anHtmlErrorPageIsNeverInstalledAsAnApk() {
        server.enqueue(MockResponse().setBody("<html>captive portal</html>"))
        val target = File(temp.root, "app.apk")

        val error = assertThrows(IOException::class.java) {
            UpdateClient(REPO, "2.2", apiBase = apiBase()).download(update(size = 0), target)
        }

        assertTrue(error.message.orEmpty().contains("معتبر نیست"))
        assertFalse(target.exists())
        assertFalse(File("${target.path}.part").exists())
    }

    @Test
    fun aTruncatedDownloadIsRejected() {
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))
        val target = File(temp.root, "app.apk")

        val error = assertThrows(IOException::class.java) {
            UpdateClient(REPO, "2.2", apiBase = apiBase())
                .download(update(size = APK_BYTES.size.toLong() + 10), target)
        }

        assertTrue(error.message.orEmpty().contains("کامل نیست"))
        assertFalse(target.exists())
    }

    @Test
    fun aReleaseWithoutAnApkCannotBeDownloaded() {
        val error = assertThrows(IOException::class.java) {
            UpdateClient(REPO, "2.2", apiBase = apiBase())
                .download(update(size = 0).copy(apkUrl = null), File(temp.root, "app.apk"))
        }
        assertTrue(error.message.orEmpty().contains("APK ندارد"))
    }

    @Test
    fun downloadVerifiesTheSha256TheReleasePublished() {
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))
        val target = File(temp.root, "app.apk")

        val file = UpdateClient(REPO, "2.2", apiBase = apiBase()).download(
            update(size = APK_BYTES.size.toLong(), sha256 = sha256(APK_BYTES)),
            target,
        )

        assertArrayEquals(APK_BYTES, file.readBytes())
    }

    @Test
    fun aPackageThatDoesNotMatchThePublishedSha256IsRejected() {
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))
        val target = File(temp.root, "app.apk")

        val error = assertThrows(IOException::class.java) {
            UpdateClient(REPO, "2.2", apiBase = apiBase())
                .download(update(size = APK_BYTES.size.toLong(), sha256 = "0".repeat(64)), target)
        }

        assertTrue(error.message.orEmpty().contains("چک‌سام"))
        assertFalse(target.exists())
        assertFalse(File("${target.path}.part").exists())
    }

    @Test
    fun aNetworkFailureDuringTheRepositoryLookupIsNotReportedAsAMissingRelease() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        val failure = UpdateClient(REPO, "2.2", apiBase = apiBase()).check() as UpdateCheck.Failed

        assertEquals("اتصال به GitHub برقرار نشد", failure.reason)
    }

    @Test
    fun theShippedBuildPointsAtARealReleaseChannel() {
        val repo = BuildConfig.UPDATE_REPO
        assertTrue("the released APK must carry an update channel", repo.isNotBlank())
        assertTrue("owner/repo expected, was '$repo'", Regex("""^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$""").matches(repo))
    }

    private fun apiBase() = server.url("/").toString().trimEnd('/')

    private fun update(size: Long, sha256: String? = null) = AppUpdate(
        version = "2.3",
        releaseUrl = server.url("/releases/v2.3").toString(),
        apkUrl = server.url("/download/app.apk").toString(),
        apkName = "mtproxyfinder-2.3.apk",
        sizeBytes = size,
        notes = "",
        sha256 = sha256,
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun releaseJson(tag: String): String = """
        {
          "tag_name": "$tag",
          "html_url": "${server.url("/releases/$tag")}",
          "body": "corroboration and in-app updates",
          "assets": [
            {
              "name": "mtproxyfinder-2.3.apk",
              "browser_download_url": "${server.url("/download/app.apk")}",
              "size": ${APK_BYTES.size}
            }
          ]
        }
    """.trimIndent()

    private companion object {
        const val REPO = "Linux01/MTProxyFinder"
        val APK_BYTES = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x08, 0x00, 0x01, 0x02)
    }
}
