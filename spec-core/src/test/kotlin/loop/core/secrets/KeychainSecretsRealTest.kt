package loop.core.secrets

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Loop-207: [KeychainSecrets] against the real `/usr/bin/security`, on macOS only, with a throwaway keychain file under
 * the test's own `HOME`. Every `security` call here and in the class under test runs with that `HOME` and names that file
 * by its path, so no test reads or changes the owner's keychains or search list, and none waits on a dialog: an item is
 * only ever read from a file unlocked with the empty password, its access list naming `/usr/bin/security`.
 */
class KeychainSecretsRealTest {
    @TempDir
    lateinit var root: Path

    private val home: Path by lazy { root.resolve("home").createDirectories() }

    private val file: Path by lazy { home.resolve("Library/Keychains").createDirectories().resolve("loop.keychain-db") }

    private val value = "github_pat_l207RealKeychainValue0123456789"

    @BeforeEach
    fun onMacOs() {
        assumeTrue(Files.isExecutable(KeychainSecrets.DEFAULT_SECURITY), "no /usr/bin/security, not macOS")
        assumeTrue(!OuterSandbox.inside, "inside an outer sandbox, the keychain server is out of reach")
    }

    private fun keychain(): KeychainSecrets = KeychainSecrets(env = mapOf("HOME" to home.toString()), file = file)

    @Test
    fun `a locked file with the empty password is unlocked by Loop and read with no dialog`() {
        security("create-keychain", "-p", "", file.toString())
        security("add-generic-password", "-a", "loop", "-s", "loop-l207", "-w", value, "-T", "/usr/bin/security", file.toString())
        security("lock-keychain", file.toString())

        assertEquals(value, keychain().read("loop-l207").getOrNull())
    }

    @Test
    fun `a missing item of a real file names Loop's keychain file`() {
        security("create-keychain", "-p", "", file.toString())

        val error = keychain().read("loop-l207-absent").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals("the Keychain item loop-l207-absent is not in Loop's keychain file $file", error.message)
    }

    @Test
    fun `a file with a password of its own fails naming the file and the fix, never waiting on a dialog`() {
        security("create-keychain", "-p", "l207-own-password", file.toString())
        security("lock-keychain", file.toString())

        val error = keychain().read("loop-l207").exceptionOrNull()

        assertIs<KeychainError>(error)
        assertEquals(
            "the Keychain item loop-l207 could not be read, Loop's keychain file $file does not unlock with the empty password, " +
                "give it the empty password with security set-keychain-password \"$file\"",
            error.message,
        )
    }

    @Test
    fun `an empty file and a file of another kind fail as not a keychain file, not as a missing item`() {
        file.createFile()
        val emptyError = keychain().read("loop-l207").exceptionOrNull()
        file.writeText("not a keychain\n")
        val otherError = keychain().read("loop-l207").exceptionOrNull()

        listOf(emptyError, otherError).forEach { error ->
            assertIs<KeychainError>(error)
            assertEquals("the Keychain item loop-l207 could not be read, Loop's keychain file $file is not a keychain file", error.message)
        }
    }

    @Test
    fun `a read never puts the file on a search list nor changes the default keychain`() {
        val seeded = seedSearchList()
        security("create-keychain", "-p", "", file.toString())
        keychain().read("loop-l207-absent")

        assertSearchListIs(seeded)
        assertTrue(file.exists())
        assertContains(security("show-keychain-info", file.toString()), file.toString())
    }

    @Test
    fun `op-07 a value of 1700 bytes, as long as a GitHub App key on one line, is stored and read back`() {
        seedSearchList()
        keychain().create().getOrThrow()
        val key = "MIIEowIBAAKCAQEA" + "a".repeat(1684)

        keychain().store("loop-app-key", key).getOrThrow()

        assertEquals(key, keychain().read("loop-app-key").getOrNull())
    }

    @Test
    fun `a value too long for one security -i line is refused, nothing lands in the default keychain, the old item stays`() {
        val seeded = seedSearchList()
        keychain().create().getOrThrow()
        keychain().store("loop-l207", value).getOrThrow()

        val errors =
            listOf(
                1801,
                4000,
                4200,
                5000,
            ).map { size -> keychain().store("loop-l207", "ghp_" + "a".repeat(size - 4)).exceptionOrNull() }

        errors.forEach { assertContains(it?.message.orEmpty(), "over the limit of 1800") }
        assertFalse("loop-l207" in security("dump-keychain", seeded.toString()))
        assertSearchListIs(seeded)
        assertEquals(value, keychain().read("loop-l207").getOrNull())
    }

