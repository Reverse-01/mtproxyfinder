package app.mtproxyfinder

import java.io.ByteArrayOutputStream

/**
 * A Telegram MTProto proxy secret.
 *
 * TDLib classifies secrets by their decoded length:
 *  - 16 bytes                 -> simple obfuscated2 proxy
 *  - 17 bytes starting 0xdd   -> padded-intermediate ("secure") proxy
 *  - 18+ bytes starting 0xee  -> FakeTLS proxy (key + camouflage domain)
 *
 * The secret can be hex or base64url encoded.
 */
sealed class Secret(
    val raw: String,
    val key: ByteArray,
    val domain: String?,
) {
    abstract val transport: String

    class Simple(raw: String, key: ByteArray) : Secret(raw, key, null) {
        override val transport: String = "obfuscated2"
    }

    class Secure(raw: String, key: ByteArray) : Secret(raw, key, null) {
        override val transport: String = "secure"
    }

    class FakeTls(raw: String, key: ByteArray, domain: String?) : Secret(raw, key, domain) {
        override val transport: String = "fakeTLS"
    }
}

object SecretParser {

    private const val BASE64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun parse(raw: String): Secret? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val decoded = decode(trimmed) ?: return null
        return when {
            decoded.size == 16 ->
                Secret.Simple(trimmed, decoded)
            decoded.size == 17 && decoded[0] == 0xDD.toByte() ->
                Secret.Secure(trimmed, decoded.copyOfRange(1, 17))
            decoded.size >= 18 && decoded[0] == 0xEE.toByte() -> {
                val domainBytes = decoded.copyOfRange(17, decoded.size)
                val domain = domainBytes.toString(Charsets.US_ASCII)
                    .trim()
                    .takeIf { it.isNotEmpty() && it.all { c -> c in '!'..'~' } }
                if (domainBytes.isNotEmpty() && domain == null) return null
                Secret.FakeTls(trimmed, decoded.copyOfRange(1, 17), domain)
            }
            else -> null
        }
    }

    /** Decodes a hex or base64url secret without pulling in Android-only APIs. */
    fun decode(text: String): ByteArray? {
        if (text.length >= 2 && text.length % 2 == 0 && text.all(::isHexDigit)) {
            return ByteArray(text.length / 2) { index ->
                text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }
        return decodeBase64(text)
    }

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun decodeBase64(text: String): ByteArray? {
        val normalized = text.trim()
            .replace('-', '+')
            .replace('_', '/')
            .trimEnd('=')
        if (normalized.isEmpty()) return null

        val out = ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in normalized) {
            val value = BASE64_ALPHABET.indexOf(c)
            if (value < 0) return null
            buffer = ((buffer shl 6) or value) and 0xFFFFFF
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
