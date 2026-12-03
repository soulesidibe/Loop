package loop.core.secrets

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * m5-13: a fake `security` stands in for `/usr/bin/security`, so these tests need no Keychain and run on Linux too. It
 * knows the items `loop-token` and `loop-empty`, answers any other with the exit code and message of a missing item,
 * and logs its arguments and its environment to files beside it. #196: it answers only a read of Loop's own keychain
 * file, an empty file here, named by its path as the last argument.
 */
class KeychainSecretsTest {
    @TempDir
    lateinit var root: Path

    private val value = "github_pat_m513KeychainValue0123456789"

    private val calls: Path by lazy { root.resolve("calls.log") }

    private val environments: Path by lazy { root.resolve("env.log") }

    private val file: Path by lazy { root.resolve("loop.keychain-db").createFile() }

    private fun fakeSecurity(): Path {
        val script = root.resolve("security")
        script.writeText(
            """
            |#!/bin/sh
            |echo "$*" >> "$calls"
            |env >> "$environments"
            |[ "${'$'}1" = find-generic-password ] && [ "${'$'}2" = -s ] && [ "${'$'}4" = -w ] && [ "${'$'}5" = "$file" ] && [ ${'$'}# = 5 ] || exit 2
            |case "${'$'}3" in
            |  loop-token) printf '%s\n' "$value" ;;
            |  loop-empty) printf '\n' ;;
            |  loop-crlf) printf '%s\r\n' "$value" ;;
            |  loop-hang) sleep 30 ;;
            |  loop-refused) echo "security: SecKeychainItemCopyContent: User interaction is not allowed." >&2; exit 36 ;;
            |  *) echo "security: SecKeychainSearchCopyNext: The specified item could not be found in the keychain." >&2; exit 44 ;;
            |esac
            |
            """.trimMargin(),
        )
        script.setPosixFilePermissions(permissions("rwx------"))
        return script
    }

    private fun keychain(timeoutSeconds: Long = 30): KeychainSecrets =
        KeychainSecrets(security = fakeSecurity(), env = mapOf("HOME" to root.toString()), file = file, timeoutSeconds = timeoutSeconds)

    @Test
    fun `a reference resolves to the value of the item, read with the service as the only variable argument`() {
        val read = keychain().read("loop-token")

        assertEquals(value, read.getOrNull())
        // #196: the keychain file is fixed for the reader's life, so the service stays the only argument that varies.
        assertEquals(listOf("find-generic-password -s loop-token -w $file"), calls.readText().lines().filter { it.isNotBlank() })
    }

    @Test
    fun `security receives Loop's keychain file at its default path under HOME as its last argument`() {
        val home = root.resolve("home")
        val default =
            home
                .resolve("Library/Keychains")
                .createDirectories()
                .resolve("loop.keychain-db")
                .createFile()

        KeychainSecrets(security = fakeSecurity(), env = mapOf("HOME" to home.toString())).read("loop-absent")

        val call = calls.readText().lines().single { it.isNotBlank() }
        assertEquals("find-generic-password -s loop-absent -w $default", call)
        assertEquals(default.toString(), call.split(" ").last())
    }

    @Test
    fun `a missing keychain file fails naming the path and no value, and runs no security`() {
        val missing = root.resolve("no-such.keychain-db")

        val error =
            KeychainSecrets(security = fakeSecurity(), env = mapOf("HOME" to root.toString()), file = missing)
                .read("loop-token")
                .exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals("the Keychain item loop-token could not be read, Loop's keychain file $missing does not exist", error.message)
        assertFalse(value in error.message.orEmpty())
        assertFalse(calls.exists(), "security ran")
    }

    @Test
    fun `the keychain file is loop keychain-db in the Keychains folder of HOME, unless LOOP_KEYCHAIN names another`() {
        assertEquals(
            root.resolve("Library/Keychains/loop.keychain-db"),
            KeychainSecrets.fileOf(mapOf("HOME" to root.toString())),
        )
        val named = root.resolve("x/../other.keychain-db").toString()
        assertEquals(
            root.resolve("other.keychain-db"),
            KeychainSecrets.fileOf(
                mapOf(
                    "HOME" to "/elsewhere",
                    KeychainSecrets.FILE_ENV to named,
                ),
            ),
        )
        assertEquals(
            root.resolve("Library/Keychains/loop.keychain-db"),
            KeychainSecrets.fileOf(mapOf("HOME" to root.toString(), KeychainSecrets.FILE_ENV to " ")),
        )
        assertEquals(
            Path.of(System.getProperty("user.home"), "Library", "Keychains", "loop.keychain-db").toAbsolutePath().normalize(),
            KeychainSecrets.fileOf(emptyMap()),
        )
    }

    @Test
    fun `a missing item fails naming the service and no value`() {
        val error = keychain().read("loop-absent").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals("the Keychain item loop-absent is not in the Keychain", error.message)
        assertEquals("loop-absent", error.service)
    }

    @Test
    fun `an empty value fails naming the service and no value`() {
        val error = keychain().read("loop-empty").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals("the Keychain item loop-empty is empty", error.message)
    }

    @Test
    fun `one trailing line ending is stripped, a carriage return and a newline too`() {
        assertEquals(value, keychain().read("loop-crlf").getOrNull())
    }

