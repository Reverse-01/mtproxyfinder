package app.mtproxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * Drives [MtProtoProber] against local servers that speak the proxy handshake,
 * so the checker's framing, AES-CTR stream, nonce echo and FakeTLS HMAC are all
 * verified without relying on public proxies staying online.
 */
class MtProtoProberTest {

    @Test
    fun verifiesPlainSecretWithIntermediateTag() {
        FakeProxyServer(hex(SIMPLE_SECRET), fakeTls = false).use { server ->
            val result = probe(Proxy("127.0.0.1", server.port, SIMPLE_SECRET, "test"))
            server.await()
            assertTrue(result.error ?: "probe failed", result.ok)
            assertEquals("obfuscated2", result.transport)
            assertEquals(INTERMEDIATE_TAG, server.tag.get())
        }
    }

    @Test
    fun verifiesSecureSecretWithPaddedTag() {
        FakeProxyServer(hex(SIMPLE_SECRET), fakeTls = false).use { server ->
            val result = probe(Proxy("127.0.0.1", server.port, "dd$SIMPLE_SECRET", "test"))
            server.await()
            assertTrue(result.error ?: "probe failed", result.ok)
            assertEquals("secure", result.transport)
            assertEquals(PADDED_TAG, server.tag.get())
        }
    }

    @Test
    fun verifiesFakeTlsOnlyWithAValidServerHello() {
        FakeProxyServer(hex(SIMPLE_SECRET), fakeTls = true).use { server ->
            val result = probe(Proxy("127.0.0.1", server.port, FAKE_TLS_SECRET, "test"))
            server.await()
            assertTrue(result.error ?: "probe failed", result.ok)
            assertEquals("fakeTLS", result.transport)
            assertNotNull(result.latencyMs)
        }
    }

    @Test
    fun rejectsFakeTlsServerWithAWrongHmac() {
        FakeProxyServer(hex(SIMPLE_SECRET), fakeTls = true, validTlsDigest = false).use { server ->
            val result = probe(Proxy("127.0.0.1", server.port, FAKE_TLS_SECRET, "test"))
            assertFalse(result.ok)
            assertTrue(result.error ?: "", result.error!!.contains("HMAC"))
        }
    }

    @Test
    fun measuresLatencyAndStabilityOverRepeatedAttempts() {
        FakeProxyServer(hex(SIMPLE_SECRET), fakeTls = false, connections = 2).use { server ->
            val result = MtProtoProber(timeoutMs = 3_000, attempts = 2)
                .measure(Proxy("127.0.0.1", server.port, SIMPLE_SECRET, "test"))
            server.await()

            assertTrue(result.error ?: "measure failed", result.ok)
            assertEquals(2, result.attempts)
            assertEquals(2, result.okSamples)
            assertNotNull(result.latencyMs)
            assertTrue("latency must be a measured positive value", (result.latencyMs ?: 0) > 0)
            assertEquals("obfuscated2", result.transport)
        }
    }

    @Test
    fun keepsAProxyThatAnsweredOnlyOneOfTwoAttempts() {
        FakeProxyServer(hex(SIMPLE_SECRET), fakeTls = false, connections = 1).use { server ->
            val result = MtProtoProber(timeoutMs = 1_500, attempts = 2)
                .measure(Proxy("127.0.0.1", server.port, SIMPLE_SECRET, "test"))
            server.await()

            assertTrue(result.error ?: "measure failed", result.ok)
            assertEquals("one success still verifies the proxy", 1, result.okSamples)
            assertEquals(2, result.attempts)
            assertNotNull(result.latencyMs)
        }
    }

    @Test
    fun rejectsAProxyThatDoesNotEchoOurNonce() {
        FakeProxyServer(hex(SIMPLE_SECRET), fakeTls = false, echoNonce = false).use { server ->
            val result = probe(Proxy("127.0.0.1", server.port, SIMPLE_SECRET, "test"))
            server.await()
            assertFalse(result.ok)
            assertTrue(result.error ?: "", result.error!!.contains("unexpected reply"))
        }
    }

