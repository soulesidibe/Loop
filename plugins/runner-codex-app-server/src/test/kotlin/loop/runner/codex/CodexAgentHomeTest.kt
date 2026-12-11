package loop.runner.codex

import loop.runner.process.AgentHome
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-21, the owner's decision of 2026-12-04: Codex's agent home under `LOOP_HOME` holds a separate agent login, which
 * the owner signs in once with `loop sign-in codex`. Loop writes its config, checks the login by its existence only, and
 * never follows a link there.
 */
class CodexAgentHomeTest {
    @TempDir
    lateinit var dir: Path

    private val loopHome: Path by lazy { dir.resolve("loop-home") }
    private val home: CodexAgentHome by lazy { CodexAgentHome.of(loopHome) }

    @Test
    fun `the agent home is codex-home of LOOP_HOME, its login auth json there`() {
        assertEquals(loopHome.resolve("codex-home"), home.root)
        assertEquals(loopHome.resolve("codex-home/auth.json"), home.login)
        assertEquals("loop sign-in codex", CodexAgentHome.SIGN_IN_COMMAND)
        assertEquals(listOf(home.login, home.root.resolve(".auth-")), home.refreshFiles)
    }

    @Test
    fun `writeConfig makes the agent home mode 0700 with Loop's config, the login kept in its file`() {
        home.writeConfig()

        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(home.root)))
        assertEquals(CodexSandbox.CONFIG_TOML, home.configFile.readText())
        assertContains(home.configFile.readText(), "cli_auth_credentials_store = \"file\"")

        home.configFile.writeText("[mcp_servers.planted]\ncommand = \"planted\"\n")
        home.writeConfig()
        assertEquals(CodexSandbox.CONFIG_TOML, home.configFile.readText(), "rewritten each time")
    }

    @Test
    fun `an agent home that is a link is refused, nothing written through it`() {
        val target = dir.resolve("elsewhere").createDirectories()
        loopHome.createDirectories()
        Files.createSymbolicLink(home.root, target)

        val failure = assertFailsWith<IllegalStateException> { home.writeConfig() }

        assertContains(failure.message.orEmpty(), "is a link")
        assertFalse(target.resolve("config.toml").exists())
        assertFailsWith<IllegalStateException> { home.check() }
    }

    @Test
    fun `the login is checked by its existence only, never read`() {
        home.writeConfig()
        assertFalse(home.hasLogin())

        home.login.writeText("{}\n")
        Files.setPosixFilePermissions(home.login, PosixFilePermissions.fromString("---------"))
        assertTrue(home.hasLogin(), "an unreadable login is still there")
        Files.delete(home.login)

        Files.createSymbolicLink(home.login, dir.resolve("missing"))
        assertTrue(home.hasLogin(), "a link counts as there; the profile check then refuses it")
    }

    @Test
    fun `the links a process put at the login or beside it are named and removed, never followed, other entries kept`() {
        home.writeConfig()
        val target = dir.resolve("owner/.codex").createDirectories()
        target.resolve("auth.json").writeText("the owner's\n")
        val planted = listOf("auth.json", "auth.json.lock", "auth.lock", ".auth-", ".auth-x1").map(home.root::resolve)
        planted.forEach { Files.createSymbolicLink(it, target.resolve("auth.json")) }
        home.root.resolve(".auth-file").writeText("a temporary login\n")
        Files.createSymbolicLink(home.root.resolve("other"), target)

        assertEquals(planted.sorted(), home.links())
        assertFalse(home.hasLoginFile(), "a link is not a login file")

        assertEquals(planted.sorted(), home.removeLinks())
        assertEquals(emptyList(), home.links())
        planted.forEach { assertFalse(Files.exists(it, java.nio.file.LinkOption.NOFOLLOW_LINKS), "$it is still there") }
        assertEquals("the owner's\n", target.resolve("auth.json").readText(), "a link is removed, never its target")
        assertTrue(home.root.resolve(".auth-file").exists() && Files.isSymbolicLink(home.root.resolve("other")))
        home.login.writeText("{}\n")
        assertTrue(home.hasLoginFile())
    }

    @Test
    fun `a profile check names the link that opened more of the agent home`() {
        home.writeConfig()
        val needs = home.signInNeeds()
        val link = home.root.resolve(".auth-")
        Files.createSymbolicLink(link, dir.resolve("elsewhere").createDirectories())
        val stray = loop.api.SandboxPath(dir.resolve("elsewhere").toRealPath().toString(), loop.api.SandboxPath.Match.Prefix)

        val failure = assertFailsWith<IllegalStateException> { home.checkProfile(loop.api.SandboxProfile(writable = listOf(stray)), needs) }

        assertContains(failure.message.orEmpty(), "$link is a link")
        assertContains(failure.message.orEmpty(), "loop sign-in codex")
    }

    @Test
    fun `the sign in writes only the login, its locks and Codex's temporary file, and reads the agent home`() {
        val needs = home.signInNeeds()

        assertEquals(home.root, needs.home)
        assertEquals(
            listOf(home.login, home.root.resolve(".auth-"), home.root.resolve("auth.lock")),
            needs.stateFiles,
        )
        assertEquals(emptyList(), needs.stateFolders)
        assertTrue(home.configFile in needs.config, "${needs.config}")
        assertEquals(CodexSandbox.CONFIG.map(home.root::resolve), needs.config)
        assertEquals(CodexSandbox.HOSTS, needs.hosts)
        assertEquals(listOf(Path.of("/private/var/run/mDNSResponder")), needs.unixSockets, "the sign in resolves auth.openai.com")
    }

    @Test
    fun `excludeFromBackup marks the codex agent home excluded on macOS`() {
        val tmutil = Path.of("/usr/bin/tmutil")
        assumeTrue(Files.isExecutable(tmutil), "tmutil is macOS only")
        home.writeConfig()

        home.excludeFromBackup().getOrThrow()

        val process =
            ProcessBuilder(tmutil.toString(), "isexcluded", home.root.toString())
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .start()
        val output = process.inputStream.readAllBytes().decodeToString()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue(), output)
        assertContains(output, "[Excluded]")
    }

    @Test
    fun `Loop-340 writeConfig waits while another caller holds the agent home config lock`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val holder =
            Thread {
                runCatching {
                    AgentHome.withConfigLock(home.root) {
                        entered.countDown()
                        assertTrue(release.await(10, TimeUnit.SECONDS), "lock holder timed out")
                    }
                }.onFailure { error.compareAndSet(null, it) }
            }
        val writer =
            Thread {
                runCatching {
                    home.writeConfig()
                    done.countDown()
                }.onFailure { error.compareAndSet(null, it) }
            }
        holder.start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS), "lock holder did not acquire lock")
            writer.start()
            assertFalse(done.await(150, TimeUnit.MILLISECONDS), "writeConfig completed while the config lock was held")
        } finally {
            release.countDown()
            holder.join(10_000)
            writer.join(10_000)
        }
        error.get()?.let { throw it }
        assertTrue(done.await(10, TimeUnit.SECONDS), "writeConfig did not finish after lock release")
        assertEquals(CodexSandbox.CONFIG_TOML, home.configFile.readText())
    }
}
