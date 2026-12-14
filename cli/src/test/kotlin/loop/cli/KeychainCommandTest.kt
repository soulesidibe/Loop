package loop.cli

import loop.core.secrets.KeychainSecrets
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-207: `loop keychain init` and `loop keychain set <service>` against the real `/usr/bin/security`, on macOS only.
 * Every `security` call, the commands' and the test's own, runs with the fixture's `HOME` and names Loop's keychain file
 * under it by its path, so no test reads or changes the owner's keychains or search list, and none shows a dialog.
 */
class KeychainCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** Loop's keychain file at its default path under the fixture's `HOME`, which the installed launcher uses too. */
    private val file: Path by lazy { fixture.homeDir.resolve("Library/Keychains/${KeychainSecrets.DEFAULT_FILE_NAME}") }

    private val keychains: Path get() = fixture.homeDir.resolve("Library/Keychains")

    private val value = "github_pat_l207CommandValue0123456789abc"

    private fun keychain(): KeychainSecrets = KeychainSecrets(env = mapOf("HOME" to fixture.homeDir.toString()), file = file)

    private fun onMacOs() {
        assumeTrue(Files.isExecutable(KeychainSecrets.DEFAULT_SECURITY), "no /usr/bin/security, not macOS")
        assumeTrue(!OuterSandbox.inside, "inside an outer sandbox, the keychain server is out of reach")
    }

    @Test
    fun `loop keychain init makes the file with the empty password and no lock, then keeps it, touching no other keychain`() {
        onMacOs()
        val seeded = seedSearchList()

        val made = fixture.inProcess("keychain", "init", keychain = keychain())
        security("lock-keychain", file.toString())
        val again = fixture.inProcess("keychain", "init", keychain = keychain())

        assertEquals(0, made.exitCode, made.toString())
        assertEquals("Made Loop's keychain file $file, with the empty password and no lock.\n", made.stdout)
        assertEquals(0, again.exitCode, again.toString())
        assertEquals("Loop's keychain file $file exists, it unlocks with the empty password and its lock is off.\n", again.stdout)
        assertEquals("Keychain \"$file\" no-timeout", security("show-keychain-info", file.toString()).trim())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        // No login keychain made or opened in this HOME, the search list and the default keychain are the seeded ones.
        assertEquals(setOf(file, seeded), keychains.listDirectoryEntries().filter { it.fileName.toString().endsWith("-db") }.toSet())
        assertEquals("\"${seeded.toRealPath()}\"", security("list-keychains", "-d", "user").trim())
        assertEquals("\"${seeded.toRealPath()}\"", security("default-keychain", "-d", "user").trim())
    }

    @Test
    fun `loop keychain init refuses an existing file with a password of its own, naming the fix`() {
        onMacOs()
        Files.createDirectories(keychains)
        security("create-keychain", "-p", "l207-own-password", file.toString())

        val result = fixture.inProcess("keychain", "init", keychain = keychain())

        assertEquals(1, result.exitCode, result.toString())
        assertEquals(
            "loop keychain init: Loop's keychain file $file does not unlock with the empty password, " +
                "give it the empty password with security set-keychain-password \"$file\".\n",
            result.stderr,
        )
    }

    @Test
    fun `loop keychain set stores the line it reads, replacing the item, with security on its access list`() {
        onMacOs()
        fixture.inProcess("keychain", "init", keychain = keychain())
        fixture.inProcess("keychain", "set", "loop-l207", keychain = keychain(), input = listOf("old-l207-value"))

        val result = fixture.inProcess("keychain", "set", "loop-l207", keychain = keychain(), input = listOf(value))
        security("lock-keychain", file.toString())

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("Stored the item loop-l207 in Loop's keychain file $file.", result.stdout.lines().first())
        assertFalse(value in result.stdout + result.stderr)
        assertEquals(value, keychain().read("loop-l207").getOrNull())
        val dump = security("dump-keychain", "-a", file.toString())
        assertEquals(1, Regex("\"svce\"<blob>=\"loop-l207\"").findAll(dump).count(), dump)
        assertContains(dump, "0: /usr/bin/security (OK)")
    }

    @Test
    fun `through the launcher, init then set read from a pipe store a token loop reads, with no password typed`() {
        onMacOs()

        val init = fixture.loop("keychain", "init")
        val set = fixture.loop("keychain", "set", "loop-l207", stdin = "$value\n")

        assertEquals(0, init.exitCode, init.toString())
        assertEquals(0, set.exitCode, set.toString())
        assertEquals("Stored the item loop-l207 in Loop's keychain file $file.", set.stdout.lines().first())
        assertFalse(value in set.stdout + set.stderr)
        // Loop-240: a pipe is no terminal, so no token help comes before the read.
        assertFalse(TOKEN_PAGE in set.stderr, set.stderr)
        security("lock-keychain", file.toString())
        assertEquals(value, keychain().read("loop-l207").getOrNull())
    }

    @Test
    fun `loop keychain set refuses a missing file, naming loop keychain init, and makes none`() {
        onMacOs()

        val result = fixture.inProcess("keychain", "set", "loop-l207", keychain = keychain(), input = listOf(value))

        assertEquals(1, result.exitCode, result.toString())
        assertEquals(
            "loop keychain set: Loop's keychain file $file does not exist, make it with loop keychain init.\n",
            result.stderr,
        )
        assertFalse(file.exists())
    }

    @Test
    fun `loop keychain set refuses an empty standard input, and stores nothing`() {
        onMacOs()
        fixture.inProcess("keychain", "init", keychain = keychain())

        val result = fixture.inProcess("keychain", "set", "loop-l207", keychain = keychain())

        assertEquals(1, result.exitCode, result.toString())
        assertContains(result.stderr, "loop keychain set: standard input gave no value for loop-l207.\n")
        assertFalse("loop-l207" in security("dump-keychain", file.toString()))
    }

    @Test
    fun `loop keychain init and set refuse a relative LOOP_KEYCHAIN before they read a value, and run no security`() {
        val relative =
            KeychainSecrets(security = root.resolve("no-security-runs"), env = mapOf(KeychainSecrets.FILE_ENV to "keys/loop.keychain-db"))

        val set = fixture.inProcess("keychain", "set", "loop-l207", keychain = relative, input = listOf(value))
        val init = fixture.inProcess("keychain", "init", keychain = relative)

        assertEquals(1, set.exitCode, set.toString())
        assertEquals("loop keychain set: LOOP_KEYCHAIN must be an absolute path, got \"keys/loop.keychain-db\".\n", set.stderr)
        assertEquals(1, init.exitCode, init.toString())
        assertEquals("loop keychain init: LOOP_KEYCHAIN must be an absolute path, got \"keys/loop.keychain-db\".\n", init.stderr)
        assertFalse(fixture.projectDir.resolve("keys").exists())
    }

    @Test
    fun `the value set reads is learned by the redactor of the command, trimmed, under its keychain reference`() {
        val scope = RedactorScope(fallbackRedactor(emptyMap()))

        learnKeychainValue(scope, "loop-l207", "  $value \n")

        assertEquals("token [redacted:keychain:loop-l207] end", scope.redactor.redact("token $value end"))
    }

    @Test
    fun `the paths of a sandbox profile refuse a relative keychain file, before any command runs`() {
        val error = hostPaths(emptyMap(), fixture.homeDir, Path.of("keys/loop.keychain-db")).exceptionOrNull()

        assertEquals("LOOP_KEYCHAIN must be an absolute path, got \"keys/loop.keychain-db\"", error?.message)
    }

    /**
     * Makes `Library/Preferences` under the fixture's `HOME`, where `security` keeps its search list, and a keychain of
     * its own that it names as the user list and the default keychain, so a write to either would show. Gives that keychain.
     */
    private fun seedSearchList(): Path {
        Files.createDirectories(fixture.homeDir.resolve("Library/Preferences"))
        val seeded = Files.createDirectories(keychains).resolve("seeded.keychain-db")
        security("create-keychain", "-p", "", seeded.toString())
        security("list-keychains", "-d", "user", "-s", seeded.toString())
        security("default-keychain", "-d", "user", "-s", seeded.toString())
        assertEquals("\"${seeded.toRealPath()}\"", security("default-keychain", "-d", "user").trim())
        return seeded
    }

    /** Runs the real `security` with [args] and the fixture's `HOME` only, and gives its output; fails on a non zero exit. */
    private fun security(vararg args: String): String {
        val process =
            ProcessBuilder(listOf(KeychainSecrets.DEFAULT_SECURITY.toString()) + args)
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment()["HOME"] = fixture.homeDir.toString()
                }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "security ${args.first()} did not exit")
        assertEquals(0, process.exitValue(), "security ${args.first()} failed: $output")
        return output
    }

    private companion object {
        const val TOKEN_PAGE = "https://github.com/settings/personal-access-tokens/new"
    }
}
