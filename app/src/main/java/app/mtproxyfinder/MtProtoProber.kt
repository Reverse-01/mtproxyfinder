package app.mtproxyfinder

import android.annotation.SuppressLint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class ProbeResult(
    val ok: Boolean,
    val latencyMs: Int? = null,
    val transport: String? = null,
    val error: String? = null,
    /** Successful handshakes in this measurement. */
    val okSamples: Int = 0,
    /** Attempts made in this measurement. */
    val attempts: Int = 0,
)

/**
 * Proves that a proxy really serves MTProto instead of merely accepting TCP.
 *
 * The probe performs the obfuscated2 handshake with the proxy secret, sends an
 * unencrypted `req_pq_multi` MTProto request and requires a well-formed `resPQ`
 * carrying the same nonce back. That reply can only come from a Telegram
 * datacenter through a proxy that accepted our secret. FakeTLS (`ee`) secrets
 * additionally require a valid HMAC in the proxy's fake TLS ServerHello.
 */
class MtProtoProber(
    private val timeoutMs: Int = 6_000,
    private val dcId: Int = 2,
    private val concurrency: Int = 20,
    private val attempts: Int = 2,
) {
    data class Update(
        val tested: Int,
        val total: Int,
        val verified: Proxy?,
        val error: String? = null,
    )

    fun verifyAll(proxies: List<Proxy>): Flow<Update> = channelFlow {
        val gate = Semaphore(concurrency)
        val done = AtomicInteger(0)
        coroutineScope {
            proxies.forEach { proxy ->
                launch(Dispatchers.IO) {
                    gate.withPermit {
                        val result = measure(proxy)
                        send(
                            Update(
                                tested = done.incrementAndGet(),
                                total = proxies.size,
                                verified = if (result.ok) {
                                    proxy.copy(
                                        latencyMs = result.latencyMs,
                                        transport = result.transport,
                                        probeOkSamples = result.okSamples,
                                        probeAttempts = result.attempts,
                                        measuredAt = System.currentTimeMillis(),
                                    )
                                } else {
                                    null
                                },
                                error = result.error,
                            ),
                        )
                    }
                }
            }
        }
    }

    /**
     * Measures a proxy's quality: one handshake decides whether it works, and a
     * second successful handshake (when it answers) makes the latency a median of
     * two runs and records how stable the proxy is. A failed first attempt is not
     * retried, so dead endpoints do not double the scan time.
     */
    fun measure(proxy: Proxy): ProbeResult {
        val first = probe(proxy)
        if (!first.ok || first.latencyMs == null) {
            return first.copy(okSamples = 0, attempts = 1)
        }
        val latencies = mutableListOf(first.latencyMs)
        var lastError: String? = null
        var attemptsMade = 1
        while (attemptsMade < attempts.coerceAtLeast(1)) {
            attemptsMade++
            val next = probe(proxy)
            if (next.ok && next.latencyMs != null) {
                latencies += next.latencyMs
            } else {
                lastError = next.error
            }
        }
        return ProbeResult(
            ok = true,
            latencyMs = medianOf(latencies),
            transport = first.transport,
            error = lastError,
            okSamples = latencies.size,
            attempts = attemptsMade,
        )
    }

    internal fun medianOf(values: List<Int>): Int {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
    }

    fun probe(proxy: Proxy): ProbeResult {
        val secret = SecretParser.parse(proxy.secret)
            ?: return ProbeResult(false, error = "invalid secret")

        // Telegram pairs each secret type with a transport tag: plain secrets use
        // intermediate framing, while dd/ee (secure) secrets require padded framing.
        // Using the secure tag for a plain secret gets the connection dropped by
        // proxies that only run in classic mode.
        val tag = when (secret) {
            is Secret.Simple -> INTERMEDIATE
            else -> PADDED_INTERMEDIATE
        }

        val socket = Socket()
        return try {
            socket.soTimeout = timeoutMs
            val started = System.nanoTime()
            socket.connect(InetSocketAddress(proxy.server, proxy.port), timeoutMs)
            socket.soTimeout = timeoutMs

            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            var reader: (Int) -> ByteArray = { count -> readFully(input, count) }
            var writer: (ByteArray) -> Unit = { data ->
                output.write(data)
                output.flush()
            }

            if (secret is Secret.FakeTls) {
                val hello = FakeTls.clientHello(secret.key, secret.domain)
                writer(hello.wire)
                FakeTls.verifyServerHello(reader, secret.key, hello)
                val records = TlsRecordReader(reader)
                reader = records::readExactly
                writer = { data ->
                    output.write(FakeTls.wrapApplicationData(data))
                    output.flush()
                }
            }

            val handshake = obfuscatedHandshake(secret.key, tag)
            writer(handshake.wire)

            val nonce = randomBytes(16)
            val envelope = reqPqMultiEnvelope(nonce)
            val frame = if (tag == PADDED_INTERMEDIATE) paddedFrame(envelope) else plainFrame(envelope)
            writer(handshake.encrypt.process(frame))

            readReply(handshake.decrypt, reader, nonce)
                ?: return ProbeResult(false, error = "no resPQ reply", transport = secret.transport)

            val elapsed = ((System.nanoTime() - started) / 1_000_000L).toInt().coerceAtLeast(1)
            ProbeResult(
                ok = true,
                latencyMs = elapsed,
                transport = secret.transport,
            )
        } catch (e: Exception) {
            ProbeResult(false, error = e.message ?: e.javaClass.simpleName, transport = secret.transport)
        } finally {
            runCatching { socket.close() }
        }
    }

    // ---------------------------------------------------------------- transport

    private class Handshake(
        val wire: ByteArray,
        val encrypt: AesCtr,
        val decrypt: AesCtr,
    )

    private fun obfuscatedHandshake(secret: ByteArray, tag: Int): Handshake {
        val init = ByteArray(64)
        while (true) {
            random.nextBytes(init)
            val firstWord = readIntLE(init, 0)
            val secondWord = readIntLE(init, 4)
            if (init[0] == 0xEF.toByte()) continue
            if (firstWord in FORBIDDEN_FIRST_WORDS) continue
            if (secondWord == 0) continue
            break
        }

        putIntLE(init, 56, tag)
        init[60] = dcId.toByte()
        init[61] = 0
        init[62] = 0
        init[63] = 0

        val reversed = init.reversedArray()
        val encrypt = AesCtr(
            key = sha256(init.copyOfRange(8, 40) + secret),
            iv = init.copyOfRange(40, 56),
        )
        val decrypt = AesCtr(
            key = sha256(reversed.copyOfRange(8, 40) + secret),
            iv = reversed.copyOfRange(40, 56),
        )

        val encrypted = encrypt.process(init)
        val wire = init.copyOfRange(0, 56) + encrypted.copyOfRange(56, 64)
        return Handshake(wire, encrypt, decrypt)
    }

    private fun reqPqMultiEnvelope(nonce: ByteArray): ByteArray {
        val body = leInt(REQ_PQ_MULTI) + nonce
        val messageId = (System.currentTimeMillis() / 1000L shl 32) and -4L
        val out = ByteArrayOutputStream()
        out.write(ByteArray(8))
        out.write(leLong(messageId))
        out.write(leInt(body.size))
        out.write(body)
        return out.toByteArray()
    }

    private fun paddedFrame(payload: ByteArray): ByteArray {
        // Padded-intermediate frames must stay 4-byte aligned; Telegram strips the
        // padding using the inner message length.
        val paddingLength = (4 - payload.size % 4) % 4
        val out = ByteArray(4 + payload.size + paddingLength)
        putIntLE(out, 0, payload.size + paddingLength)
        System.arraycopy(payload, 0, out, 4, payload.size)
        if (paddingLength > 0) {
            val padding = randomBytes(paddingLength)
            System.arraycopy(padding, 0, out, 4 + payload.size, paddingLength)
        }
        return out
    }

    private fun plainFrame(payload: ByteArray): ByteArray {
        val out = ByteArray(4 + payload.size)
        putIntLE(out, 0, payload.size)
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    private fun readReply(decrypt: AesCtr, reader: (Int) -> ByteArray, nonce: ByteArray): ByteArray? {
        var frames = 0
        while (frames < 4) {
            frames++
            val length = readIntLE(decrypt.process(reader(4)), 0)
            if (length and 0x80000000.toInt() != 0) {
                // quick-ack: high bit marks an ack frame with no MTProto body
                val ackLength = length and 0x7FFFFFFF
                if (ackLength in 1..MAX_FRAME) decrypt.process(reader(ackLength))
                continue
            }
            if (length <= 0 || length > MAX_FRAME) {
                throw IOException("bad reply frame length $length")
            }
            val frame = decrypt.process(reader(length))
            if (isResPq(frame, nonce)) return frame
            throw IOException("unexpected reply: " + frame.take(32).joinToString("") { "%02x".format(it) })
        }
        return null
    }

    private fun isResPq(frame: ByteArray, nonce: ByteArray): Boolean {
        if (frame.size < 40) return false
        if (readLongLE(frame, 0) != 0L) return false
        val messageLength = readIntLE(frame, 16)
        if (messageLength < 36 || 20 + messageLength > frame.size) return false
        if (readIntLE(frame, 20) != RES_PQ) return false
        for (i in 0 until 16) {
            if (frame[24 + i] != nonce[i]) return false
        }
        return true
    }

    // ------------------------------------------------------------------- fakeTLS

    private object FakeTls {
        private const val DIGEST_POS = 11
        private const val DIGEST_LEN = 32
        private const val SESSION_ID_LEN_POS = DIGEST_POS + DIGEST_LEN
        private const val CLIENT_HELLO_LEN = 517
        private const val MAX_TLS_RECORD = 16_384 + 512

        class ClientHello(val wire: ByteArray, val digest: ByteArray)

        fun clientHello(secret: ByteArray, domain: String?): ClientHello {
            val sessionId = randomBytes(32)
            val sni = encodeDomain(domain)

            val extensions = ByteArrayOutputStream()
            extensions.write(hex("4a4a0000"))
            val sniList = 1 + 2 + sni.size
            extensions.write(byteArrayOf(0x00, 0x00))
            extensions.write(shortBe(2 + sniList))
            extensions.write(shortBe(sniList))
            extensions.write(0x00)
            extensions.write(shortBe(sni.size))
            extensions.write(sni)
            extensions.write(hex("00170000"))
            extensions.write(hex("ff01000100"))
            extensions.write(hex("000a000a0008baba001d00170018"))
            extensions.write(hex("000b00020100"))
            extensions.write(hex("00230000"))
            extensions.write(hex("0010000e000c02683208687474702f312e31"))
            extensions.write(hex("000500050100000000"))
            extensions.write(hex("000d0012001004030804040105030805050108060601"))
            extensions.write(hex("00120000"))
            extensions.write(hex("0033002b0029baba000100001d0020"))
            extensions.write(x25519PublicKey())
            extensions.write(hex("002d00020101"))
            extensions.write(hex("002b000b0a9a9a0304030303020301"))
            extensions.write(hex("001b0003020002"))
            extensions.write(hex("1a1a000100"))

            val fixedSize = 2 + 32 + 1 + 32 + 2 + 32 + 1 + 1 + 2
            val paddingExtensionHeader = 4
            val paddingLength = (CLIENT_HELLO_LEN - 5 - 4 - fixedSize) - extensions.size() - paddingExtensionHeader
            require(paddingLength >= 0) { "ClientHello overflow" }
            extensions.write(byteArrayOf(0x00, 0x15))
            extensions.write(shortBe(paddingLength))
            if (paddingLength > 0) extensions.write(ByteArray(paddingLength))

            val extensionBytes = extensions.toByteArray()
            require(extensionBytes.size <= 403) { "extensions too long" }
            val bodyLength = fixedSize + extensionBytes.size
            require(bodyLength == 508) { "unexpected ClientHello body length $bodyLength" }

            val hello = ByteArrayOutputStream()
            hello.write(byteArrayOf(0x16, 0x03, 0x01, 0x02, 0x00))
            hello.write(byteArrayOf(0x01, 0x00, 0x01, 0xFC.toByte()))
            hello.write(byteArrayOf(0x03, 0x03))
            hello.write(ByteArray(DIGEST_LEN))
            hello.write(0x20)
            hello.write(sessionId)
            hello.write(shortBe(32))
            hello.write(hex("fafa130113021303c02bc02fc02cc030cca9cca8c013c014009c009d002f0035"))
            hello.write(byteArrayOf(0x01, 0x00))
            hello.write(shortBe(extensionBytes.size))
            hello.write(extensionBytes)

            val wire = hello.toByteArray()
            require(wire.size == CLIENT_HELLO_LEN) { "ClientHello is ${wire.size} bytes" }

            val digest = hmacSha256(secret, wire)
            val timestamp = leInt((System.currentTimeMillis() / 1000L).toInt())
            for (i in 0 until 4) {
                digest[28 + i] = (digest[28 + i].toInt() xor timestamp[i].toInt()).toByte()
            }
            System.arraycopy(digest, 0, wire, DIGEST_POS, DIGEST_LEN)
            return ClientHello(wire, digest)
        }

        fun verifyServerHello(reader: (Int) -> ByteArray, secret: ByteArray, hello: ClientHello) {
            val chunks = ByteArrayOutputStream()
            var sawHandshake = false
            var sawChangeCipher = false

            for (index in 0 until 8) {
                val header = reader(5)
                if (index == 0 && !(header[0] == 0x16.toByte() &&
                        header[1] == 0x03.toByte() && header[2] == 0x03.toByte())
                ) {
                    throw IOException("not a FakeTLS ServerHello")
                }
                val type = header[0].toInt() and 0xFF
                if (type == 0x15) throw IOException("TLS alert (secret rejected)")
                val length = ((header[3].toInt() and 0xFF) shl 8) or (header[4].toInt() and 0xFF)
                if (length > MAX_TLS_RECORD) throw IOException("bad TLS record length")
                val body = reader(length)
                chunks.write(header)
                chunks.write(body)
                when (type) {
                    0x16 -> sawHandshake = true
                    0x14 -> sawChangeCipher = true
                    0x17 -> return verify(secret, hello, chunks.toByteArray(), sawHandshake, sawChangeCipher)
                }
            }
            throw IOException("incomplete FakeTLS handshake")
        }

        private fun verify(
            secret: ByteArray,
            hello: ClientHello,
            reply: ByteArray,
            sawHandshake: Boolean,
            sawChangeCipher: Boolean,
        ) {
            if (!sawHandshake || !sawChangeCipher) throw IOException("incomplete FakeTLS handshake")
            if (reply.size < SESSION_ID_LEN_POS + 32) throw IOException("short ServerHello")

            val serverDigest = reply.copyOfRange(DIGEST_POS, DIGEST_POS + DIGEST_LEN)
            val zeroed = reply.copyOf()
            zeroed.fill(0, DIGEST_POS, DIGEST_POS + DIGEST_LEN)
            val expected = hmacSha256(secret, hello.digest + zeroed)
            if (!MessageDigest.isEqual(serverDigest, expected)) {
                throw IOException("FakeTLS HMAC mismatch (wrong secret)")
            }
        }

        fun wrapApplicationData(payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            var offset = 0
            while (offset < payload.size) {
                val chunk = minOf(16_384, payload.size - offset)
                out.write(byteArrayOf(0x17, 0x03, 0x03))
                out.write(shortBe(chunk))
                out.write(payload, offset, chunk)
                offset += chunk
            }
            return out.toByteArray()
        }

        private fun encodeDomain(domain: String?): ByteArray {
            val candidate = domain?.takeIf { it.isNotBlank() } ?: "www.google.com"
            val bytes = candidate.toByteArray(Charsets.US_ASCII)
            return if (bytes.size in 1..180) bytes else "www.google.com".toByteArray(Charsets.US_ASCII)
        }

        private fun x25519PublicKey(): ByteArray {
            val prime = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
            val randomValue = BigInteger(1, randomBytes(32)).mod(prime)
            val point = randomValue.multiply(randomValue).mod(prime)
            val littleEndian = point.toByteArray().reversedArray()
            val out = ByteArray(32)
            System.arraycopy(littleEndian, 0, out, 0, minOf(32, littleEndian.size))
            return out
        }
    }

    private class TlsRecordReader(private val source: (Int) -> ByteArray) {
        private val buffer = ByteArrayOutputStream()

        fun readExactly(count: Int): ByteArray {
            while (buffer.size() < count) {
                val header = source(5)
                val type = header[0].toInt() and 0xFF
                if (type == 0x15) throw IOException("TLS alert")
                if (type != 0x17 && type != 0x14) {
                    throw IOException("unexpected TLS record 0x" + type.toString(16))
                }
                val length = ((header[3].toInt() and 0xFF) shl 8) or (header[4].toInt() and 0xFF)
                if (length > 16_896) throw IOException("bad TLS record length")
                val body = source(length)
                if (type == 0x17) buffer.write(body)
            }
            val all = buffer.toByteArray()
            val result = all.copyOfRange(0, count)
            buffer.reset()
            if (count < all.size) buffer.write(all, count, all.size - count)
            return result
        }
    }

    // -------------------------------------------------------------------- crypto

    // MTProto's IGE is built from raw single-block AES operations, so ECB here is
    // the protocol primitive rather than a data-at-rest mode: there is no padding
    // and no repetition of a message under a reused (key, iv) pair that ECB's
    // weakness would need. Lint's pattern check cannot tell the two uses apart.
    @SuppressLint("GetInstance")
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
        const val REQ_PQ_MULTI = 0xBE7E8EF1.toInt()
        const val RES_PQ = 0x05162463
        const val INTERMEDIATE = 0xEEEEEEEE.toInt()
        const val PADDED_INTERMEDIATE = 0xDDDDDDDD.toInt()
        const val MAX_FRAME = 1 shl 20

        val FORBIDDEN_FIRST_WORDS = setOf(
            0x44414548, // HEAD
            0x54534F50, // POST
            0x20544547, // GET
            0x4954504F, // OPTI
            0x02010316, // TLS record
            0xDDDDDDDD.toInt(),
            0xEEEEEEEE.toInt(),
        )

        val random = SecureRandom()

        fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

        fun sha256(data: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(data)

        fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        fun hex(value: String): ByteArray = ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

        fun leInt(value: Int): ByteArray = byteArrayOf(
            value.toByte(),
            (value shr 8).toByte(),
            (value shr 16).toByte(),
            (value shr 24).toByte(),
        )

        fun leLong(value: Long): ByteArray = ByteArray(8) { index ->
            (value shr (8 * index)).toByte()
        }

        fun shortBe(value: Int): ByteArray = byteArrayOf(
            (value shr 8).toByte(),
            value.toByte(),
        )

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

        fun readLongLE(source: ByteArray, offset: Int): Long {
            var value = 0L
            for (index in 7 downTo 0) {
                value = (value shl 8) or (source[offset + index].toLong() and 0xFF)
            }
            return value
        }

        fun readFully(input: InputStream, count: Int): ByteArray {
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(out, offset, count - offset)
                if (read < 0) throw IOException("connection closed")
                offset += read
            }
            return out
        }
    }
}
