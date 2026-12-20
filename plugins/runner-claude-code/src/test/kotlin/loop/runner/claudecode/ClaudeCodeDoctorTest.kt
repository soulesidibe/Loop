package loop.runner.claudecode

import loop.api.FakeRunnerSandbox
import loop.api.RunnerDoctorCheck
import loop.api.RunnerDoctorCheck.Status
import loop.runner.process.RunnerDoctor
import loop.runner.process.SecurityCommand
import loop.runner.process.SecurityOutcome
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * Loop-429: the `loop doctor` checks of the claude-code runner, on a `claude` found on the `PATH` of the agent env and its
 * probes faked, so no test starts Claude Code.
 */
class ClaudeCodeDoctorTest {
    @TempDir
    lateinit var root: Path

    private val bin: Path by lazy { root.resolve("bin").createDirectories() }

    private val loopHome: Path by lazy { root.resolve("loop-home").createDirectories() }

    private val versionEnvs = mutableListOf<Map<String, String>>()

    private val probeEnvs = mutableListOf<Map<String, String>>()

    private val securityCalls = mutableListOf<String>()

    private fun claudeOnPath() =
        bin.resolve("claude").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setPosixFilePermissions(permissions("rwx------"))
        }

    private fun checks(
        sandboxed: Boolean = false,
        authStatus: RunnerDoctor.Probe? = RunnerDoctor.Probe(0, """{"loggedIn": true}""", ""),
        loginFound: Boolean = true,
        ownerGit: AgentGitConfig = AgentGitConfig("Owner", "owner@example.com"),
        agentEnv: Map<String, String> = emptyMap(),
        readHome: List<Path> = emptyList(),
    ): List<RunnerDoctorCheck> {
        val env = mapOf("PATH" to bin.toString(), "HOME" to root.toString())
        val security = { _: loop.runner.process.AgentHome ->
            SecurityCommand { args ->
                securityCalls += args.first()
                when (args.first()) {
                    "find-generic-password" -> if (loginFound) SecurityOutcome(0, "attributes:\n") else SecurityOutcome(44, "not found")
                    else -> SecurityOutcome(0, "")
                }
            }
        }
        return ClaudeCodeDoctor(
            ClaudeCodeSettings.of(mapOf("command" to "claude")),
            env + agentEnv,
            if (sandboxed) FakeRunnerSandbox(loopHome, readHome = readHome) else null,
            env,
            probe = { _, probeEnv ->
                probeEnvs += probeEnv
                authStatus
            },
            versionProbe = { _, versionEnv ->
                versionEnvs += versionEnv
                VersionProbe.Ran(0, "${ClaudeCodeSettings.PINNED_VERSION} (Claude Code)\n")
            },
            security = security,
            ownerGit = { ownerGit },
        ).checks()
    }

    private fun agentKeychain() {
        val keychain = ClaudeAgentHome.of(loopHome).agentKeychain.keychain
        keychain.parent.createDirectories()
        keychain.writeText("stand in")
    }

    @Test
    fun `claude --version and claude auth status run with the env every Claude Code process gets`() {
        claudeOnPath()

        val checks = checks()

        assertEquals(listOf(Status.OK, Status.OK, Status.OK), checks.map { it.status }, checks.toString())
        val loopEnv = ClaudeCodeSettings.LOOP_ENV.entries
        assertTrue(versionEnvs.single().entries.containsAll(loopEnv), versionEnvs.toString())
        assertTrue(probeEnvs.single().entries.containsAll(loopEnv), probeEnvs.toString())
    }

    @Test
    fun `under seatbelt the agent keychain is unlocked and its login item found, and claude auth status never runs`() {
        claudeOnPath()
        agentKeychain()

        val signIn = checks(sandboxed = true)[2]

        assertEquals(Status.OK, signIn.status, signIn.toString())
        assertEquals("signed in in the agent home ${ClaudeAgentHome.of(loopHome).root}", signIn.found)
        assertEquals(listOf("unlock-keychain", "find-generic-password"), securityCalls)
        assertTrue(probeEnvs.isEmpty(), "the user's own login is not the one checked")
    }

    @Test
    fun `under seatbelt a keychain with no login item fails, stating its fix once`() {
        claudeOnPath()
        agentKeychain()

        val signIn = checks(sandboxed = true, loginFound = false)[2]

        assertEquals(Status.FAIL, signIn.status)
        assertEquals("run loop sign-in claude-code", signIn.fix)
        assertEquals(
            "Claude Code is not signed in in its agent keychain ${ClaudeAgentHome.of(loopHome).agentKeychain.keychain}",
            signIn.found,
        )
        assertFalse("sign-in" in signIn.found, "the fix is stated in the found text too: ${signIn.found}")
    }

    @Test
    fun `under seatbelt a missing agent keychain fails naming loop sign-in`() {
        claudeOnPath()

        val signIn = checks(sandboxed = true)[2]

        assertEquals(Status.FAIL, signIn.status)
        assertEquals("run loop sign-in claude-code", signIn.fix)
        assertTrue(signIn.found.startsWith("Claude Code has no agent keychain at "), signIn.found)
    }

    @Test
    fun `claude auth status that does not run or gives no loggedIn field leaves the sign in not checked, a warning`() {
        claudeOnPath()

        val notRun = checks(authStatus = null)[2]
        val noField = checks(authStatus = RunnerDoctor.Probe(1, "Error: something", ""))[2]

        assertEquals(Status.WARN, notRun.status)
        assertEquals("sign in not checked: claude auth status did not run or did not end in time", notRun.found)
        assertEquals(Status.WARN, noField.status)
        assertEquals("sign in not checked: claude auth status exited 1 with no loggedIn field", noField.found)
        assertEquals("run claude auth status and sign in if it says so", noField.fix)
    }

    @Test
    fun `Loop-534 under seatbelt the agent's git identity is OK when the owner's global config has a name and an email`() {
        claudeOnPath()
        agentKeychain()

        val git = checks(sandboxed = true).last()

        assertEquals(ClaudeCodeDoctor.GIT_IDENTITY, git.name)
        assertEquals(Status.OK, git.status, git.toString())
    }

    @Test
    fun `Loop-534 under seatbelt doctor warns that agent commits need the owner's user name and email`() {
        claudeOnPath()
        agentKeychain()

        val neither = checks(sandboxed = true, ownerGit = AgentGitConfig(null, null)).last()
        val noEmail = checks(sandboxed = true, ownerGit = AgentGitConfig("Owner", null)).last()

        assertEquals(ClaudeCodeDoctor.GIT_IDENTITY, neither.name)
        assertEquals(Status.WARN, neither.status, neither.toString())
        assertTrue("user.name" in neither.found && "user.email" in neither.found, neither.found)
        assertTrue("agent commits" in neither.found, neither.found)
        assertEquals(Status.WARN, noEmail.status, noEmail.toString())
        assertTrue("user.email" in noEmail.found && "user.name" !in noEmail.found, noEmail.found)
        assertTrue("git config --global user.email" in noEmail.fix.orEmpty(), noEmail.fix)
    }

    @Test
    fun `Loop-534 no git identity check without a sandbox, or when the workflow sets GIT_CONFIG_GLOBAL or opens the gitconfig`() {
        claudeOnPath()
        agentKeychain()
        val none = AgentGitConfig(null, null)

        val unsandboxed = checks(ownerGit = none)
        val ownConfig = checks(sandboxed = true, ownerGit = none, agentEnv = mapOf("GIT_CONFIG_GLOBAL" to "/dev/null"))
        val opened = checks(sandboxed = true, ownerGit = none, readHome = listOf(root.resolve(".gitconfig")))

        listOf(unsandboxed, ownConfig, opened).forEach { checks ->
            assertTrue(checks.none { it.name == ClaudeCodeDoctor.GIT_IDENTITY }, checks.toString())
        }
    }
}
