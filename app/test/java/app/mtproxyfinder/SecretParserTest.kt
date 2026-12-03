package app.mtproxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretParserTest {

    @Test
    fun classifiesSecretsTheWayTelegramDoes() {
        assertTrue(SecretParser.parse(DD_SECRET) is Secret.Secure)
        assertTrue(SecretParser.parse(SIMPLE_BASE64) is Secret.Simple)
        // A 16-byte hex secret that merely starts with dd is still a simple proxy.
        assertTrue(SecretParser.parse("dd10400103324995b07c030386e886e7") is Secret.Simple)

        val fakeTls = SecretParser.parse(FAKE_TLS_SECRET) as Secret.FakeTls
        assertEquals("google.com", fakeTls.domain)
        assertEquals(16, fakeTls.key.size)
    }

    @Test
    fun rejectsSecretsTelegramWouldReject() {
        // ee requires the domain suffix: 17 decoded bytes are not a valid FakeTLS secret.
        assertNull(SecretParser.parse("ee6f8a9f0c42b7ab3b1e2a9ff0fbfe70a1"))
        assertNull(SecretParser.parse("short"))
        assertNull(SecretParser.parse(""))
        assertNull(SecretParser.parse("not a secret!!"))
    }

    @Test
    fun decodesHexAndBase64Url() {
        assertEquals(17, SecretParser.decode(DD_SECRET)!!.size)
        assertEquals(16, SecretParser.decode(SIMPLE_BASE64)!!.size)
        assertEquals(16, SecretParser.decode("7HQighJPBNMYVRNB6tdkVw==")!!.size)
    }

    private companion object {
        const val DD_SECRET = "dd10400103324995b07c030386e886e7f1"
        const val SIMPLE_BASE64 = "7HQighJPBNMYVRNB6tdkVw"
        const val FAKE_TLS_SECRET =
            "ee6f8a9f0c42b7ab3b1e2a9ff0fbfe70a1676f6f676c652e636f6d"
    }
}