    @Test
    fun `create makes the file with the empty password and no lock, mode 0600, on no search list, and keeps an existing one`() {
        val seeded = seedSearchList()
        val made = keychain().create()
        security("lock-keychain", file.toString())
        val again = keychain().create()

        assertEquals(true, made.getOrNull(), made.toString())
        assertEquals(false, again.getOrNull(), again.toString())
        // A new file locks on sleep and after 300 seconds; Loop's never does.
        assertEquals("Keychain \"$file\" no-timeout", security("show-keychain-info", file.toString()).trim())
        assertEquals(
            "rw-------",
            java.nio.file.attribute.PosixFilePermissions
                .toString(Files.getPosixFilePermissions(file)),
        )
        assertSearchListIs(seeded)
        security("unlock-keychain", "-p", "", file.toString())
    }

    @Test
    fun `create refuses an existing file with a password of its own, naming the fix`() {
        security("create-keychain", "-p", "l207-own-password", file.toString())

        val error = keychain().create().exceptionOrNull()

        assertEquals(
            "Loop's keychain file $file does not unlock with the empty password, " +
                "give it the empty password with security set-keychain-password \"$file\"",
            error?.message,
        )
    }

    @Test
    fun `store puts one item per service with security on its access list, read back with no dialog`() {
        keychain().create().getOrThrow()
        security("add-generic-password", "-a", "other", "-s", "loop-l207", "-w", "old-value-1", file.toString())
        security("add-generic-password", "-a", "another", "-s", "loop-l207", "-w", "old-value-2", file.toString())
        security("add-generic-password", "-a", "loop", "-s", "loop-l207", "-w", "old-value-3", file.toString())
        security("add-generic-password", "-a", "", "-s", "loop-l207", "-w", "old-value-4", file.toString())
        security("add-generic-password", "-a", "\u00e9", "-s", "loop-l207", "-w", "old-value-5", file.toString())
        security("add-generic-password", "-a", "other", "-s", "loop-l207-kept", "-w", "kept-value", file.toString())
        val odd = "x\\y\"z'w ${'$'}HOME tail"

        keychain().store("loop-l207", "  $value \n").getOrThrow()
        keychain().store("loop-l207-odd", odd).getOrThrow()
        security("lock-keychain", file.toString())

        assertEquals(value, keychain().read("loop-l207").getOrNull())
        assertEquals(odd, keychain().read("loop-l207-odd").getOrNull())
        val dump = security("dump-keychain", "-a", file.toString())
        assertEquals(1, Regex("\"svce\"<blob>=\"loop-l207\"").findAll(dump).count(), dump)
        assertContains(dump, "0: /usr/bin/security (OK)")
        assertFalse("old-value" in dump)
        assertEquals("kept-value", keychain().read("loop-l207-kept").getOrNull())
    }

    @Test
    fun `store refuses a missing file, naming loop keychain init, and never creates it`() {
        val error = keychain().store("loop-l207", value).exceptionOrNull()

        assertEquals(
            "Loop's keychain file $file does not exist, make it with loop keychain init",
            error?.message,
        )
        assertFalse(file.exists())
    }

    /**
     * Makes `Library/Preferences` under the test's `HOME`, where `security` keeps its search list, and a keychain of its
     * own that it names as the user list and the default keychain, so a write to either would show. Gives that keychain.
     */
    private fun seedSearchList(): Path {
        home.resolve("Library/Preferences").createDirectories()
        val seeded = home.resolve("Library/Keychains").createDirectories().resolve("seeded.keychain-db")
        security("create-keychain", "-p", "", seeded.toString())
        security("list-keychains", "-d", "user", "-s", seeded.toString())
        security("default-keychain", "-d", "user", "-s", seeded.toString())
        assertSearchListIs(seeded)
        return seeded
    }

    /** The user list of the test's `HOME` holds [seeded] alone, and [seeded] is its default keychain, by its real path. */
    private fun assertSearchListIs(seeded: Path) {
        assertEquals("\"${seeded.toRealPath()}\"", security("list-keychains", "-d", "user").trim())
        assertEquals("\"${seeded.toRealPath()}\"", security("default-keychain", "-d", "user").trim())
    }

    /** Runs the real `security` with [args] and the test's `HOME` only, and gives its output; fails on a non zero exit. */
    private fun security(vararg args: String): String {
        val process =
            ProcessBuilder(listOf(KeychainSecrets.DEFAULT_SECURITY.toString()) + args)
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment()["HOME"] = home.toString()
                }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "security ${args.first()} did not exit")
        assertEquals(0, process.exitValue(), "security ${args.first()} failed: $output")
        return output
    }
}
