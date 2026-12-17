package loop.tracker.github

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.spec.InvalidKeySpecException
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPrivateKeySpec
import java.util.Base64
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * op-07: the private key of a GitHub App, which signs the short JSON web token Loop sends to get an installation token.
 * [toString] never shows the key.
 */
class GitHubAppKey private constructor(
    private val key: RSAPrivateKey,
) {
    /**
     * The JSON web token GitHub asks for, signed with RS256 for the App of [clientId] at [now]: issued a minute before
     * [now], for clocks that drift, and valid 9 minutes after it, under GitHub's limit of 10.
     */
    fun jwt(
        clientId: String,
        now: Instant,
    ): String {
        val header = base64Url("""{"alg":"RS256","typ":"JWT"}""".toByteArray(Charsets.UTF_8))
        val issued = (now - DRIFT).epochSeconds
        val expires = (now + LIFETIME).epochSeconds
        val payload = base64Url("""{"iat":$issued,"exp":$expires,"iss":"$clientId"}""".toByteArray(Charsets.UTF_8))
        val signed = "$header.$payload"
        val signature =
            Signature.getInstance("SHA256withRSA").run {
                initSign(key)
                update(signed.toByteArray(Charsets.US_ASCII))
                sign()
            }
        return "$signed.${base64Url(signature)}"
    }

    /** Two keys are equal when they are the same key, so a reload that changes it is seen. */
    override fun equals(other: Any?): Boolean = other is GitHubAppKey && other.key.encoded.contentEquals(key.encoded)

    override fun hashCode(): Int = key.encoded.contentHashCode()

    /** op-14: the SHA-256 of the key's encoded bytes, in hex, what tells two keys apart where a 32 bit hash could not. */
    internal val digest: String by lazy {
        MessageDigest
            .getInstance("SHA-256")
            .digest(key.encoded)
            .joinToString("") { "%02x".format(it) }
    }

    override fun toString(): String = "GitHubAppKey(RSA)"

    companion object {
        private val DRIFT = 60.seconds
        private val LIFETIME = 9.minutes

        /**
         * The key in [text]: the PEM file GitHub gives (PKCS#1, `BEGIN RSA PRIVATE KEY`), a PKCS#8 PEM, or either one's
         * base64 body alone, line breaks and spaces anywhere. Null when [text] holds no RSA private key; the reason is
         * never shown, as it could quote the key.
         */
        fun parse(text: String): GitHubAppKey? {
            val body =
                text
                    .lineSequence()
                    .map { it.trim() }
                    .filter { !it.startsWith("-----") }
                    .joinToString("")
                    .filter { !it.isWhitespace() }
            if (body.isEmpty()) return null
            val der =
                try {
                    Base64.getDecoder().decode(body)
                } catch (e: IllegalArgumentException) {
                    return null
                }
            val factory = KeyFactory.getInstance("RSA")
            val key =
                try {
                    factory.generatePrivate(PKCS8EncodedKeySpec(der))
                } catch (e: InvalidKeySpecException) {
                    try {
                        factory.generatePrivate(PKCS8EncodedKeySpec(pkcs8Of(der)))
                    } catch (e: GeneralSecurityException) {
                        return null
                    }
                }
            return (key as? RSAPrivateKey)?.let(::GitHubAppKey)
        }

        /**
         * Loop-493: the key a load with deferred secrets reads `app_private_key` as, while the real key stays unread.
         * Loop drops the settings that hold it, so it never signs a token. It is built from fixed numbers, as making a
         * real key would slow every command that loads `WORKFLOW.md` without its secrets.
         */
        internal val DEFERRED: GitHubAppKey by lazy {
            val spec = RSAPrivateKeySpec(BigInteger.ONE.shiftLeft(DEFERRED_BITS - 1).add(BigInteger.ONE), BigInteger.valueOf(3))
            GitHubAppKey(KeyFactory.getInstance("RSA").generatePrivate(spec) as RSAPrivateKey)
        }

        private const val DEFERRED_BITS = 2048

        /**
         * The one line form of [text] a keychain item holds: the base64 body of its PEM, with no header and no line
         * break. Null when [text] holds no RSA private key.
         */
        fun oneLine(text: String): String? {
            parse(text) ?: return null
            return text
                .lineSequence()
                .map { it.trim() }
                .filter { !it.startsWith("-----") }
                .joinToString("")
                .filter { !it.isWhitespace() }
        }

        /**
         * The PKCS#8 `PrivateKeyInfo` of the PKCS#1 `RSAPrivateKey` [pkcs1]: version 0, the rsaEncryption algorithm
         * with no parameters, and [pkcs1] as its octet string. The JDK reads only PKCS#8.
         */
        private fun pkcs8Of(pkcs1: ByteArray): ByteArray {
            val version = byteArrayOf(0x02, 0x01, 0x00)
            val algorithm =
                byteArrayOf(
                    0x30,
                    0x0d,
                    0x06,
                    0x09,
                    0x2a,
                    0x86.toByte(),
                    0x48,
                    0x86.toByte(),
                    0xf7.toByte(),
                    0x0d,
                    0x01,
                    0x01,
                    0x01,
                    0x05,
                    0x00,
                )
            val octets = derOf(0x04, pkcs1)
            return derOf(0x30, version + algorithm + octets)
        }

        /** One DER element: [tag], the length of [content] in DER's form, then [content]. */
        private fun derOf(
            tag: Int,
            content: ByteArray,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val length = content.size
            if (length < 0x80) {
                out.write(length)
            } else {
                val bytes = generateSequence(length) { (it shr 8).takeIf { rest -> rest > 0 } }.map { it and 0xff }.toList().reversed()
                out.write(0x80 or bytes.size)
                bytes.forEach(out::write)
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
