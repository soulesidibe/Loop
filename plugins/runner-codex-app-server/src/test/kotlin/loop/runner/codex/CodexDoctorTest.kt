package loop.runner.codex

import loop.api.FakeRunnerSandbox
import loop.api.RunnerDoctorCheck
import loop.api.RunnerDoctorCheck.Status
import loop.runner.codex.protocol.CodexCliVersion
import loop.runner.process.RunnerDoctor
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * Loop-429: the `loop doctor` checks of the codex-app-server runner, on a CLI found on the `PATH` of the agent env and its
 * probes faked, so no test starts Codex.
 */
class CodexDoctorTest {
    @TempDir
    lateinit var root: Path

    private val bin: Path by lazy { root.resolve("bin").createDirectories() }

    private val loopHome: Path by lazy { root.resolve("loop-home").createDirectories() }

    private val probes = mutableListOf<List<String>>()

    @AfterTest
    fun readable() {
        val home = CodexAgentHome.of(loopHome).root
        if (Files.isDirectory(home)) home.setPosixFilePermissions(permissions("rwx------"))
    }

    private fun onPath(name: String) =
        bin.resolve(name).apply {
            writeText("#!/bin/sh\nexit 0\n")
            setPosixFilePermissions(permissions("rwx------"))
        }

    private fun checks(
        command: String = "codex app-server",
        sandboxed: Boolean = false,
        version: String = "codex-cli ${CodexCliVersion.PINNED}",
        loginStatus: RunnerDoctor.Probe? = RunnerDoctor.Probe(0, "Logged in using ChatGPT", ""),
    ): List<RunnerDoctorCheck> =
        CodexDoctor(
            CodexAppServerSettings.of(mapOf("command" to command)),
            mapOf("PATH" to bin.toString()),
            if (sandboxed) FakeRunnerSandbox(loopHome) else null,
            probe = { argv, _ ->
                probes += argv.drop(1)
                if ("--version" in argv) RunnerDoctor.Probe(0, version, "") else loginStatus
            },
        ).checks()

    @Test
    fun `a wrapper command is found, and its version and sign in are warned about, never probed`() {
        onPath("npx")

        val checks = checks(command = "npx codex app-server")

        assertEquals(listOf(Status.OK, Status.WARN, Status.WARN), checks.map { it.status }, checks.toString())
        assertEquals(listOf(RunnerDoctor.CLI, RunnerDoctor.VERSION, RunnerDoctor.SIGN_IN), checks.map { it.name })
        assertEquals(
            "version not checked: npx is a wrapper, not codex, and doctor cannot check the version of the codex it starts",
            checks[1].found,
        )
        assertEquals(
            "sign in not checked: npx is a wrapper, not codex, and doctor cannot check the sign in of the codex it starts",
            checks[2].found,
        )
        assertEquals(emptyList(), probes, "npx --version or npx login status ran")
    }

    @Test
    fun `under seatbelt a wrapper command still gets the agent home's login checked`() {
        onPath("npx")

        val checks = checks(command = "npx codex app-server", sandboxed = true)

        assertEquals(listOf(Status.OK, Status.WARN, Status.FAIL), checks.map { it.status }, checks.toString())
        assertEquals("run ${CodexAgentHome.SIGN_IN_COMMAND}", checks[2].fix)
    }

    @Test
    fun `an agent home whose entries cannot be read fails the sign in, even with auth json there`() {
        onPath("codex")
        val home = CodexAgentHome.of(loopHome)
        home.root.createDirectories()
        home.login.writeText("{}")
        home.root.setPosixFilePermissions(permissions("-wx------"))

        val signIn = checks(sandboxed = true)[2]

        assertEquals(Status.FAIL, signIn.status, signIn.toString())
        assertTrue(signIn.found.startsWith("cannot read the Codex agent home ${home.root}"), signIn.found)
        assertEquals("run ${CodexAgentHome.SIGN_IN_COMMAND}", signIn.fix)
    }

    @Test
    fun `codex of another major fails its version line`() {
        onPath("codex")

        val version = checks(version = "codex-cli 99.1.0")[1]

        assertEquals(Status.FAIL, version.status)
        val major = CodexCliVersion.PINNED.substringBefore('.')
        assertEquals("codex 99.1.0 is not of the pinned major version $major (codex-cli ${CodexCliVersion.PINNED})", version.found)
    }

    @Test
    fun `codex login status that does not run or exits with no verdict leaves the sign in not checked, a warning`() {
        onPath("codex")

        val notRun = checks(loginStatus = null)[2]
        val unknown = checks(loginStatus = RunnerDoctor.Probe(2, "", "error: config.toml is invalid"))[2]

        assertEquals(Status.WARN, notRun.status)
        assertEquals("sign in not checked: codex login status did not run or did not end in time", notRun.found)
        assertEquals(Status.WARN, unknown.status)
        assertEquals("sign in not checked: codex login status exited 2", unknown.found)
        assertEquals("run codex login status and sign in if it says so", unknown.fix)
    }
}
