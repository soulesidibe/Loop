package loop.cli

import com.github.ajalt.clikt.testing.test
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.api.SandboxedCommand
import loop.core.sandbox.HostPaths
import loop.runner.acp.AgyAgentHome
import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.codex.CodexAgentHome
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SignInUxTest {
    @TempDir
    lateinit var base: Path

    private class RecordingSandbox(
        private val denials: List<SandboxDenial>,
        private val securityStandIn: Path? = null,
    ) : Sandbox {
        override val kind: String = "seatbelt"
        val denialsReads = AtomicInteger()
        val releases = AtomicInteger()
        val recordDenialsFlags = mutableListOf<Boolean>()

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand = wrap(command, profile, recordDenials = true)

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
            recordDenials: Boolean,
        ): SandboxedCommand {
            recordDenialsFlags += recordDenials
            val argv =
                if (securityStandIn != null && command.argv.firstOrNull() == "/usr/bin/security") {
                    listOf(securityStandIn.toString()) + command.argv.drop(1)
                } else {
                    command.argv
                }
            return object : SandboxedCommand {
                override val argv: List<String> = argv
                override val environment: Map<String, String> = command.environment

                override fun denials(): List<SandboxDenial> {
                    denialsReads.incrementAndGet()
                    return denials
                }

                override fun release() {
                    releases.incrementAndGet()
                }
            }
        }
    }

    private fun hostWith(
        home: Path,
        loopHome: Path,
        tmp: Path,
        sandbox: Sandbox,
    ): Host {
        val provider =
            object : SandboxProvider {
                override val kind: String = "seatbelt"

                override fun create(): Sandbox = sandbox
            }
        val env =
            mapOf(
                "HOME" to home.toString(),
                "LOOP_HOME" to loopHome.toString(),
                "TMPDIR" to tmp.toString(),
                "PATH" to "/usr/bin:/bin",
                "USER" to "tester",
            )
        val cache = tmp.parent.resolve("cache").createDirectories()
        return Host(
            env = env,
            launcherProperty = null,
            userHome = home.toString(),
            excludeFromBackup = { Result.success(Unit) },
            excludeCodexHomeFromBackup = { Result.success(Unit) },
            sandboxes = SandboxPlugins.of(listOf(PluginFolder.Found(provider, "test"))),
            hostPathsOverride =
                Result.success(
                    HostPaths(
                        home = home,
                        userTemp = tmp,
                        userCache = cache,
                        keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
                        agentPath = "/usr/bin:/bin",
                    ),
                ),
        )
    }

    private fun script(
        path: Path,
        body: String,
    ): Path {
        path.parent.createDirectories()
        path.writeText(body)
        path.toFile().setExecutable(true)
        return path
    }

    @Test
    fun `successful codex sign in skips reading denials unless --show-denials is passed`() {
        val root = base.toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val tmp = root.resolve("tmp").createDirectories()
        val codex =
            script(
                root.resolve("bin/codex"),
                "#!/bin/sh\nprintf '{\"token\":\"ok\"}' > \"\$CODEX_HOME/auth.json\"\n",
            )
        val noise =
            listOf(
                SandboxDenial("file-read-data", "/Users/me/.CFUserTextEncoding"),
                SandboxDenial("file-read-data", "/Users/me/.CFUserTextEncoding"),
                SandboxDenial("file-write-data", "/dev/tty"),
            )
        val sandbox = RecordingSandbox(noise)
        val host = hostWith(home, loopHome, tmp, sandbox)

        val quiet = LoopCommand(host).test(listOf("sign-in", "codex", "--command", codex.toString()))

        assertEquals(0, quiet.statusCode, quiet.output + quiet.stderr)
        assertEquals(0, sandbox.denialsReads.get(), "should not read denials on clean success")
        assertEquals(1, sandbox.releases.get(), "should release wrapped command")
        assertContains(quiet.output, "Preparing Codex agent home...")
        assertContains(quiet.output, "Signing Codex into its agent home")
        assertContains(quiet.output, "Sandbox denials were not read; run with --show-denials to list them.")
        assertFalse("the sandbox denied" in quiet.stderr, quiet.stderr)

        val verbose = LoopCommand(host).test(listOf("sign-in", "codex", "--show-denials", "--command", codex.toString()))

        assertEquals(0, verbose.statusCode, verbose.output + verbose.stderr)
        assertEquals(1, sandbox.denialsReads.get(), "should read denials when --show-denials is set")
        assertContains(verbose.output, "Codex is already signed in; signing in again.")
        assertFalse("Sandbox denials were not read" in verbose.output, verbose.output)
        assertContains(verbose.stderr, "the sandbox denied file-write-data on /dev/tty.")
        assertContains(verbose.stderr, "the sandbox denied file-read-data on /Users/me/.CFUserTextEncoding (2 times).")
    }

    @Test
    fun `failed codex sign in reads and prints denials`() {
        val root = base.toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val tmp = root.resolve("tmp").createDirectories()
        val codex = script(root.resolve("bin/codex"), "#!/bin/sh\nexit 0\n")
        val sandbox = RecordingSandbox(listOf(SandboxDenial("file-write-create", "/tmp/blocked")))
        val host = hostWith(home, loopHome, tmp, sandbox)

        val result = LoopCommand(host).test(listOf("sign-in", "codex", "--command", codex.toString()))

        assertNotEquals(0, result.statusCode)
        assertEquals(1, sandbox.denialsReads.get(), "should read denials when login file is missing")
        assertContains(result.stderr, "the sandbox denied file-write-create on /tmp/blocked.")
    }

    @Test
    fun `codex sign in exiting non-zero reads and prints denials`() {
        val root = base.toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val tmp = root.resolve("tmp").createDirectories()
        val codex = script(root.resolve("bin/codex"), "#!/bin/sh\nexit 42\n")
        val sandbox = RecordingSandbox(listOf(SandboxDenial("file-read-data", "/tmp/secret")))
        val host = hostWith(home, loopHome, tmp, sandbox)

        val result = LoopCommand(host).test(listOf("sign-in", "codex", "--command", codex.toString()))

        assertEquals(42, result.statusCode)
        assertEquals(1, sandbox.denialsReads.get(), "should read denials on non-zero exit")
        assertContains(result.stderr, "the sandbox denied file-read-data on /tmp/secret.")
        assertContains(result.stderr, "codex login exited with 42.")
    }

    @Test
    fun `codex --status reports unsigned and signed states without running codex`() {
        val root = base.toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val tmp = root.resolve("tmp").createDirectories()
        val sandbox = RecordingSandbox(emptyList())
        val host = hostWith(home, loopHome, tmp, sandbox)

        val before = LoopCommand(host).test(listOf("sign-in", "codex", "--status"))
        assertEquals(1, before.statusCode, before.output + before.stderr)
        assertContains(before.output, "Codex is not signed in. Run `loop sign-in codex`.")

        val agentHome = CodexAgentHome.of(loopHome)
        agentHome.root.createDirectories()
        agentHome.login.writeText("{}")

        val after = LoopCommand(host).test(listOf("sign-in", "codex", "--status"))
        assertEquals(0, after.statusCode, after.output + after.stderr)
        assertContains(after.output, "Codex is signed in in ${agentHome.login}")
        assertEquals(0, sandbox.releases.get(), "status should not launch a sandboxed login")
    }

    @Test
    fun `claude-code --status reports unsigned without creating the agent home`() {
        val root = base.toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val tmp = root.resolve("tmp").createDirectories()
        val sandbox = RecordingSandbox(emptyList())
        val host = hostWith(home, loopHome, tmp, sandbox)

        val result = LoopCommand(host).test(listOf("sign-in", "claude-code", "--status"))

        assertEquals(1, result.statusCode, result.output + result.stderr)
        assertContains(result.output, "Claude Code is not signed in. Run `loop sign-in claude-code`.")
        assertFalse(ClaudeAgentHome.of(loopHome).root.exists(), "status should not create a missing agent home")
    }

    @Test
    fun `claude-code --status reports unsigned when keychain exists without a login item and signed when item exists`() {
        val root = base.toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val tmp = root.resolve("tmp").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)
        agentHome.writeConfig()
        agentHome.keychain.writeText("fake-keychain")
        val stateFile = root.resolve("keychain-mdat.txt")
        val fakeSecurity = fakeSecurityScript(root.resolve("bin/security"), stateFile)
        val sandbox = RecordingSandbox(emptyList(), securityStandIn = fakeSecurity)
        val host = hostWith(home, loopHome, tmp, sandbox)

        val unsigned = LoopCommand(host).test(listOf("sign-in", "claude-code", "--status"))
        assertEquals(1, unsigned.statusCode, unsigned.output + unsigned.stderr)
        assertContains(unsigned.output, "Claude Code is not signed in. Run `loop sign-in claude-code`.")
        assertTrue(sandbox.recordDenialsFlags.all { !it }, "internal security calls should disable denial recording")

        stateFile.writeText("20261207222253")
        val signed = LoopCommand(host).test(listOf("sign-in", "claude-code", "--status"))
        assertEquals(0, signed.statusCode, signed.output + signed.stderr)
        assertContains(signed.output, "Claude Code is signed in in ${agentHome.keychain} (saved 2026-12-07T22:22:53Z).")
    }

    @Test
    fun `claude-code sign in covers --show-denials, re-sign notice, non-zero exit, and failed login check denials`() {
        val root = base.toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val tmp = root.resolve("tmp").createDirectories()
        val stateFile = root.resolve("keychain-mdat.txt")
        val fakeSecurity = fakeSecurityScript(root.resolve("bin/security"), stateFile)
        val denials = listOf(SandboxDenial("file-write-create", "/tmp/claude-denied"))
        val sandbox = RecordingSandbox(denials, securityStandIn = fakeSecurity)
        val host = hostWith(home, loopHome, tmp, sandbox)

        val nowStamp = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)
        val savingClaude =
            script(
                root.resolve("bin/claude-save"),
                "#!/bin/sh\nprintf '%s' \"$(date -u +%Y%m%d%H%M%S)\" > '$stateFile'\n",
            )
        // Pre-seed an older saved login so re-signing triggers the "already signed in" notice.
        val agentHome = ClaudeAgentHome.of(loopHome)
        agentHome.writeConfig()
        agentHome.keychain.writeText("fake-keychain")
        val older = nowStamp.format(Instant.now().minusSeconds(60))
        stateFile.writeText(older)

        val verbose = LoopCommand(host).test(listOf("sign-in", "claude-code", "--show-denials", "--command", savingClaude.toString()))
        assertEquals(0, verbose.statusCode, verbose.output + verbose.stderr)
        assertEquals(1, sandbox.denialsReads.get(), "--show-denials should read denials on success")
        assertContains(verbose.output, "Preparing Claude Code agent home...")
        assertContains(verbose.output, "Claude Code is already signed in (saved ")
        assertContains(verbose.output, "Signing Claude Code into its agent home")
        assertContains(verbose.stderr, "the sandbox denied file-write-create on /tmp/claude-denied.")

        val failingExit = script(root.resolve("bin/claude-exit"), "#!/bin/sh\nexit 7\n")
        val nonZero = LoopCommand(host).test(listOf("sign-in", "claude-code", "--command", failingExit.toString()))
        assertEquals(7, nonZero.statusCode)
        assertEquals(2, sandbox.denialsReads.get(), "non-zero exit should read denials")
        assertContains(nonZero.stderr, "the sandbox denied file-write-create on /tmp/claude-denied.")
        assertContains(nonZero.stderr, "exited with 7.")

        val noSave = script(root.resolve("bin/claude-nosave"), "#!/bin/sh\nexit 0\n")
        stateFile.writeText(older)
        val failedCheck = LoopCommand(host).test(listOf("sign-in", "claude-code", "--command", noSave.toString()))
        assertNotEquals(0, failedCheck.statusCode)
        assertEquals(3, sandbox.denialsReads.get(), "failed login check should read denials")
        assertContains(failedCheck.stderr, "the sandbox denied file-write-create on /tmp/claude-denied.")
    }

    @Test
    fun `agy kept login reads and prints denials even without --show-denials`() {
        val root = base.toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val tmp = root.resolve("tmp").createDirectories()
        val stateFile = root.resolve("agy-mdat.txt")
        val fakeSecurity = fakeSecurityScript(root.resolve("bin/security"), stateFile)
        val denials = listOf(SandboxDenial("file-write-create", "/tmp/agy-kept-denied"))
        val sandbox = RecordingSandbox(denials, securityStandIn = fakeSecurity)
        val host = hostWith(home, loopHome, tmp, sandbox)

        val agyHome = AgyAgentHome.of(loopHome)
        agyHome.writeConfig()
        agyHome.agentKeychain.keychain.writeText("fake-keychain")
        val older = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC).format(Instant.now().minusSeconds(60))
        stateFile.writeText(older)
        val noSaveAgy = script(root.resolve("bin/agy"), "#!/bin/sh\nexit 0\n")

        val result = LoopCommand(host).test(listOf("sign-in", "agy", "--command", noSaveAgy.toString()))

        assertEquals(0, result.statusCode, result.output + result.stderr)
        assertEquals(1, sandbox.denialsReads.get(), "kept login should read and print denials")
        assertContains(result.stderr, "the sandbox denied file-write-create on /tmp/agy-kept-denied.")
        assertContains(result.stderr, "saved no login item")
        assertFalse("Sandbox denials were not read" in result.output, result.output)
    }

    @Test
    fun `claude-code sign in still prints denials when post-login keychain setup fails`() {
        val root = base.toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val tmp = root.resolve("tmp").createDirectories()
        val stateFile = root.resolve("keychain-mdat.txt")
        val fakeSecurity = fakeSecurityScript(root.resolve("bin/security"), stateFile)
        val denials = listOf(SandboxDenial("file-write-create", "/tmp/claude-post-fail"))
        val sandbox = RecordingSandbox(denials, securityStandIn = fakeSecurity)
        val host = hostWith(home, loopHome, tmp, sandbox)

        val agentHome = ClaudeAgentHome.of(loopHome)
        val elsewhere = root.resolve("elsewhere").createDirectories()
        // During login, replace the keychain folder with a symlink so post-login keychainSecurity fails.
        val tamperingClaude =
            script(
                root.resolve("bin/claude-tamper"),
                """
                |#!/bin/sh
                |rm -rf '${agentHome.keychains}'
                |ln -s '$elsewhere' '${agentHome.keychains}'
                |exit 0
                |
                """.trimMargin(),
            )

        val result = LoopCommand(host).test(listOf("sign-in", "claude-code", "--command", tamperingClaude.toString()))

        assertNotEquals(0, result.statusCode)
        assertEquals(1, sandbox.denialsReads.get(), "should read denials before failing on post-login keychain check")
        assertContains(result.stderr, "the sandbox denied file-write-create on /tmp/claude-post-fail.")
        assertTrue(Files.isSymbolicLink(agentHome.keychains))
    }

    private fun fakeSecurityScript(
        path: Path,
        stateFile: Path,
    ): Path =
        script(
            path,
            """
            |#!/bin/sh
            |case "${'$'}1" in
            |  create-keychain)
            |    touch "${'$'}4"
            |    exit 0
            |    ;;
            |  list-keychains|default-keychain|set-keychain-settings|unlock-keychain)
            |    exit 0
            |    ;;
            |  find-generic-password)
            |    if [ -s '$stateFile' ]; then
            |      stamp=${'$'}(cat '$stateFile')
            |      printf 'attributes:\n    "mdat"<timedate>=0x00  "%sZ\\000"\n' "${'$'}stamp"
            |      exit 0
            |    fi
            |    exit 44
            |    ;;
            |esac
            |exit 1
            |
            """.trimMargin(),
        )
}