    // Like every test of the fake security, this one needs /bin/sh and sleep, so it runs on macOS and Linux only.
    @Test
    fun `a security that does not answer in time fails naming the service and the timeout, and returns in time`() {
        // The fake's sleep is a child of its shell and holds its output open, so only a read that does not block the
        // wait, and a stop of the whole process tree, return within the timeout.
        val started = System.nanoTime()

        val error = keychain(timeoutSeconds = 1).read("loop-hang").exceptionOrNull()

        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        assertIs<KeychainError>(error)
        assertEquals("the Keychain item loop-hang could not be read, security did not answer within 1 seconds", error.message)
        assertTrue(elapsed < Duration.ofSeconds(10), "the read took $elapsed")
    }

    @Test
    fun `a refused read fails naming the service and what security said`() {
        val error = keychain().read("loop-refused").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals(
            "the Keychain item loop-refused could not be read, security exited with 36: " +
                "security: SecKeychainItemCopyContent: User interaction is not allowed",
            error.message,
        )
    }

    @Test
    fun `a security that cannot start fails naming the service`() {
        val error = KeychainSecrets(security = root.resolve("no-such-security"), file = file).read("loop-token").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertTrue(error.message.orEmpty().startsWith("the Keychain item loop-token could not be read, "), error.message)
        assertFalse(value in error.message.orEmpty())
    }

    @Test
    fun `a security path that is not absolute is refused naming the service, never looked up on PATH`() {
        val error =
            KeychainSecrets(
                security = Path.of("security"),
                env = mapOf("PATH" to root.toString()),
            ).read("loop-token").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals("the Keychain item loop-token could not be read, security must be an absolute path, got \"security\"", error.message)
    }

    @Test
    fun `an interrupted read fails naming the service, stops security and keeps the interrupt flag`() {
        val keychain = keychain()
        var result: Result<String>? = null
        var interrupted = false
        val reader =
            Thread {
                result = keychain.read("loop-hang")
                interrupted = Thread.currentThread().isInterrupted
            }

        reader.start()
        Thread.sleep(500)
        reader.interrupt()
        reader.join(10_000)

        assertFalse(reader.isAlive, "the read did not return once interrupted")
        val error = result?.exceptionOrNull()
        assertIs<KeychainError>(error)
        assertEquals("the Keychain item loop-hang could not be read, the read was interrupted", error.message)
        assertTrue(interrupted, "the interrupt flag was cleared")
    }

    @Test
    fun `security runs with the minimal environment only, never the host's`() {
        KeychainSecrets(
            security = fakeSecurity(),
            env = mapOf("HOME" to root.toString(), "LOOP_PR_TOKEN" to "ghp_hostSecret0123456789", "PATH" to "/usr/bin:/bin"),
            file = file,
        ).read("loop-token")

        val seen = environments.readText()
        assertTrue("HOME=$root" in seen, seen)
        assertFalse("LOOP_PR_TOKEN" in seen, seen)
    }

    @Test
    fun `a value is read once per process and kept in memory, a failure is not kept`() {
        val keychain = keychain()

        keychain.read("loop-token")
        keychain.read("loop-token")
        keychain.read("loop-absent")
        keychain.read("loop-absent")

        assertEquals(3, calls.readText().lines().count { it.isNotBlank() })
    }

    @Test
    fun `a read that timed out is kept for a while, so a hung Keychain costs the timeout once, not on every read`() {
        var now = 0L
        val keychain =
            KeychainSecrets(
                security = fakeSecurity(),
                env = mapOf("HOME" to root.toString()),
                file = file,
                timeoutSeconds = 1,
                nanoTime = { now },
            )

        val first = keychain.read("loop-hang").exceptionOrNull()
        val again = keychain.read("loop-hang").exceptionOrNull()
        now += KeychainSecrets.TIMED_OUT_KEPT.toNanos() - 1
        val stillKept = keychain.read("loop-hang").exceptionOrNull()
        now += 1
        keychain.read("loop-hang")

        assertEquals("the Keychain item loop-hang could not be read, security did not answer within 1 seconds", first?.message)
        assertEquals(first?.message, again?.message)
        assertEquals(first?.message, stillKept?.message)
        assertEquals(2, calls.readText().lines().count { it.isNotBlank() })
    }

    @Test
    fun `only a whole keychain colon service value is a reference`() {
        assertEquals("loop-token", KeychainReference.serviceOf("keychain:loop-token"))
        assertEquals("loop-token", KeychainReference.serviceOf("  keychain:loop-token "))
        assertNull(KeychainReference.serviceOf("keychain:"))
        assertNull(KeychainReference.serviceOf("keychain: "))
        assertNull(KeychainReference.serviceOf("\$LOOP_PR_TOKEN"))
        assertNull(KeychainReference.serviceOf("ghp_literal"))
        assertNull(KeychainReference.serviceOf("keychain:two words"))
    }

    @Test
    fun `the values never show in their text`() {
        val values = KeychainValues(mapOf("loop-token" to value))

        assertEquals("KeychainValues(loop-token)", values.toString())
        assertEquals(mapOf("keychain:loop-token" to value), values.asSecrets())
    }
}
