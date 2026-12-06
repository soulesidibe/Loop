package loop.cli

import kotlinx.coroutines.runBlocking
import loop.core.verify.CheckProcess
import loop.core.verify.CheckResult
import loop.core.verify.CoreCheckRunner
import loop.core.workflow.CheckConfig
import loop.runner.claudecode.PreflightResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-39: a check under a real `sandbox-exec`, whose workflow gives the sandboxed processes their own Gradle user home
 * through `sandbox.env` and lists it in `sandbox.writable`. The workflow is loaded and the check sandbox built the way
 * `loop run` does ([checkSandboxFor]), with a temporary `HOME` that holds both Gradle user homes, never the owner's. The
 * check writes in its own copy, and neither in that home's `.gradle/caches`, which the operator's own builds would run,
 * nor in the `daemon` folder of its copy. Skips off macOS and inside an outer sandbox, like the other real Seatbelt
 * cases. No keychain is made, read or listed.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class SandboxEnvSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var workspace: Path
    private lateinit var runner: CoreCheckRunner
    private lateinit var env: Map<String, String>
    private lateinit var logHold: RealSeatbelt.LogHold

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(SandboxEnvSeatbeltTest::class.java)
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "sandbox-env-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        home.resolve(".gradle/caches").createDirectories()
        home.resolve(".gradle-loop/daemon").createDirectories()
        val project = root.resolve("project").createDirectories()
        workspace = project.resolve("workspaces/Probe-1").createDirectories()
        val file =
            project.resolve("WORKFLOW.md").also {
                it.writeText(
                    """
                    |---
                    |tracker:
                    |  kind: files
                    |workspace:
                    |  root: ./workspaces
                    |  git: clone
                    |runner:
                    |  kind: command
                    |runners:
                    |  command:
                    |    command: ./agent.sh
                    |sandbox:
                    |  kind: seatbelt
                    |  env:
                    |    GRADLE_USER_HOME: ~/.gradle-loop
                    |  writable:
                    |    - ~/.gradle-loop
                    |---
                    |Work on {{ issue.identifier }}
                    """.trimMargin(),
                )
            }
        val user = System.getProperty("user.name")
        env =
            mapOf(
                "HOME" to home.toString(),
                "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin",
                "LOOP_HOME" to home.resolve(".loop").toString(),
                "USER" to user,
                "LOGNAME" to user,
                "LANG" to "en_US.UTF-8",
            )
        val host = Host(env = env, launcherProperty = null, userHome = home.toString(), runnerPreflight = { PreflightResult() })
        val workflow = host.workflowLoader().load(file).getOrThrow()
        val checks = checkNotNull(checkSandboxFor(workflow, host)).getOrThrow()
        runner = CoreCheckRunner(sandbox = Result.success(checks))
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::root.isInitialized) root.toFile().deleteRecursively()
        } finally {
            if (::logHold.isInitialized) logHold.release()
        }
    }

    @Test
    fun `a check writes in the Gradle user home sandbox env gives it, a folder of writable`() {
        val result =
            check(
                "test \"${'$'}GRADLE_USER_HOME\" = '${home.resolve(".gradle-loop")}' && echo built > \"${'$'}GRADLE_USER_HOME/built.txt\"",
            )

        assertTrue(result.passed, describe(result))
        assertEquals("built\n", home.resolve(".gradle-loop/built.txt").readText())
    }

    @Test
    fun `a check can write neither in the home's own Gradle caches nor in the daemon folder of its copy`() {
        val caches = home.resolve(".gradle/caches/planted.txt")
        val daemon = home.resolve(".gradle-loop/daemon/planted.txt")

        val result = check("echo planted > '$caches'; echo planted > '$daemon'; test -e '$caches' || test -e '$daemon'")

        assertNull(result.couldNotRun, describe(result))
        assertFalse(result.passed, describe(result))
        // The shell's own error, so a folder that is missing cannot pass for the sandbox's refusal.
        assertTrue("$caches: Operation not permitted" in result.output, describe(result))
        assertTrue("$daemon: Operation not permitted" in result.output, describe(result))
        assertFalse(caches.exists(), "the check wrote in the home's Gradle caches: ${describe(result)}")
        assertFalse(daemon.exists(), "the check wrote in the daemon folder of its copy: ${describe(result)}")
    }

    private fun check(script: String): CheckResult {
        val result = runBlocking { runner.run(CheckConfig.Command(script, timeoutMs = TIMEOUT_MS), workspace, env, CheckProcess.CHECK) }
        println("check: $script\n  ${describe(result)}")
        return result
    }

    private fun describe(result: CheckResult): String =
        "exit ${result.exitCode}, could not run: ${result.couldNotRun}, output: ${result.output.take(MAX_SHOWN)}, " +
            "denials: ${result.sandbox?.denials.orEmpty().take(MAX_DENIALS_SHOWN).joinToString("; ") { "${it.operation} ${it.target}" }}"

    private companion object {
        const val TIMEOUT_MS = 60_000L
        const val MAX_SHOWN = 2_000
        const val MAX_DENIALS_SHOWN = 20
    }
}
