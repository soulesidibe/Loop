package loop.runner.codex

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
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
}
