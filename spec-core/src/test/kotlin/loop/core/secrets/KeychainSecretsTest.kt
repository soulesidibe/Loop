package loop.core.secrets

import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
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
 * file, an empty file here, named by its path as the last argument. Loop-207: it unlocks that file with the empty password,
 * or exits with the code written in [unlockExit] the way real `security` does. [KeychainSecretsRealTest] runs the real one.
 */
class KeychainSecretsTest {
    @TempDir
    lateinit var root: Path

    private val value = "github_pat_m513KeychainValue0123456789"

    private val calls: Path by lazy { root.resolve("calls.log") }

    private val environments: Path by lazy { root.resolve("env.log") }

    private val file: Path by lazy { root.resolve("loop.keychain-db").createFile() }

    /** Loop-207: when it exists, the exit code the fake's `unlock-keychain` gives, with the message real `security` prints. */
    private val unlockExit: Path by lazy { root.resolve("unlock-exit") }

    /** Loop-207: what the fake's `security -i` got on its standard input. */
    private val stdin: Path by lazy { root.resolve("stdin.log") }

    /** Loop-207: when it exists, the exit code the fake's `security -i` gives, an add that failed. */
    private val addExit: Path by lazy { root.resolve("add-exit") }

    /** Loop-207: when it exists, what the fake's `dump-keychain` prints. */
    private val dump: Path by lazy { root.resolve("dump.txt") }

    /** The `security` calls that read an item, without the unlock that comes before each. */
    private fun reads(): List<String> = calls.readText().lines().filter { it.startsWith("find-generic-password") }

