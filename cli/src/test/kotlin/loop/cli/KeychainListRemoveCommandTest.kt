package loop.cli

import loop.core.secrets.KeychainSecrets
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-240: `loop keychain list`, `loop keychain remove <service>` and the hints of `loop keychain set`, on a temporary
 * `LOOP_KEYCHAIN`. They run the real `/usr/bin/security` where the keychain server is reachable, on macOS outside an outer
 * sandbox, and [FakeSecurity] elsewhere, so they run in every build. No output may hold the stored value.
 */
class KeychainListRemoveCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** The temporary keychain file `LOOP_KEYCHAIN` names, in a folder `loop keychain init` makes. */
    private val file: Path by lazy { root.resolve("keys/l240.keychain-db") }

    private val security: Path by lazy {
        if (Files.isExecutable(KeychainSecrets.DEFAULT_SECURITY) && !OuterSandbox.inside) {
            KeychainSecrets.DEFAULT_SECURITY
        } else {
            FakeSecurity.write(Files.createDirectories(root.resolve("fake")))
        }
    }

    private val value = "github_pat_l240KnownValue0123456789xyz"

    private fun keychain(): KeychainSecrets =
        KeychainSecrets(
            security = security,
            env = mapOf("HOME" to fixture.homeDir.toString(), KeychainSecrets.FILE_ENV to file.toString()),
        )

    private fun init() {
        val result = fixture.inProcess("keychain", "init", keychain = keychain())
        assertEquals(0, result.exitCode, result.toString())
    }

    @Test
    fun `loop keychain list prints the service of each item, sorted, and no value or account`() {
        init()
        set("loop-l240-tracker", value)
        set("loop-l240-pr", value)

        val result = fixture.inProcess("keychain", "list", keychain = keychain())

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("loop-l240-pr\nloop-l240-tracker\n", result.stdout)
        assertEquals("", result.stderr)
        assertFalse(value in result.stdout + result.stderr)
    }

    @Test
    fun `loop keychain list says an empty file holds no item`() {
        init()

        val result = fixture.inProcess("keychain", "list", keychain = keychain())

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("Loop's keychain file $file holds no item.\n", result.stdout)
    }

    @Test
    fun `loop keychain list refuses a missing file, naming loop keychain init, and makes none`() {
        val result = fixture.inProcess("keychain", "list", keychain = keychain())

        assertEquals(1, result.exitCode, result.toString())
        assertEquals("loop keychain list: Loop's keychain file $file does not exist, make it with loop keychain init.\n", result.stderr)
        assertEquals("", result.stdout)
        assertFalse(file.exists())
    }

    @Test
    fun `loop keychain list refuses a folder in place of the file`() {
        Files.createDirectories(file)

        val result = fixture.inProcess("keychain", "list", keychain = keychain())

        assertEquals(1, result.exitCode, result.toString())
        assertEquals("loop keychain list: Loop's keychain file $file is a folder, not a keychain file.\n", result.stderr)
    }

    @Test
    fun `loop keychain remove deletes every item of the service and keeps the others`() {
        init()
        set("loop-l240-tracker", value)
        set("loop-l240-pr", "github_pat_l240OtherValue")
        // An item of the service under another account, as one stored by hand.
        security("add-generic-password", "-a", "by-hand", "-s", "loop-l240-tracker", "-w", "l240-by-hand", file.toString())

        val result = fixture.inProcess("keychain", "remove", "loop-l240-tracker", keychain = keychain())

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("Removed the 2 items of loop-l240-tracker from Loop's keychain file $file.\n", result.stdout)
        assertFalse(value in result.stdout + result.stderr)
        assertEquals("loop-l240-pr\n", fixture.inProcess("keychain", "list", keychain = keychain()).stdout)
        assertTrue(keychain().read("loop-l240-tracker").isFailure)
    }

    @Test
    fun `loop keychain remove refuses a service with no item, naming it, and changes nothing`() {
        init()
        set("loop-l240-pr", value)

        val result = fixture.inProcess("keychain", "remove", "loop-l240-tracker", keychain = keychain())

        assertEquals(1, result.exitCode, result.toString())
        assertEquals("loop keychain remove: Loop's keychain file $file holds no item of loop-l240-tracker.\n", result.stderr)
        assertEquals("", result.stdout)
        assertEquals(value, keychain().read("loop-l240-pr").getOrNull())
    }

    @Test
    fun `loop keychain remove refuses a missing file like the other subcommands`() {
        val result = fixture.inProcess("keychain", "remove", "loop-l240-pr", keychain = keychain())

        assertEquals(1, result.exitCode, result.toString())
        assertEquals("loop keychain remove: Loop's keychain file $file does not exist, make it with loop keychain init.\n", result.stderr)
        assertFalse(file.exists())
    }

    @Test
    fun `loop keychain set tells a terminal which GitHub token to make, before it reads the value`() {
        init()

        val result = fixture.inProcess("keychain", "set", "loop-l240", keychain = keychain(), input = listOf(value))

        assertEquals(0, result.exitCode, result.toString())
        assertEquals(
            "Make a fine grained GitHub token at $TOKEN_PAGE, limited to the repositories Loop works.\n" +
                "For the tracker token, give it Issues read and write.\n" +
                "For the pull request token, give it Contents read and write, Pull requests read and write, and Actions read.\n" +
                "Paste the value of loop-l240, then press Return. It is not shown.\n",
            result.stderr,
        )
        assertFalse(value in result.stdout + result.stderr)
        assertEquals(value, keychain().read("loop-l240").getOrNull())
    }

    @Test
    fun `loop keychain set prints no token help when standard input is a pipe`() {
        init()

        val result =
            fixture.inProcess(
                "keychain",
                "set",
                "loop-l240",
                keychain = keychain(),
                input = listOf(value),
                inputInteractive = false,
            )

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("", result.stderr)
        assertFalse(value in result.stdout)
        assertEquals(value, keychain().read("loop-l240").getOrNull())
    }

    @Test
    fun `loop keychain set names the keys of the workflow given that name the service, past its other problems`() {
        init()
        val workflow = root.resolve("other/WORKFLOW.md")
        Files.createDirectories(workflow.parent)
        Files.writeString(
            workflow,
            "---\n" +
                "tracker:\n" +
                "  kind: no-such-tracker\n" +
                "  provider:\n" +
                "    token: keychain:loop-l240\n" +
                "kinds:\n" +
                "  code:\n" +
                "    delivery:\n" +
                "      pull_request:\n" +
                "        token: \"keychain:loop-l240\"\n" +
                "        repo: keychain:loop-l240-other\n" +
                "---\nWork.\n",
        )

        val result =
            fixture.inProcess(
                "keychain",
                "set",
                "loop-l240",
                workflow.toString(),
                keychain = keychain(),
                input = listOf(value),
                inputInteractive = false,
            )

        assertEquals(0, result.exitCode, result.toString())
        assertEquals(
            "Stored the item loop-l240 in Loop's keychain file $file.\n" +
                "$workflow names keychain:loop-l240 at tracker.provider.token and kinds.code.delivery.pull_request.token.\n",
            result.stdout,
        )
        assertFalse(value in result.stdout + result.stderr)
    }

    @Test
    fun `loop keychain set says no key of WORKFLOW_md in the folder names the service, with an example line`() {
        init()

        val result =
            fixture.inProcess(
                "keychain",
                "set",
                "loop-l240",
                keychain = keychain(),
                input = listOf(value),
                inputInteractive = false,
            )

        assertEquals(0, result.exitCode, result.toString())
        assertEquals(
            "Stored the item loop-l240 in Loop's keychain file $file.\n" +
                "No key of ${fixture.workflow} names keychain:loop-l240 yet. " +
                "Name it with a line such as tracker.provider.token: keychain:loop-l240.\n",
            result.stdout,
        )
        assertFalse(value in result.stdout + result.stderr)
    }

    @Test
    fun `loop keychain set with no workflow prints the example line only`() {
        init()
        val folder = Files.createDirectories(root.resolve("empty"))

        val result =
            fixture.inProcess(
                "keychain",
                "set",
                "loop-l240",
                cwd = folder,
                keychain = keychain(),
                input = listOf(value),
                inputInteractive = false,
            )

        assertEquals(0, result.exitCode, result.toString())
        assertEquals(
            "Stored the item loop-l240 in Loop's keychain file $file.\n" +
                "Name it in WORKFLOW.md with a line such as tracker.provider.token: keychain:loop-l240.\n",
            result.stdout,
        )
    }

    /** Stores [value] as the item of [service] through `loop keychain set`, read from a pipe. */
    private fun set(
        service: String,
        value: String,
    ) {
        val result = fixture.inProcess("keychain", "set", service, keychain = keychain(), input = listOf(value), inputInteractive = false)
        assertEquals(0, result.exitCode, result.toString())
    }

    /** Runs [security] with [args] and the fixture's `HOME` only; fails on a non zero exit. */
    private fun security(vararg args: String) {
        val process =
            ProcessBuilder(listOf(security.toString()) + args)
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment()["HOME"] = fixture.homeDir.toString()
                }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "security ${args.first()} did not exit")
        assertEquals(0, process.exitValue(), "security ${args.first()} failed: $output")
    }

    private companion object {
        const val TOKEN_PAGE = "https://github.com/settings/personal-access-tokens/new"
    }
}
