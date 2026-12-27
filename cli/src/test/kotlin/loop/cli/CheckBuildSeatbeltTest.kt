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
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Opt-in guard that runs a representative slice of Loop's own Gradle build inside the real Seatbelt check profile built
 * by [checkSandboxFor] from a workflow matching Loop's own sandbox configuration.
 *
 * Note: this test clones committed `HEAD` of the repository into an isolated workspace so the nested Gradle build never
 * writes to the outer checkout's `.gradle/` or `build/` folders. Local uncommitted changes are not tested by it.
 *
 * The test home intentionally contains `.gitconfig`, `.config/git/config`, `.config/git/ignore`, and
 * `.config/git/attributes` (all denied by the check profile), and the slice runs twice in separate checks so the
 * second check reuses the configuration cache after the first check's `TMPDIR` has been deleted.
 *
 * Opt in by setting `LOOP_SEATBELT_GRADLE=1` (used by the nightly `seatbelt-gradle` job in `seatbelt-simulator.yml`),
 * so local macOS `./gradlew build` runs stay fast. Always run it as its own invocation
 * (`LOOP_SEATBELT_GRADLE=1 ./gradlew :cli:test --tests 'loop.cli.CheckBuildSeatbeltTest'`) rather than under a
 * parallel `./gradlew build`, so other modules do not compile and test alongside the nested Gradle build. Also skipped
 * when `LOOP_SEATBELT_EXCLUDE_GRADLE=1` is set, off macOS, or inside an outer sandbox like the other real Seatbelt
 * tests.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
