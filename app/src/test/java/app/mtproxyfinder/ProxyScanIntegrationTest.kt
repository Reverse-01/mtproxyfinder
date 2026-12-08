package app.mtproxyfinder

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * Exercises the production path end to end without the internet:
 * local HTTP feeds -> HTML/JSON parsing -> TCP filter -> real MTProto handshake.
 * The decoy accepts TCP but never answers MTProto, so the test also proves the
 * second filter is what decides which proxy is exposed to the UI.
 */
class ProxyScanIntegrationTest {

    @Test
    fun scansParsesAndVerifiesOnlyRealMtProtoProxies() = runBlocking {
        val mtproto = LocalMtProtoProxy(hex(SIMPLE_SECRET))
        val tcpOnly = TcpOnlyServer()
        val web = MockWebServer()

        try {
            val textFeed = buildString {
                appendLine("tg://proxy?server=127.0.0.1&port=${mtproto.port}&secret=$SIMPLE_SECRET")
                appendLine("https://t.me/proxy?server=127.0.0.1&port=${mtproto.port}&secret=$SIMPLE_SECRET")
                appendLine("tg://proxy?server=127.0.0.1&port=1&secret=not-a-secret")
            }
            val htmlFeed = """
                <html><body>
                <a href="https://t.me/proxy?server=127.0.0.1&amp;port=${tcpOnly.port}&amp;secret=$DD_SECRET">proxy</a>
                </body></html>
            """.trimIndent()
            val jsonFeed = """
                {"proxies":[
                  {"host":"127.0.0.1","port":${mtproto.port},"secret":"$SIMPLE_SECRET"},
                  {"host":"127.0.0.1","port":${tcpOnly.port},"secret":"$DD_SECRET"},
                  {"host":"127.0.0.1","port":1,"secret":"nope"}
                ]}
            """.trimIndent()

            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.path) {
                        "/feed.txt" -> MockResponse().setResponseCode(200).setBody(textFeed)
                        "/channel.html" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "text/html; charset=utf-8")
                            .setBody(htmlFeed)
                        "/api.json" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody(jsonFeed)
                        "/broken" -> MockResponse().setResponseCode(500)
                        else -> MockResponse().setResponseCode(404)
                    }
            }
            web.start()
            val base = web.url("/").toString().trimEnd('/')

            val sources = listOf(
                ProxySource("local-text", "$base/feed.txt", ProxySourceFormat.TEXT),
                ProxySource("local-html", "$base/channel.html", ProxySourceFormat.TEXT),
                ProxySource("local-json", "$base/api.json", ProxySourceFormat.JSON),
                ProxySource("broken-feed", "$base/broken", ProxySourceFormat.TEXT),
            )

            val fetch = ProxyRepository.fetchAll(sources)
            assertEquals("channels parsed", 3, fetch.okSources)
            assertEquals("channels total", 4, fetch.totalSources)
            assertEquals("source error", 1, fetch.errors.size)
            assertEquals("deduped proxies", 2, fetch.proxies.size)
            assertNotNull(fetch.proxies.find { it.port == mtproto.port })
            assertNotNull(fetch.proxies.find { it.port == tcpOnly.port })
            assertTrue("duplicate endpoint was kept", fetch.proxies.count { it.port == mtproto.port } == 1)
            // Dedupe keeps the first occurrence, so the JSON duplicates do not
            // replace the text/HTML sources they repeat.
            assertEquals(
                "dedupe keeps first source",
                setOf("local-text", "local-html"),
                fetch.proxies.map { it.source }.toSet(),
            )
            assertEquals(
                "the text and JSON feeds corroborate the MTProto endpoint",
                listOf("local-text", "local-json"),
                fetch.proxies.first { it.port == mtproto.port }.sources,
            )
            assertEquals(
                "the HTML and JSON feeds corroborate the TCP-only endpoint",
                listOf("local-html", "local-json"),
                fetch.proxies.first { it.port == tcpOnly.port }.sources,
            )

            val tcpAlive = ProxyTester(samples = 1, timeoutMs = 1_500, concurrency = 2)
                .testAll(fetch.proxies)
                .toList()
                .mapNotNull { it.alive }
            assertEquals("both endpoints accept TCP", 2, tcpAlive.size)

            val probeResults = MtProtoProber(timeoutMs = 2_000, concurrency = 2)
                .verifyAll(tcpAlive)
                .toList()
            val verified = probeResults.mapNotNull { it.verified }
            assertEquals("only the real MTProto endpoint survives", 1, verified.size)
            assertEquals(mtproto.port, verified.single().port)
            assertEquals("obfuscated2", verified.single().transport)
            assertEquals("TCP-only decoy must be rejected", 1, probeResults.count { it.verified == null })

            val report = buildString {
                appendLine("channels_ok=${fetch.okSources}/${fetch.totalSources}")
                appendLine("source_errors=" + fetch.errors.joinToString("; "))
                appendLine("parsed_unique=${fetch.proxies.size}")
                appendLine("corroborated=${fetch.proxies.count { it.sourceCount > 1 }}")
                fetch.proxies.sortedBy { it.port }.forEach { proxy ->
                    appendLine(
                        "parsed=${proxy.server}:${proxy.port} " +
                            "secret_type=${SecretParser.parse(proxy.secret)?.transport} source=${proxy.source}",
                    )
                }
                appendLine("tcp_alive=${tcpAlive.size}")
                appendLine("mtproto_verified=${verified.size} rejected=${probeResults.count { it.verified == null }}")
                verified.forEach { proxy ->
                    appendLine(
                        "verified=${proxy.server}:${proxy.port} " +
                            "transport=${proxy.transport} latency_ms=${proxy.latencyMs}",
                    )
                }
            }
            File("build/integration-scan-report.txt").writeText(report)
            println(report)
            assertTrue("integration report missing", File("build/integration-scan-report.txt").length() > 0)
        } finally {
            web.shutdown()
            mtproto.close()
            tcpOnly.close()
        }
    }

    /** Accepts multiple connections because the TCP filter connects before the probe. */
    private class LocalMtProtoProxy(private val secret: ByteArray) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort

        private val acceptor = thread(isDaemon = true, name = "fake-mtproto") {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (error: Exception) {
                    break
                }
                thread(isDaemon = true, name = "fake-mtproto-client") {
                    runCatching { serve(client) }
                }
            }
        }

        private fun serve(client: Socket) {
            client.use { socket ->
                socket.soTimeout = 3_000
                val input = socket.getInputStream()
                val output = socket.getOutputStream()

                val wire = readFully(input, 64)
                val decryptor = AesCtr(
                    key = sha256(wire.copyOfRange(8, 40) + secret),
                    iv = wire.copyOfRange(40, 56),
                )
                val decrypted = decryptor.process(wire)
                check(readIntLE(decrypted, 56) == INTERMEDIATE) { "client did not use intermediate transport" }

                val reversed = wire.copyOfRange(8, 56).reversedArray()
                val encryptor = AesCtr(
                    key = sha256(reversed.copyOfRange(0, 32) + secret),
                    iv = reversed.copyOfRange(32, 48),
                )

                val length = readIntLE(decryptor.process(readFully(input, 4)), 0)
                check(length in 1..65_536) { "bad request frame length" }
                val request = decryptor.process(readFully(input, length))
                check(readIntLE(request, 20) == REQ_PQ_MULTI) { "expected req_pq_multi" }
                val nonce = request.copyOfRange(24, 40)

                val reply = resPq(nonce)
                val frame = ByteArray(4 + reply.size)
                putIntLE(frame, 0, reply.size)
                System.arraycopy(reply, 0, frame, 4, reply.size)
                output.write(encryptor.process(frame))
                output.flush()
            }
        }

        private fun resPq(nonce: ByteArray): ByteArray {
            val body = ByteArrayOutputStream().apply {
                write(leInt(RES_PQ))
                write(nonce)
                write(randomBytes(16))
                write(leInt(4))
                write(byteArrayOf(0x17, 0x2f, 0x91.toByte(), 0x0b))
                write(leInt(1))
                write(ByteArray(8))
            }.toByteArray()
            return ByteArrayOutputStream().apply {
                write(ByteArray(8))
                write(leLong((System.currentTimeMillis() / 1000L shl 32) and -4L))
                write(leInt(body.size))
                write(body)
            }.toByteArray()
        }

        override fun close() {
            runCatching { server.close() }
            acceptor.join(1_000)
        }
    }

    private class TcpOnlyServer : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort

        private val acceptor = thread(isDaemon = true, name = "tcp-only") {
            while (!server.isClosed) {
                try {
                    server.accept().close()
                } catch (error: Exception) {
                    break
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            acceptor.join(1_000)
        }
    }

    private class AesCtr(key: ByteArray, iv: ByteArray) {
        private val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }
        private val counter = iv.copyOf()
        private val keyStream = ByteArray(16)
        private var used = 16

        fun process(input: ByteArray): ByteArray {
            val out = ByteArray(input.size)
            for (index in input.indices) {
                if (used == 16) {
                    val block = cipher.update(counter)
                    System.arraycopy(block, 0, keyStream, 0, 16)
                    incrementCounter()
                    used = 0
                }
                out[index] = (input[index].toInt() xor keyStream[used].toInt()).toByte()
                used++
            }
            return out
        }

        private fun incrementCounter() {
            for (index in 15 downTo 0) {
                counter[index] = (counter[index] + 1).toByte()
                if (counter[index] != 0.toByte()) break
            }
        }
    }

    private companion object {
        const val SIMPLE_SECRET = "0123456789abcdef0123456789abcdef"
        const val DD_SECRET = "dd10400103324995b07c030386e886e7f1"
        const val INTERMEDIATE = 0xEEEEEEEE.toInt()
        const val REQ_PQ_MULTI = 0xBE7E8EF1.toInt()
        const val RES_PQ = 0x05162463
        val random = SecureRandom()

        fun readFully(input: InputStream, count: Int): ByteArray {
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(out, offset, count - offset)
                if (read < 0) throw java.io.EOFException("connection closed")
                offset += read
            }
            return out
        }

        fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

        fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

        fun hex(value: String): ByteArray =
            ByteArray(value.length / 2) { index -> value.substring(index * 2, index * 2 + 2).toInt(16).toByte() }

        fun leInt(value: Int): ByteArray =
            byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte(), (value shr 24).toByte())

        fun leLong(value: Long): ByteArray = ByteArray(8) { index -> (value shr (8 * index)).toByte() }

        fun putIntLE(target: ByteArray, offset: Int, value: Int) {
            target[offset] = value.toByte()
            target[offset + 1] = (value shr 8).toByte()
            target[offset + 2] = (value shr 16).toByte()
            target[offset + 3] = (value shr 24).toByte()
        }

        fun readIntLE(source: ByteArray, offset: Int): Int =
            (source[offset].toInt() and 0xFF) or
                ((source[offset + 1].toInt() and 0xFF) shl 8) or
                ((source[offset + 2].toInt() and 0xFF) shl 16) or
                ((source[offset + 3].toInt() and 0xFF) shl 24)
    }
}
