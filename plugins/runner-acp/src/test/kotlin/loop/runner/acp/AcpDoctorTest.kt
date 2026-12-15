package loop.runner.acp

import loop.api.AgentEnvPolicy
import loop.api.FakeRunnerSandbox
import loop.api.RunnerDoctorCheck
import loop.api.RunnerDoctorCheck.Status
import loop.runner.process.AgentHome
import loop.runner.process.SecurityCommand
import loop.runner.process.SecurityOutcome
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * r1-10: the `loop doctor` checks of the acp runner, on an `agy` found on the `PATH` of the agent env and the probes of
 * [AgyPreflight] faked, so no test starts agy. Only `--version` and `models` ever run, never a session.
 */
class AcpDoctorTest {
    @TempDir
    lateinit var bin: Path

    private val probes = mutableListOf<List<String>>()

    private val securityCalls = mutableListOf<String>()

    private val loopHome: Path by lazy { bin.resolve("loop-home").createDirectories() }

    private fun agyOnPath() =
        bin.resolve("agy").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setPosixFilePermissions(permissions("rwx------"))
        }

    private fun checks(
        config: Map<String, Any?> = mapOf("command" to "agy acp", "preset" to "agy", "model" to "gemini-4-neon-high"),
        version: String = AcpSettings.PINNED_AGY_VERSION,
        models: AgyPreflight.ProbeOutput? = AgyPreflight.ProbeOutput(0, "gemini-4-neon-high  Gemini 4 Neon\n", ""),
        sandboxed: Boolean = false,
        loginFound: Boolean = true,
    ): List<RunnerDoctorCheck> {
        val env = AgentEnvPolicy(hostEnv = mapOf("PATH" to bin.toString(), "GEMINI_API_KEY" to "k"), emptySet(), emptyMap())
        val settings = AcpSettings.of(config)
        val preflight =
            AgyPreflight(settings.command, settings.model, env.hostEnv, runProbe = { argv, _, _ ->
                probes += argv.drop(1)
                if ("--version" in argv) AgyPreflight.ProbeOutput(0, "$version\n", "") else models
            })
        val security = { _: AgentHome ->
            SecurityCommand { args ->
                securityCalls += args.first()
                when (args.first()) {
                    "find-generic-password" -> if (loginFound) SecurityOutcome(0, "attributes:\n") else SecurityOutcome(44, "not found")
                    else -> SecurityOutcome(0, "")
                }
            }
        }
        val sandbox = if (sandboxed) FakeRunnerSandbox(loopHome) else null
        return AcpDoctor(settings, env.hostEnv, sandbox, env.hostEnv, preflight, security).checks()
    }

    @Test
    fun `a signed in agy of the pinned major passes, with agy models as the only sign in probe`() {
        agyOnPath()

        val checks = checks()

        assertEquals(listOf(Status.OK, Status.OK, Status.OK), checks.map { it.status }, checks.toString())
        assertEquals("agy ${AcpSettings.PINNED_AGY_VERSION}, pinned major 1", checks[1].found)
        assertEquals(listOf(listOf("--version"), listOf("models")), probes)
    }

    @Test
    fun `agy not signed in fails naming agy --login`() {
        agyOnPath()

        val signIn = checks(models = AgyPreflight.ProbeOutput(1, "", "Error: not logged in\n"))[2]

        assertEquals(Status.FAIL, signIn.status)
        assertEquals("run agy --login", signIn.fix)
    }

    @Test
    fun `agy of another major fails its version line`() {
        agyOnPath()

        val version = checks(version = "2.0.0")[1]

        assertEquals(Status.FAIL, version.status)
        assertEquals("agy 2.0.0 is not of the pinned major version 1 (pinned ${AcpSettings.PINNED_AGY_VERSION})", version.found)
    }

    @Test
    fun `a missing agy fails with only its cli line`() {
        val checks = checks()

        assertEquals(1, checks.size, checks.toString())
        assertEquals(Status.FAIL, checks.single().status)
        assertEquals("agy is not found on the PATH Loop gives agents", checks.single().found)
    }

    @Test
    fun `an ACP agent with no preset has no sign in probe, a warning, and no model turn`() {
        bin.resolve("my-agent").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setPosixFilePermissions(permissions("rwx------"))
        }

        val checks = checks(config = mapOf("command" to "my-agent --acp", "strict_mcp" to false))

        assertEquals(listOf(Status.OK, Status.WARN), checks.map { it.status }, checks.toString())
        assertEquals("sign in not checked: an ACP agent with no preset offers Loop no sign in probe", checks[1].found)
        assertEquals(emptyList(), probes)
    }

    @Test
    fun `the agy models line echoed in the sign in line is cut`() {
        agyOnPath()
        val long = "x".repeat(500)

        val signIn = checks(models = AgyPreflight.ProbeOutput(1, "", "Error: $long\n"))[2]

        assertEquals(Status.WARN, signIn.status)
        assertTrue(signIn.found.length < 300, signIn.found)
        assertTrue(signIn.found.endsWith("...)"), signIn.found)
    }

    @Test
    fun `agy models that does not run in time or exits with no login hint leaves the sign in not checked, a warning`() {
        agyOnPath()

        val notRun = checks(models = null)[2]
        val unknown = checks(models = AgyPreflight.ProbeOutput(3, "", "Error: disk full\n"))[2]

        assertEquals(Status.WARN, notRun.status)
        assertEquals("sign in not checked: agy models did not run in time", notRun.found)
        assertEquals(Status.WARN, unknown.status)
        assertEquals("sign in not checked: agy models exited 3 (Error: disk full)", unknown.found)
        assertEquals("run agy models and sign in with agy --login if it says so", unknown.fix)
    }

    @Test
    fun `under seatbelt the agent keychain is unlocked and agy's login item found, and agy models never runs`() {
        agyOnPath()
        val home = AgyAgentHome.of(loopHome)
        home.agentKeychain.keychain.parent
            .createDirectories()
        home.agentKeychain.keychain.writeText("stand in")

        val signedIn = checks(sandboxed = true)[2]

        assertEquals(Status.OK, signedIn.status, signedIn.toString())
        assertEquals("signed in in the agent home ${home.root}", signedIn.found)
        assertEquals(listOf("unlock-keychain", "find-generic-password"), securityCalls)
        assertEquals(listOf(listOf("--version")), probes, "the user's own login is not the one checked")

        val signedOut = checks(sandboxed = true, loginFound = false)[2]

        assertEquals(Status.FAIL, signedOut.status)
        assertEquals("run ${home.signInCommand}", signedOut.fix)
        assertEquals("agy is not signed in in its agent keychain ${home.agentKeychain.keychain}", signedOut.found)
    }
}