    private fun probe(proxy: Proxy): ProbeResult =
        MtProtoProber(timeoutMs = 3_000).probe(proxy)

    private class FakeProxyServer(
        private val secret: ByteArray,
        private val fakeTls: Boolean,
        private val validTlsDigest: Boolean = true,
        private val echoNonce: Boolean = true,
        private val connections: Int = 1,
    ) : AutoCloseable {
        private val server = ServerSocket(0)
        private val failure = AtomicReference<Throwable?>(null)
        private val client = AtomicReference<Socket?>(null)
        val tag = AtomicInteger(-1)
        val port: Int get() = server.localPort

        private val worker = thread(isDaemon = true, name = "fake-mtproxy") {
            try {
                repeat(connections) {
                    server.accept().use { socket ->
                        client.set(socket)
                        socket.soTimeout = 5_000
                        if (fakeTls) handleFakeTls(socket) else handlePlain(socket)
                    }
                }
            } catch (error: Throwable) {
                failure.set(error)
            }
        }

        fun await() {
            worker.join(6_000)
            failure.get()?.let { throw AssertionError("fake proxy failed", it) }
        }

        override fun close() {
            runCatching { client.get()?.close() }
            runCatching { server.close() }
        }

        private fun handlePlain(socket: Socket) {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val wire = readFully(input, 64)
            val decryptor = AesCtr(
                key = sha256(wire.copyOfRange(8, 40) + secret),
                iv = wire.copyOfRange(40, 56),
            )
            // The first 56 bytes arrive in clear and the last 8 are encrypted with
            // this same forward stream; decrypting all 64 keeps the cipher aligned
            // and recovers the protocol tag.
            val decrypted = decryptor.process(wire)
            val protoTag = readIntLE(decrypted, 56)
            tag.set(protoTag)
            val encryptor = replyCipher(wire)

            val reply = resPq(nonceFrom(readFrame({ readFully(input, it) }, decryptor)))
            val padding = if (protoTag == PADDED_TAG) 2 else 0
            output.write(encryptor.process(frame(reply, padding)))
            output.flush()
        }

        private fun handleFakeTls(socket: Socket) {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            val hello = readFully(input, 517)
            assertEquals(0x16, hello[0].toInt() and 0xFF)
            val clientDigest = hello.copyOfRange(11, 43)
            val zeroedHello = hello.copyOf()
            zeroedHello.fill(0, 11, 43)
            val expectedClientDigest = hmac(secret, zeroedHello)
            for (index in 0 until 28) {
                assertEquals(expectedClientDigest[index], clientDigest[index])
            }
            val timestamp = readIntLE(clientDigest, 28) xor readIntLE(expectedClientDigest, 28)
            assertTrue(kotlin.math.abs(System.currentTimeMillis() / 1000L - timestamp) < 300)

            val sessionLength = hello[43].toInt() and 0xFF
            val sessionId = hello.copyOfRange(44, 44 + sessionLength)
            val serverHello = ByteArrayOutputStream().apply {
                write(byteArrayOf(0x03, 0x03))
                write(ByteArray(32))
                write(sessionLength)
                write(sessionId)
                write(byteArrayOf(0x13, 0x01, 0x00))
                write(byteArrayOf(0x00, 0x2e, 0x00, 0x33, 0x00, 0x24, 0x00, 0x1d, 0x00, 0x20))
                write(randomBytes(32))
                write(byteArrayOf(0x00, 0x2b, 0x00, 0x02, 0x03, 0x04))
            }.toByteArray()

            val fakeCertificate = randomBytes(1024)
            val packet = ByteArrayOutputStream().apply {
                write(byteArrayOf(0x16, 0x03, 0x03))
                write(shortBe(serverHello.size + 4))
                write(byteArrayOf(0x02))
                write(byteArrayOf(0, (serverHello.size shr 8).toByte(), serverHello.size.toByte()))
                write(serverHello)
                write(byteArrayOf(0x14, 0x03, 0x03, 0x00, 0x01, 0x01))
                write(byteArrayOf(0x17, 0x03, 0x03))
                write(shortBe(fakeCertificate.size))
                write(fakeCertificate)
            }.toByteArray()

            val digest = if (validTlsDigest) {
                hmac(secret, clientDigest + packet)
            } else {
                hmac(secret.reversedArray(), clientDigest + packet)
            }
            System.arraycopy(digest, 0, packet, 11, 32)
            output.write(packet)
            output.flush()

            val records = TlsApplicationData(input)
            val wire = records.read(64)
            val decryptor = AesCtr(
                key = sha256(wire.copyOfRange(8, 40) + secret),
                iv = wire.copyOfRange(40, 56),
            )
            val decrypted = decryptor.process(wire)
            val protoTag = readIntLE(decrypted, 56)
            tag.set(protoTag)
            assertEquals(PADDED_TAG, protoTag)

            val request = readFrame(records::read, decryptor)
            val reply = resPq(nonceFrom(request))
            val encryptor = replyCipher(wire)
            output.write(wrapTls(encryptor.process(frame(reply, 2))))
            output.flush()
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

        private fun nonceFrom(request: ByteArray): ByteArray {
            val messageLength = readIntLE(request, 16)
            assertTrue(messageLength >= 20)
            assertEquals(0, readIntLE(request, 20) xor 0xBE7E8EF1.toInt())
            val nonce = request.copyOfRange(24, 40)
            return if (echoNonce) nonce else nonce.reversedArray()
        }

        private fun replyCipher(wire: ByteArray): AesCtr {
            val reversed = wire.copyOfRange(8, 56).reversedArray()
            return AesCtr(
                key = sha256(reversed.copyOfRange(0, 32) + secret),
                iv = reversed.copyOfRange(32, 48),
            )
        }
    }

    private class TlsApplicationData(private val input: InputStream) {
        private val buffer = ByteArrayOutputStream()

        fun read(count: Int): ByteArray {
            while (buffer.size() < count) {
                val header = readFully(input, 5)
                val type = header[0].toInt() and 0xFF
                if (type == 0x15) throw IllegalStateException("TLS alert")
                val length = ((header[3].toInt() and 0xFF) shl 8) or (header[4].toInt() and 0xFF)
                val body = readFully(input, length)
                if (type == 0x17) buffer.write(body)
            }
            val all = buffer.toByteArray()
            val result = all.copyOfRange(0, count)
            buffer.reset()
            if (count < all.size) buffer.write(all, count, all.size - count)
            return result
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
        const val FAKE_TLS_SECRET = "ee0123456789abcdef0123456789abcdef676f6f676c652e636f6d"
        const val INTERMEDIATE_TAG = 0xEEEEEEEE.toInt()
        const val PADDED_TAG = 0xDDDDDDDD.toInt()
        const val RES_PQ = 0x05162463

        val random = SecureRandom()

        fun readFrame(read: (Int) -> ByteArray, decryptor: AesCtr): ByteArray {
            val length = readIntLE(decryptor.process(read(4)), 0)
            require(length in 1..65_536) { "bad frame length $length" }
            return decryptor.process(read(length))
        }

        fun wrapTls(payload: ByteArray): ByteArray =
            byteArrayOf(0x17, 0x03, 0x03, (payload.size shr 8).toByte(), payload.size.toByte()) + payload

        fun frame(message: ByteArray, padding: Int): ByteArray {
            val out = ByteArray(4 + message.size + padding)
            putIntLE(out, 0, message.size + padding)
            System.arraycopy(message, 0, out, 4, message.size)
            random.nextBytes(out.copyOfRange(4 + message.size, out.size))
            return out
        }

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

        fun hmac(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        fun hex(value: String): ByteArray =
            ByteArray(value.length / 2) { index -> value.substring(index * 2, index * 2 + 2).toInt(16).toByte() }

        fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

        fun leInt(value: Int): ByteArray =
            byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte(), (value shr 24).toByte())

        fun leLong(value: Long): ByteArray = ByteArray(8) { index -> (value shr (8 * index)).toByte() }

        fun shortBe(value: Int): ByteArray = byteArrayOf((value shr 8).toByte(), value.toByte())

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
