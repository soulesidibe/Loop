package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.IsolatedGit
import loop.core.sandbox.CheckSandbox
import loop.core.verify.CheckProcess
import loop.core.verify.CheckResult
import loop.core.verify.CoreCheckRunner
import loop.core.workflow.CheckConfig
import loop.runner.claudecode.PreflightResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Guard that runs a representative slice of Loop's own Gradle build inside the real Seatbelt check profile built by
 * [checkSandboxFor] from a workflow matching Loop's own sandbox configuration.
 *
 * The test home intentionally contains `.gitconfig`, `.config/git/config`, `.config/git/ignore`, and
 * `.config/git/attributes` (all denied by the check profile), and the slice runs twice in separate checks so the
 * second check reuses the configuration cache after the first check's `TMPDIR` has been deleted. Skipped per push when
 * `LOOP_SEATBELT_EXCLUDE_GRADLE=1` is set and run nightly in `seatbelt-simulator.yml`, and skipped off macOS or inside
 * an outer sandbox like the other real Seatbelt tests.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
@DisabledIfEnvironmentVariable(
    named = "LOOP_SEATBELT_EXCLUDE_GRADLE",
    matches = "1",
    disabledReason = "Nested Gradle check-profile guard runs in seatbelt-simulator.yml instead of per push",
)
class CheckBuildSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var workspace: Path
    private lateinit var hostGradle: Path
    private lateinit var javaHome: Path
    private lateinit var checks: CheckSandbox
    private lateinit var runner: CoreCheckRunner
    private lateinit var env: Map<String, String>
    private lateinit var logHold: RealSeatbelt.LogHold

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(CheckBuildSeatbeltTest::class.java)
        root = Files.createTempDirectory(Path.of("/private/tmp"), "check-build-guard-").toRealPath()
        home = root.resolve("home").createDirectories()
        // Populate git global config files inside the closed home so any unisolated git read fails with EPERM.
        home.resolve(".gitconfig").writeText("[user]\n\tname = Owner\n\temail = owner@example.com\n")
        val gitConfigDir = home.resolve(".config/git").createDirectories()
        gitConfigDir.resolve("config").writeText("[core]\n\tautocrlf = false\n")
        gitConfigDir.resolve("ignore").writeText("*.ignored-by-owner\n")
        gitConfigDir.resolve("attributes").writeText("*.txt text\n")

        hostGradle = Path.of(System.getenv("GRADLE_USER_HOME") ?: "${System.getProperty("user.home")}/.gradle").toRealPath()
        javaHome = Path.of(System.getProperty("java.home")).toRealPath()
        val repoRoot = Path.of(checkNotNull(System.getProperty("loop.rootWorkflow"))).toRealPath().parent
        val project = root.resolve("project").createDirectories()
        val workspaces = project.resolve("workspaces").createDirectories()
        workspace = workspaces.resolve("Check-1")
        IsolatedGit.run(workspaces, "clone", "-q", repoRoot.toString(), workspace.toString(), identity = false, timeoutSeconds = 120)

        val workflowFile =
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
                    |    GRADLE_USER_HOME: $hostGradle
                    |  writable:
                    |    - $hostGradle
                    |  read_only:
                    |    - $hostGradle/init.d
                    |    - $hostGradle/init.gradle
                    |    - $hostGradle/init.gradle.kts
                    |    - $hostGradle/gradle.properties
                    |---
                    |Work on {{ issue.identifier }}
                    """.trimMargin(),
                )
            }
        val user = System.getProperty("user.name")
        env =
            mapOf(
                "HOME" to home.toString(),
                "PATH" to (System.getenv("PATH") ?: "/usr/bin:/bin:/usr/sbin:/sbin"),
                "JAVA_HOME" to javaHome.toString(),
                "LOOP_HOME" to home.resolve(".loop").toString(),
                "USER" to user,
                "LOGNAME" to user,
                "LANG" to "en_US.UTF-8",
            )
        val host = Host(env = env, launcherProperty = null, userHome = home.toString(), runnerPreflight = { PreflightResult() })
        val workflow = host.workflowLoader().load(workflowFile).getOrThrow()
        checks = checkNotNull(checkSandboxFor(workflow, host)).getOrThrow()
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
    fun `representative Loop Gradle build slice passes in the check profile across configuration cache reuse with closed git config`() {
        val gradleCommand =
            "./gradlew --no-daemon --offline " +
                "-Dorg.gradle.java.home='$javaHome' " +
                "-Pkotlin.compiler.execution.strategy=in-process " +
                ":cli:generateBuildInfo " +
                ":spec-core:test --rerun --tests 'loop.core.verify.WorkspaceGitTest' " +
                "--tests 'loop.core.delivery.PullRequestDeliveryTest' " +
                ":plugins:runner-acp:test --rerun --tests 'loop.runner.acp.ProtectedRootsCheckTest' " +
                ":cli:test --rerun --tests 'loop.cli.BuildInfoTest' --tests 'loop.cli.OwnWorkflowTest' " +
                "--tests 'loop.cli.RunCommandTest.store lives under LOOP_HOME*' " +
                "--tests 'loop.cli.ClaudeCodeRunCommandTest.m3-12 two hard limit rotations*'"

        // Check 1 stores the configuration cache under its own loop-check-* TMPDIR, which CoreCheckRunner deletes at exit.
        val first = runCheck(gradleCommand)
        assertNull(first.couldNotRun, describe(first))
        assertTrue(first.passed, "first check (cold configuration cache) failed: ${describe(first)}")
        val buildInfo = workspace.resolve("cli/build/build-info/build-info.properties").readText()
        assertFalse("version=unknown" in buildInfo, "GitVersionSource fell back to unknown: $buildInfo")

        // Check 2 reuses the configuration cache under a new TMPDIR after check 1's TMPDIR is gone.
        val second = runCheck(gradleCommand)
        assertNull(second.couldNotRun, describe(second))
        assertTrue(second.passed, "second check (reused configuration cache) failed: ${describe(second)}")
        assertTrue(
            "Reusing configuration cache." in second.output || "Configuration cache entry reused." in second.output,
            "second check did not reuse the configuration cache: ${describe(second)}",
        )
    }

    private fun runCheck(script: String): CheckResult =
        runBlocking {
            runner.run(CheckConfig.Command(script, timeoutMs = TIMEOUT_MS), workspace, env, CheckProcess.CHECK)
        }

    private fun describe(result: CheckResult): String =
        "exit ${result.exitCode}, could not run: ${result.couldNotRun}, output tail:\n${result.output.takeLast(MAX_SHOWN)}"

    private companion object {
        const val TIMEOUT_MS = 600_000L
        const val MAX_SHOWN = 4_000
    }
}