    private fun fakeSecurity(): Path {
        val script = root.resolve("security")
        script.writeText(
            """
            |#!/bin/sh
            |echo "$*" >> "$calls"
            |env >> "$environments"
            |if [ "${'$'}1" = unlock-keychain ]; then
            |  [ "${'$'}2" = -p ] && [ -z "${'$'}3" ] && [ ${'$'}# = 4 ] || exit 2
            |  [ -f "$unlockExit" ] || exit 0
            |  code=${'$'}(cat "$unlockExit")
            |  [ "${'$'}code" = hang ] && sleep 30
            |  case "${'$'}code" in
            |    49) echo "security: SecKeychainUnlock $file: The specified keychain is not a valid keychain file." >&2 ;;
            |    51) echo "security: SecKeychainUnlock $file: The user name or passphrase you entered is not correct." >&2 ;;
            |    *) echo "security: SecKeychainUnlock $file: Something else." >&2 ;;
            |  esac
            |  exit "${'$'}code"
            |fi
            |if [ "${'$'}1" = -i ]; then
            |  cat > "$stdin"
            |  [ -f "$addExit" ] || exit 0
            |  echo "security: SecKeychainItemCreateFromContent: something went wrong" >&2
            |  exit "${'$'}(cat "$addExit")"
            |fi
            |if [ "${'$'}1" = dump-keychain ]; then
            |  [ -f "$dump" ] && cat "$dump"
            |  exit 0
            |fi
            |[ "${'$'}1" = delete-generic-password ] && exit 44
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
        // Loop-207: the file is unlocked with the empty password first, so no read ever waits on a dialog.
        assertEquals(
            listOf("unlock-keychain -p  $file", "find-generic-password -s loop-token -w $file"),
            calls.readText().lines().filter { it.isNotBlank() },
        )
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

        val call = reads().single()
        assertEquals("unlock-keychain -p  $default", calls.readText().lines().first())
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
    fun `a relative LOOP_KEYCHAIN stays as written and fails each read naming it, and runs no security`() {
        val keychain =
            KeychainSecrets(
                security = fakeSecurity(),
                env = mapOf("HOME" to root.toString(), KeychainSecrets.FILE_ENV to "~/Library/Keychains/loop.keychain-db"),
            )

        val error = keychain.read("loop-token").exceptionOrNull()

        assertEquals(Path.of("~/Library/Keychains/loop.keychain-db"), keychain.file)
        assertIs<KeychainError>(error)
        assertEquals(
            "the Keychain item loop-token could not be read, LOOP_KEYCHAIN must be an absolute path, got \"~/Library/Keychains/loop.keychain-db\"",
            error.message,
        )
        assertEquals(
            "LOOP_KEYCHAIN must be an absolute path, got \"rel/x.keychain-db\"",
            KeychainSecrets.fileRefusal(KeychainSecrets.fileOf(mapOf(KeychainSecrets.FILE_ENV to "rel/./x.keychain-db"))),
        )
        assertNull(KeychainSecrets.fileRefusal(file))
        assertFalse(calls.exists(), "security ran")
    }

    @Test
    fun `a missing item fails naming the service and no value`() {
        val error = keychain().read("loop-absent").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals("the Keychain item loop-absent is not in Loop's keychain file $file", error.message)
        assertEquals("loop-absent", error.service)
    }

    @Test
    fun `a file that is not a keychain fails naming the file, not as a missing item`() {
        val keychain = keychain()
        unlockExit.writeText("49")

        val error = keychain.read("loop-token").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals("the Keychain item loop-token could not be read, Loop's keychain file $file is not a keychain file", error.message)
        assertEquals(emptyList(), reads())
    }

    @Test
    fun `a folder named as the keychain file fails naming it, and runs no security`() {
        val folder = root.resolve("folder.keychain-db").createDirectories()

        val error =
            KeychainSecrets(security = fakeSecurity(), env = mapOf("HOME" to root.toString()), file = folder)
                .read("loop-token")
                .exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals(
            "the Keychain item loop-token could not be read, Loop's keychain file $folder is a folder, not a keychain file",
            error.message,
        )
        assertFalse(calls.exists(), "security ran")
    }

    @Test
    fun `an unreadable keychain file fails naming it and the permission, and runs no security`() {
        val keychain = keychain()
        file.setPosixFilePermissions(permissions("---------"))
        try {
            assumeFalse(Files.isReadable(file), "the file stays readable (running as root)")

            val error = keychain.read("loop-token").exceptionOrNull()

            assertIs<KeychainError>(error)
            assertEquals(
                "the Keychain item loop-token could not be read, Loop's keychain file $file is not readable, permission denied",
                error.message,
            )
            assertFalse(calls.exists(), "security ran")
        } finally {
            file.setPosixFilePermissions(permissions("rw-------"))
        }
    }

    @Test
    fun `a keychain file in a folder Loop cannot search fails as unreadable, not as missing`() {
        val closed = root.resolve("closed").createDirectories()
        val inside = closed.resolve("loop.keychain-db").createFile()
        closed.setPosixFilePermissions(permissions("---------"))
        try {
            assumeFalse(Files.isReadable(inside), "the folder stays searchable (running as root)")

            val error =
                KeychainSecrets(security = fakeSecurity(), env = mapOf("HOME" to root.toString()), file = inside)
                    .read("loop-token")
                    .exceptionOrNull()

            assertIs<KeychainError>(error)
            assertEquals(
                "the Keychain item loop-token could not be read, Loop's keychain file $inside is not readable, permission denied",
                error.message,
            )
            assertFalse(calls.exists(), "security ran")
        } finally {
            closed.setPosixFilePermissions(permissions("rwx------"))
        }
    }

    @Test
    fun `a file that does not unlock with the empty password fails naming the file and the fix, and reads no item`() {
        val keychain = keychain()
        unlockExit.writeText("51")

        val error = keychain.read("loop-token").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals(
            "the Keychain item loop-token could not be read, Loop's keychain file $file does not unlock with the empty password, " +
                "give it the empty password with security set-keychain-password \"$file\"",
            error.message,
        )
        assertEquals(emptyList(), reads())
    }

    @Test
    fun `any other failed unlock fails naming the file and what security said`() {
        val keychain = keychain()
        unlockExit.writeText("7")

        val error = keychain.read("loop-token").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals(
            "the Keychain item loop-token could not be read, Loop's keychain file $file did not unlock, security exited with 7: " +
                "security: SecKeychainUnlock $file: Something else",
            error.message,
        )
        assertEquals(emptyList(), reads())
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
    fun `an unlock that cannot start or does not answer in time names Loop's keychain file`() {
        val cannotStart = KeychainSecrets(security = root.resolve("no-such-security"), file = file).read("loop-token").exceptionOrNull()
        unlockExit.writeText("hang")
        val hung = keychain(timeoutSeconds = 1).read("loop-token").exceptionOrNull()

        assertTrue(
            cannotStart?.message.orEmpty().startsWith(
                "the Keychain item loop-token could not be read, Loop's keychain file $file did not unlock, " +
                    "${root.resolve("no-such-security")} cannot start: ",
            ),
            cannotStart?.message,
        )
        assertEquals(
            "the Keychain item loop-token could not be read, Loop's keychain file $file did not unlock, " +
                "security did not answer within 1 seconds",
            hung?.message,
        )
        assertEquals(emptyList(), reads())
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
        // The interrupt must reach the read, not the unlock before it: the first run of a new script can take a few
        // hundred milliseconds on macOS, so a fixed sleep could interrupt the unlock. Wait until the read has started.
        val deadline = System.nanoTime() + 10_000_000_000L
        while ((!calls.exists() || reads().isEmpty()) && System.nanoTime() < deadline) Thread.sleep(20)
        Thread.sleep(100)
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

        assertEquals(3, reads().size)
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
        assertEquals(2, reads().size)
    }

    @Test
    fun `store hands the trimmed value to security -i on its standard input, never in an argument`() {
        val stored = "ghp_l207 \"quoted\" back\\slash"

        keychain().store("loop-new", "  $stored \n").getOrThrow()

        val log = calls.readText()
        assertFalse("ghp_l207" in log, log)
        assertEquals(
            listOf("unlock-keychain -p  $file", "dump-keychain $file", "-i"),
            log.lines().filter { it.isNotBlank() },
        )
        assertEquals(
            "add-generic-password -a \"loop\" -s \"loop-new\" -w \"ghp_l207 \\\"quoted\\\" back\\\\slash\" " +
                "-T /usr/bin/security \"$file\"\n",
            stdin.readText(),
        )
    }

    @Test
    fun `store adds under an account the service does not use, then deletes the items of every other, the empty and hex ones included`() {
        dump.writeText(
            """
            |keychain: "$file"
            |class: "genp"
            |attributes:
            |    "acct"<blob>="loop"
            |    "svce"<blob>="loop-new"
            |keychain: "$file"
            |class: "genp"
            |attributes:
            |    "acct"<blob>="me"
            |    "svce"<blob>="loop-new"
            |keychain: "$file"
            |class: "genp"
            |attributes:
            |    "acct"<blob>=<NULL>
            |    "svce"<blob>="loop-new"
            |keychain: "$file"
            |class: "genp"
            |attributes:
            |    "acct"<blob>=0xC3A9
            |    "svce"<blob>="loop-new"
            |keychain: "$file"
            |class: "genp"
            |attributes:
            |    "acct"<blob>="other"
            |    "svce"<blob>="loop-newer"
            |keychain: "$file"
            |class: "inet"
            |attributes:
            |    "acct"<blob>="web"
            |    "svce"<blob>="loop-new"
            |
            """.trimMargin(),
        )

        keychain().store("loop-new", value).getOrThrow()

        assertEquals(
            listOf(
                "unlock-keychain -p  $file",
                "dump-keychain $file",
                "-i",
                "delete-generic-password -a loop -s loop-new $file",
                "delete-generic-password -a me -s loop-new $file",
                "delete-generic-password -a  -s loop-new $file",
                "delete-generic-password -a \u00e9 -s loop-new $file",
            ),
            calls.readText().lines().filter { it.isNotBlank() },
        )
        assertTrue(stdin.readText().startsWith("add-generic-password -a \"loop-1\" -s \"loop-new\" "), stdin.readText())
    }

    @Test
    fun `a failed add keeps the old item, deletes nothing, and says no word of security's stderr`() {
        addExit.writeText("25")
        dump.writeText("keychain: \"$file\"\nclass: \"genp\"\nattributes:\n    \"acct\"<blob>=\"me\"\n    \"svce\"<blob>=\"loop-new\"\n")

        val error = keychain().store("loop-new", value).exceptionOrNull()

        assertEquals("security add-generic-password exited with 25, the item loop-new is unchanged", error?.message)
        assertEquals(listOf("unlock-keychain -p  $file", "dump-keychain $file", "-i"), calls.readText().lines().filter { it.isNotBlank() })
    }

    @Test
    fun `store refuses a value Loop would not read, a service that is not one, and runs no security`() {
        val keychain = keychain()

        assertEquals("the value of loop-new is empty", keychain.store("loop-new", " ").exceptionOrNull()?.message)
        assertEquals(
            "the value of loop-new starts with \$, which Loop does not read as a variable",
            keychain.store("loop-new", " \$LOOP_PR_TOKEN").exceptionOrNull()?.message,
        )
        assertEquals(
            "the value of loop-new holds a line break or another control character",
            keychain.store("loop-new", "ghp_a\rb").exceptionOrNull()?.message,
        )
        assertEquals(
            "a service has no whitespace or control character, got \"two words\"",
            keychain.store("two words", "ghp_value").exceptionOrNull()?.message,
        )
        assertFalse(calls.exists(), "security ran")
    }

    @Test
    fun `store refuses a value that is not ASCII, which security would read back as hex, and runs no security`() {
        val error = keychain().store("loop-new", "ghp_caf\u00e9_l207").exceptionOrNull()

        assertEquals("the value of loop-new holds a character that is not ASCII, which security reads back as hex", error?.message)
        assertFalse(calls.exists(), "security ran")
    }

    @Test
    fun `store refuses a value over 1800 bytes and a command line over 2048, before any security runs`() {
        val long = "ghp_" + "a".repeat(1797)
        val longService = "loop-" + "s".repeat(1100)

        val tooLong = keychain().store("loop-new", long).exceptionOrNull()
        val tooLongLine = keychain().store(longService, "ghp_" + "a".repeat(1000)).exceptionOrNull()

        assertEquals("the value of loop-new is 1801 bytes, over the limit of 1800", tooLong?.message)
        assertTrue(
            tooLongLine?.message.orEmpty().startsWith("the command that stores $longService is ") &&
                tooLongLine?.message.orEmpty().endsWith(" bytes, over the limit of 2048 that security -i reads safely"),
            tooLongLine?.message,
        )
        assertFalse(calls.exists(), "security ran")
        assertFalse(stdin.exists())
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

    @Test
    fun `op-07 fits says ahead whether an App key of a given size fits one line, with the file's path`() {
        assertTrue(keychain().fits("github-app-" + "x".repeat(34), 1700))
        assertFalse(keychain().fits("github-app-x", KeychainSecrets.MAX_VALUE_BYTES + 1))
        val deep = root.resolve("d".repeat(200)).resolve("e".repeat(200)).resolve("loop.keychain-db")
        assertFalse(
            KeychainSecrets(security = fakeSecurity(), env = mapOf("HOME" to root.toString()), file = deep).fits("github-app-x", 1700),
        )
    }
}
