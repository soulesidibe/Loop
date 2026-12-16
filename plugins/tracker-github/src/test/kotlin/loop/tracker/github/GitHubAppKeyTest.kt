package loop.tracker.github

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class GitHubAppKeyTest {
    private val pair: KeyPair = TestAppKeys.pair

    @Test
    fun `op-07 the PKCS#1 PEM GitHub gives is read`() {
        assertNotNull(GitHubAppKey.parse(TestAppKeys.pkcs1Pem))
    }

    @Test
    fun `op-07 a PKCS#8 PEM, a body alone and a body on one line are read as the same key`() {
        val fromPkcs1 = GitHubAppKey.parse(TestAppKeys.pkcs1Pem)
        assertEquals(fromPkcs1, GitHubAppKey.parse(TestAppKeys.pkcs8Pem))
        assertEquals(
            fromPkcs1,
            GitHubAppKey.parse(
                TestAppKeys.pkcs1Pem
                    .lines()
                    .filter { !it.startsWith("-----") }
                    .joinToString("\n"),
            ),
        )
        assertEquals(fromPkcs1, GitHubAppKey.parse(GitHubAppKey.oneLine(TestAppKeys.pkcs1Pem)!!))
    }

    @Test
    fun `op-07 the one line form has no header and no line break`() {
        val line = assertNotNull(GitHubAppKey.oneLine(TestAppKeys.pkcs1Pem))
        assertFalse(line.contains("-----"))
        assertFalse(line.any { it.isWhitespace() })
    }

    @Test
    fun `op-07 text that is not an RSA private key is refused`() {
        assertNull(GitHubAppKey.parse(""))
        assertNull(GitHubAppKey.parse("not base64 at all !"))
        assertNull(GitHubAppKey.parse(Base64.getEncoder().encodeToString("hello".toByteArray())))
        assertNull(GitHubAppKey.parse(Base64.getEncoder().encodeToString(pair.public.encoded)))
        assertNull(GitHubAppKey.oneLine("ghp_0123456789"))
    }

    @Test
    fun `op-07 the token is RS256, issued a minute early, valid 9 minutes, and verifies with the public key`() {
        val key = assertNotNull(GitHubAppKey.parse(TestAppKeys.pkcs1Pem))
        val now = Instant.fromEpochSeconds(1_800_000_000)

        val jwt = key.jwt("Iv23liExample", now)

        val (header, payload, signature) = jwt.split(".")
        val decoder = Base64.getUrlDecoder()
        assertEquals("""{"alg":"RS256","typ":"JWT"}""", String(decoder.decode(header)))
        val claims = Json.parseToJsonElement(String(decoder.decode(payload))).jsonObject
        assertEquals(1_800_000_000 - 60, claims.getValue("iat").jsonPrimitive.long)
        assertEquals(1_800_000_000 + 540, claims.getValue("exp").jsonPrimitive.long)
        assertEquals("Iv23liExample", claims.getValue("iss").jsonPrimitive.content)
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(pair.public)
        verifier.update("$header.$payload".toByteArray(Charsets.US_ASCII))
        assertTrue(verifier.verify(decoder.decode(signature)))
    }

    @Test
    fun `op-07 the key never shows in its text`() {
        val key = assertNotNull(GitHubAppKey.parse(TestAppKeys.pkcs1Pem))
        assertEquals("GitHubAppKey(RSA)", key.toString())
    }
}

/** One RSA key pair for the op-07 tests, made once, in the forms GitHub and Loop use. */
object TestAppKeys {
    val pair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    /** The PKCS#8 encoding the JDK gives. */
    private val pkcs8: ByteArray = pair.private.encoded

    private val pkcs1: ByteArray = pkcs1Of(pkcs8)

    /** The PKCS#1 key inside the PKCS#8 [der]: the octet string after its version and algorithm. */
    private fun pkcs1Of(der: ByteArray): ByteArray {
        var at = headerLength(der, 0)
        at += 3
        at += 2 + der[at + 1]
        val octetHeader = headerLength(der, at)
        return der.copyOfRange(at + octetHeader, der.size)
    }

    val pkcs1Pem: String = pem("RSA PRIVATE KEY", pkcs1)

    val pkcs8Pem: String = pem("PRIVATE KEY", pkcs8)

    /** The PKCS#1 PEM of a second key pair, for a key that changed. */
    val otherPkcs1Pem: String =
        run {
            val other =
                KeyPairGenerator
                    .getInstance("RSA")
                    .apply { initialize(2048) }
                    .generateKeyPair()
                    .private.encoded
            pem("RSA PRIVATE KEY", pkcs1Of(other))
        }

    private fun headerLength(
        der: ByteArray,
        at: Int,
    ): Int {
        val first = der[at + 1].toInt() and 0xff
        return if (first < 0x80) 2 else 2 + (first and 0x7f)
    }

    private fun pem(
        label: String,
        der: ByteArray,
    ): String =
        "-----BEGIN $label-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) +
            "\n-----END $label-----\n"
}
