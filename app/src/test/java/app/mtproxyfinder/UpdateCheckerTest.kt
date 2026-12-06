package app.mtproxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The update decision must be right offline: a wrong compare spams or hides updates. */
class UpdateCheckerTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun newerMinorAndPatchVersionsWin() {
        assertTrue(UpdateChecker.isNewer("2.3", "2.2"))
        assertTrue(UpdateChecker.isNewer("v2.3", "2.2.9"))
        assertTrue(UpdateChecker.isNewer("2.2.1", "2.2"))
        assertTrue(UpdateChecker.isNewer("3", "2.99.99"))
    }

    @Test
    fun segmentsAreComparedNumericallyNotAsText() {
        assertTrue("2.10 must beat 2.9", UpdateChecker.isNewer("2.10", "2.9"))
        assertFalse(UpdateChecker.isNewer("2.9", "2.10"))
        assertTrue(UpdateChecker.isNewer("2.10.1", "2.9.9"))
    }

    @Test
    fun segmentsTooLargeForAnIntStillCompareCorrectly() {
        assertTrue(UpdateChecker.isNewer("2.99999999999999999999", "2.9"))
        assertFalse(UpdateChecker.isNewer("2.9", "2.99999999999999999999"))
        assertFalse(UpdateChecker.isNewer("2.000000000004", "2.4"))
        assertTrue(UpdateChecker.isNewer("1.00000000000000000001", "1"))
        assertFalse(UpdateChecker.isNewer("1.000", "1"))
    }

    @Test
    fun sameOrOlderVersionsAreNotAnUpdate() {
        assertFalse(UpdateChecker.isNewer("2.3", "2.3"))
        assertFalse(UpdateChecker.isNewer("v2.3", "2.3"))
        assertFalse(UpdateChecker.isNewer("2.2", "2.3"))
        assertFalse(UpdateChecker.isNewer("", "2.3"))
        assertFalse(UpdateChecker.isNewer("latest", "2.3"))
    }

    @Test
    fun prereleasesNeverOutrankTheFinalRelease() {
        assertFalse(UpdateChecker.isNewer("2.4-beta", "2.4"))
        assertTrue(UpdateChecker.isNewer("2.4", "2.4-beta"))
        assertTrue(UpdateChecker.isNewer("2.4-beta", "2.3"))
    }

    @Test
    fun parsesTheReleaseAndItsApkAsset() {
        val result = UpdateChecker.parseRelease(
            releaseJson(
                tag = "v2.4",
                assets = """
                    {"name":"notes.txt","browser_download_url":"https://example.test/notes.txt","size":12},
                    {"name":"MTProxyFinder-2.4.apk","browser_download_url":"https://example.test/app.apk","size":6300000}
                """.trimIndent(),
            ),
            currentVersion = "2.3",
        )

        val update = (result as UpdateCheck.Available).update
        assertEquals("2.4", update.version)
        assertEquals("https://example.test/app.apk", update.apkUrl)
        assertEquals("MTProxyFinder-2.4.apk", update.apkName)
        assertEquals(6_300_000L, update.sizeBytes)
        assertEquals("https://github.test/releases/v2.4", update.releaseUrl)
        assertEquals("faster scans", update.notes)
    }

    @Test
    fun prefersTheAppApkWhenAReleaseCarriesSeveral() {
        val result = UpdateChecker.parseRelease(
            releaseJson(
                tag = "v2.4",
                assets = """
                    {"name":"helper-2.4.apk","browser_download_url":"https://example.test/helper.apk","size":10},
                    {"name":"mtproxyfinder-2.4.apk","browser_download_url":"https://example.test/app.apk","size":20}
                """.trimIndent(),
            ),
            currentVersion = "2.3",
        )

        assertEquals("https://example.test/app.apk", (result as UpdateCheck.Available).update.apkUrl)
    }

    @Test
    fun theAssetNamedForTheReleaseWinsOverAnotherApkOfTheSameApp() {
        // A release that also publishes a per-ABI build: both names mention the app,
        // so "first name containing mtproxy" would hand the user the arm64 package
        // on any device. The exact release name must win.
        val result = UpdateChecker.parseRelease(
            releaseJson(
                tag = "v3.1",
                assets = """
                    {"name":"mtproxyfinder-3.1-arm64.apk","browser_download_url":"https://example.test/arm64.apk","size":10},
                    {"name":"mtproxyfinder-3.1.apk","browser_download_url":"https://example.test/app.apk","size":20}
                """.trimIndent(),
            ),
            currentVersion = "3.0",
        )

        val update = (result as UpdateCheck.Available).update
        assertEquals("https://example.test/app.apk", update.apkUrl)
        assertEquals("mtproxyfinder-3.1.apk", update.apkName)
    }

    @Test
    fun severalApksThatDoNotIdentifyTheAppAreNotGuessedAt() {
        val result = UpdateChecker.parseRelease(
            releaseJson(
                tag = "v3.1",
                assets = """
                    {"name":"crash-report.apk","browser_download_url":"https://example.test/a.apk","size":10},
                    {"name":"symbols.apk","browser_download_url":"https://example.test/b.apk","size":20}
                """.trimIndent(),
            ),
            currentVersion = "3.0",
        )

        val update = (result as UpdateCheck.Available).update
        assertNull("an arbitrary pick would download the wrong package", update.apkUrl)
        assertTrue("the user must still be able to open the release page", update.releaseUrl.isNotBlank())
    }

    @Test
    fun aLoneApkIsAcceptedEvenWhenItsNameIsUnconventional() {
        val result = UpdateChecker.parseRelease(
            releaseJson(
                tag = "v3.1",
                assets = """
                    {"name":"release.apk","browser_download_url":"https://example.test/only.apk","size":20}
                """.trimIndent(),
            ),
            currentVersion = "3.0",
        )

        assertEquals("https://example.test/only.apk", (result as UpdateCheck.Available).update.apkUrl)
    }

    @Test
    fun aReleaseWithoutAnApkIsStillReportedSoThePageCanBeOpened() {
        val result = UpdateChecker.parseRelease(
            releaseJson(tag = "v2.4", assets = ""),
            currentVersion = "2.3",
        )

        val update = (result as UpdateCheck.Available).update
        assertNull(update.apkUrl)
        assertEquals("2.4", update.version)
        assertTrue(update.releaseUrl.isNotBlank())
    }

    @Test
    fun anOlderOrEqualReleaseMeansNoUpdate() {
        assertEquals(
            UpdateCheck.UpToDate,
            UpdateChecker.parseRelease(releaseJson(tag = "v2.3"), currentVersion = "2.3"),
        )
        assertEquals(
            UpdateCheck.UpToDate,
            UpdateChecker.parseRelease(releaseJson(tag = "v2.1"), currentVersion = "2.3"),
        )
    }

    @Test
    fun aBrokenResponseFailsClosed() {
        assertTrue(UpdateChecker.parseRelease("<html>rate limited</html>", "2.3") is UpdateCheck.Failed)
        assertTrue(UpdateChecker.parseRelease("""{"html_url":"x"}""", "2.3") is UpdateCheck.Failed)
        assertTrue(UpdateChecker.parseRelease("", "2.3") is UpdateCheck.Failed)
    }

    @Test
    fun onlyZipHeadersAreTreatedAsAnApk() {
        val apk = File(temp.root, "real.apk").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00))
        }
        assertTrue(UpdateChecker.looksLikeApk(apk))

        val html = File(temp.root, "blocked.apk").apply { writeText("<html>captive portal</html>") }
        assertFalse(UpdateChecker.looksLikeApk(html))

        assertFalse(UpdateChecker.looksLikeApk(File(temp.root, "missing.apk")))
        assertFalse(UpdateChecker.looksLikeApk(File(temp.root, "empty.apk").apply { createNewFile() }))
    }

    @Test
    fun readsThePublishedSha256ForTheApkAsset() {
        val result = UpdateChecker.parseRelease(
            releaseJson(
                tag = "v2.5",
                assets = """
                    {"name":"mtproxyfinder-2.5.apk","browser_download_url":"https://example.test/app.apk","size":6300000,"digest":"sha256:${ZERO_DIGEST.uppercase()}"}
                """.trimIndent(),
            ),
            currentVersion = "2.4",
        )

        assertEquals(ZERO_DIGEST, (result as UpdateCheck.Available).update.sha256)
    }

    @Test
    fun aReleaseWithoutADigestIsNotGivenOne() {
        val result = UpdateChecker.parseRelease(releaseJson(tag = "v2.5"), currentVersion = "2.4")
        assertNull((result as UpdateCheck.Available).update.sha256)
    }

    @Test
    fun digestsThisUpdaterCannotVerifyAreIgnored() {
        assertNull(UpdateChecker.sha256Digest(""))
        assertNull(UpdateChecker.sha256Digest("md5:d41d8cd98f00b204e9800998ecf8427e"))
        assertNull(UpdateChecker.sha256Digest("sha256:abc"))
        assertNull(UpdateChecker.sha256Digest("sha256:" + "z".repeat(64)))
        assertEquals(ZERO_DIGEST, UpdateChecker.sha256Digest("SHA256:" + ZERO_DIGEST.uppercase()))
    }

    @Test
    fun fingerprintsFilesSoADownloadCanBeChecked() {
        val file = File(temp.root, "abc.bin").apply { writeBytes("abc".toByteArray()) }
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            UpdateChecker.fileSha256(file),
        )
    }

    private fun releaseJson(
        tag: String,
        assets: String = """
            {"name":"mtproxyfinder-${tag.removePrefix("v")}.apk","browser_download_url":"https://example.test/app.apk","size":6300000}
        """.trimIndent(),
        body: String = "faster scans",
    ): String = """
        {
          "tag_name": "$tag",
          "html_url": "https://github.test/releases/$tag",
          "body": "$body",
          "assets": [$assets]
        }
    """.trimIndent()

    private companion object {
        const val ZERO_DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    }
}