@EnabledIfEnvironmentVariable(
    named = "LOOP_SEATBELT_GRADLE",
    matches = "1",
    disabledReason = "Opt-in nested Gradle check-profile guard; set LOOP_SEATBELT_GRADLE=1 or run seatbelt-simulator.yml",
)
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
        println("CheckBuildSeatbeltTest: cloning committed HEAD of $repoRoot (uncommitted changes are not included)")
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
            buildString {
                append("./gradlew --no-daemon --offline --console=plain ")
                append("-Dorg.gradle.java.home='$javaHome' ")
                append("-Pkotlin.compiler.execution.strategy=in-process ")
                append(":cli:generateBuildInfo ")
                SLICE_TARGETS.groupBy { it.task }.forEach { (task, targets) ->
                    append("$task --rerun ")
                    targets.forEach { target -> append("--tests '${target.filter}' ") }
                }
            }.trim()

        // Check 1 stores the configuration cache under its own loop-check-* TMPDIR, which CoreCheckRunner deletes at exit.
        val first = runCheck("first", gradleCommand)
        assertNull(first.result.couldNotRun, describe(first))
        assertTrue(first.result.passed, "first check (cold configuration cache) failed: ${describe(first)}")
        assertAllTargetsPassed("first check", first)
        val buildInfo = workspace.resolve("cli/build/build-info/build-info.properties").readText()
        assertFalse("version=unknown" in buildInfo, "GitVersionSource fell back to unknown: $buildInfo")

        // Check 2 reuses the configuration cache under a new TMPDIR after check 1's TMPDIR is gone.
        val second = runCheck("second", gradleCommand)
        assertNull(second.result.couldNotRun, describe(second))
        assertTrue(second.result.passed, "second check (reused configuration cache) failed: ${describe(second)}")
        assertAllTargetsPassed("second check", second)
        assertTrue(
            "Reusing configuration cache." in second.output || "Configuration cache entry reused." in second.output,
            "second check did not reuse the configuration cache: ${describe(second)}",
        )
    }

    private fun assertAllTargetsPassed(
        label: String,
        run: LoggedCheck,
    ) {
        SLICE_TARGETS.forEach { target ->
            assertTrue(
                target.matchedIn(run.output),
                "$label did not run expected test '${target.expectedDescription}' (filter '${target.filter}'): ${describe(run)}",
            )
        }
    }

    private fun runCheck(
        label: String,
        script: String,
    ): LoggedCheck {
        // Redirect Gradle's plain-console stream to a gitignored log file inside the workspace so a timeout still
        // leaves the live tail on disk for diagnosis.
        val logFile = workspace.resolve("build").createDirectories().resolve("check-guard-$label.log")
        Files.deleteIfExists(logFile)
        val loggedScript = "$script > '$logFile' 2>&1"
        val result =
            runBlocking {
                runner.run(CheckConfig.Command(loggedScript, timeoutMs = TIMEOUT_MS), workspace, env, CheckProcess.CHECK)
            }
        val output = if (logFile.exists()) logFile.readText() else result.output
        return LoggedCheck(result, output)
    }

    private fun describe(run: LoggedCheck): String =
        "exit ${run.result.exitCode}, could not run: ${run.result.couldNotRun}, output tail:\n${run.output.takeLast(MAX_SHOWN)}"

    private data class LoggedCheck(
        val result: CheckResult,
        val output: String,
    )

    private data class SliceTarget(
        val task: String,
        val className: String,
        val methodName: String? = null,
    ) {
        val filter: String
            get() = if (methodName == null) className else "$className.$methodName"

        val expectedDescription: String
            get() {
                val simpleClass = className.substringAfterLast('.')
                return if (methodName == null) "$simpleClass > *() PASSED" else "$simpleClass > $methodName() PASSED"
            }

        fun matchedIn(output: String): Boolean {
            val simpleClass = className.substringAfterLast('.')
            return if (methodName == null) {
                output.lineSequence().any { it.startsWith("$simpleClass > ") && it.endsWith("() PASSED") }
            } else {
                "$simpleClass > $methodName() PASSED" in output
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 600_000L
        const val MAX_SHOWN = 4_000

        /**
         * Representative targets across all three modules that failed inside the check profile. Each entry declares the
         * class and optional method once; both the Gradle `--tests` filter and the `PASSED` check derive from it so a
         * rename fails explicitly without repeating test names. `ProtectedRootsCheckTest` runs as a whole class so its
         * default-env cases exercise the closed Seatbelt `HOME` directly. The Swift package classes run whole for the same
         * reason, each with one method that calls git, since any passing test of a class satisfies its class target.
         */
        val SLICE_TARGETS: List<SliceTarget> =
            listOf(
                SliceTarget(
                    task = ":spec-core:test",
                    className = "loop.core.verify.WorkspaceGitTest",
                    methodName = "bl-136 the work tree fingerprint follows tracked and untracked files and ignores what git ignores",
                ),
                SliceTarget(
                    task = ":spec-core:test",
                    className = "loop.core.delivery.PullRequestDeliveryTest",
                    methodName = "the fingerprint of a clean git work tree names its commit, any uncommitted change does not",
                ),
                SliceTarget(
                    task = ":spec-core:test",
                    className = "loop.core.broker.BrokerSocketTest",
                    methodName = "a base whose socket path would not fit creates no folder there",
                ),
                SliceTarget(
                    task = ":spec-core:test",
                    className = "loop.core.workspace.SwiftPackageCopiesTest",
                ),
                SliceTarget(
                    task = ":spec-core:test",
                    className = "loop.core.workspace.SwiftPackageCopiesTest",
                    methodName = "two pins give two bare copies and a gitconfig, and a second prepare downloads nothing",
                ),
                SliceTarget(
                    task = ":spec-core:test",
                    className = "loop.core.orchestrator.SwiftPackageCopiesOrchestratorTest",
                ),
                SliceTarget(
                    task = ":spec-core:test",
                    className = "loop.core.orchestrator.SwiftPackageCopiesOrchestratorTest",
                    methodName = "mirrors base-branch Package resolved pins and records swift_package_copy event",
                ),
                SliceTarget(
                    task = ":plugins:runner-acp:test",
                    className = "loop.runner.acp.ProtectedRootsCheckTest",
                ),
                SliceTarget(
                    task = ":cli:test",
                    className = "loop.cli.BuildInfoTest",
                    methodName = "a run through the installed launcher records the installed version on its attempt",
                ),
                SliceTarget(
                    task = ":cli:test",
                    className = "loop.cli.OwnWorkflowTest",
                    methodName = "git ignores the result file and nothing else under the loop folder (m2-15)",
                ),
                SliceTarget(
                    task = ":cli:test",
                    className = "loop.cli.LoopFixtureTest",
                    methodName = "LoopFixture passes java io tmpdir as TMPDIR to spawned processes and honors explicit overrides",
                ),
                SliceTarget(
                    task = ":cli:test",
                    className = "loop.cli.RunCommandTest",
                    methodName = "store lives under LOOP_HOME and every row has a project id",
                ),
                SliceTarget(
                    task = ":cli:test",
                    className = "loop.cli.ClaudeCodeRunCommandTest",
                    methodName =
                        "m3-12 two hard limit rotations in a row without a new commit park the issue with split_issue and say so",
                ),
                SliceTarget(
                    task = ":cli:test",
                    className = "loop.cli.RunCommandSwiftPackageCopiesTest",
                ),
                SliceTarget(
                    task = ":cli:test",
                    className = "loop.cli.RunCommandSwiftPackageCopiesTest",
                    methodName = "swiftPackageCopiesOf mirrors into home loop-tools packages with the host fetch",
                ),
            )
    }
}
