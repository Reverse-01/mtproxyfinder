package app.mtproxyfinder

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.security.MessageDigest

/**
 * Resuming a package download that was cut short.
 *
 * A release APK is several megabytes and a mobile connection can drop halfway
 * through; starting the transfer from zero every time is what makes an update
 * impossible on a poor link. These cases pin the contract: the bytes already on
 * disk are continued with a `Range` request, a host that ignores `Range` is never
 * appended to, and every path still ends in the release's own size and digest.
 */
class UpdateResumeTest {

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
    fun aPartialFileFromAPreviousSessionIsContinuedWithARangeRequest() {
        val part = seedPartial(APK_BYTES, 6)
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 6-9/${APK_BYTES.size}")
                .setHeader("Content-Length", (APK_BYTES.size - 6).toString())
                .setBody(Buffer().write(APK_BYTES, 6, APK_BYTES.size - 6)),
        )
        val target = File(temp.root, "app.apk")

        val file = client().download(update(), target)

        assertArrayEquals(APK_BYTES, file.readBytes())
        assertEquals("the request must ask for the missing tail", "bytes=6-", server.takeRequest().getHeader("Range"))
        assertFalse("the partial file is renamed, not left behind", part.exists())
    }

    @Test
    fun aHostThatIgnoresRangeIsRestartedInsteadOfAppendedTo() {
        seedPartial(APK_BYTES, 6)
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))
        val target = File(temp.root, "app.apk")

        val file = client().download(update(), target)

        assertEquals(
            "a 200 body starts at byte 0, so appending it would double the prefix",
            APK_BYTES.size.toLong(),
            file.length(),
        )
        assertArrayEquals(APK_BYTES, file.readBytes())
    }

    @Test
    fun a206ForAnotherRangeOrAnotherPackageIsNotAppended() {
        seedPartial(APK_BYTES, 6)
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-3/${APK_BYTES.size}")
                .setHeader("Content-Length", "4")
                .setBody(Buffer().write(APK_BYTES, 0, 4)),
        )
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))
        val target = File(temp.root, "app.apk")

        val file = client().download(update(), target)

        assertArrayEquals(APK_BYTES, file.readBytes())
        assertEquals(2, server.requestCount)
        assertEquals("bytes=6-", server.takeRequest().getHeader("Range"))
        assertNull(
            "the restart must be a plain request, not another range",
            server.takeRequest().getHeader("Range"),
        )
    }

    @Test
    fun aRangeTheHostCannotSatisfyRestartsTheWholeDownload() {
        seedPartial(APK_BYTES, 6)
        server.enqueue(MockResponse().setResponseCode(416))
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))
        val target = File(temp.root, "app.apk")

        val file = client().download(update(), target)

        assertArrayEquals(APK_BYTES, file.readBytes())
        assertEquals("bytes=6-", server.takeRequest().getHeader("Range"))
        assertNull("after a 416 the body is requested whole", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun aPartialFileLongerThanTheReleaseIsDiscardedBeforeAnyRequest() {
        seedPartial(APK_BYTES, APK_BYTES.size + 2)
        server.enqueue(MockResponse().setBody(Buffer().write(APK_BYTES)))
        val target = File(temp.root, "app.apk")

        val file = client().download(update(), target)

        assertArrayEquals(APK_BYTES, file.readBytes())
        assertNull(
            "an unusable leftover must not be announced as a range",
            server.takeRequest().getHeader("Range"),
        )
    }

    @Test
    fun aFailedAttemptKeepsItsBytesSoTheNextAttemptCanContinue() {
        // The body is shorter than the Content-Length the server declared: the
        // transfer ends with an exception after six bytes have been written.
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(APK_BYTES, 0, 6))
                .setHeader("Content-Length", APK_BYTES.size.toString()),
        )
        val target = File(temp.root, "app.apk")
        val part = File(target.path + ".part")
        val percents = mutableListOf<Int>()

        assertThrows(IOException::class.java) {
            client().download(update(), target) { percents += it }
        }

        assertTrue("the bytes already received must survive the failure", part.isFile)
        assertEquals(6L, part.length())

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 6-9/${APK_BYTES.size}")
                .setHeader("Content-Length", "4")
                .setBody(Buffer().write(APK_BYTES, 6, 4)),
        )
        val file = client().download(update(), target) { percents += it }

        assertArrayEquals(APK_BYTES, file.readBytes())
        assertEquals(100, percents.last())
    }

    // ------------------------------------------------------------------- helpers

    private fun client() = UpdateClient(
        REPO,
        "2.9",
        apiBase = server.url("/").toString().trimEnd('/'),
        retryDelayMs = 0,
    )

    private fun seedPartial(bytes: ByteArray, length: Int): File {
        val part = File(temp.root, "app.apk.part")
        // A prefix of the package, or padded garbage when a test seeds more bytes
        // than the release itself (an unusable leftover).
        part.writeBytes(bytes.copyOf(length))
        return part
    }

    private fun update() = AppUpdate(
        version = "2.10",
        releaseUrl = server.url("/releases/v2.10").toString(),
        apkUrl = server.url("/download/app.apk").toString(),
        apkName = "mtproxyfinder-2.10.apk",
        sizeBytes = APK_BYTES.size.toLong(),
        notes = "",
        sha256 = sha256(APK_BYTES),
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val REPO = "Reverse-01/mtproxyfinder"
        val APK_BYTES = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x08, 0x00, 0x01, 0x02)
    }
}
