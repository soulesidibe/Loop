package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.testing.test
import kotlinx.coroutines.runBlocking
import loop.core.verify.CheckProcess
import loop.core.verify.CheckResult
import loop.core.verify.CoreCheckRunner
import loop.core.workflow.CheckConfig
import loop.runner.claudecode.PreflightResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The checks `loop init` writes for an npm project and a Swift package, each run as `loop run` runs it: the workflow init
 * wrote is loaded, its check sandbox built ([checkSandboxFor]) and its command run by the check runner under a real
 * `sandbox-exec`, in a workspace holding the project's files alone. No case needs the network: the npm project depends on
 * a folder of its own. The home is a temporary one with a `.gitconfig`, which the sandbox closes. Skips off macOS, inside
 * an outer sandbox and, for a case, where its tool is missing.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class InitCheckSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var logHold: RealSeatbelt.LogHold

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(InitCheckSeatbeltTest::class.java)
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "init-check-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        home.resolve(".gitconfig").writeText("[user]\n\tname = Probe\n")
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
    fun `the npm check installs the dependencies in a fresh workspace and passes`() {
        assumeTrue(onPath("npm") != null, "no npm on the PATH")
        val result =
            initThenCheck(
                "npm-app",
                "package.json" to """{"name": "app", "scripts": {"test": "node test.js"}, "dependencies": {"dep": "file:dep"}}""",
                "dep/package.json" to """{"name": "dep", "version": "1.0.0", "main": "index.js"}""",
                "dep/index.js" to "module.exports = 2;\n",
                "test.js" to "if (require('dep') !== 2) process.exit(1);\n",
            )

        assertEquals(0, result.exitCode, describe(result))
        assertTrue(home.resolve(".npm-loop").exists(), "npm used no cache of its own: ${describe(result)}")
    }

    @Test
    fun `the Swift check builds and tests a package inside the sandbox`() {
        assumeTrue(onPath("swift") != null, "no swift on the PATH")
        val result =
            initThenCheck(
                "swift-package",
                "Package.swift" to
                    """
                    |// swift-tools-version:5.9
                    |import PackageDescription
                    |let package = Package(
                    |    name: "Widgets",
                    |    targets: [.target(name: "Widgets"), .testTarget(name: "WidgetsTests", dependencies: ["Widgets"])]
                    |)
                    """.trimMargin(),
                "Sources/Widgets/Widgets.swift" to "public func two() -> Int { 2 }\n",
                "Tests/WidgetsTests/WidgetsTests.swift" to
                    "import XCTest\nimport Widgets\nfinal class WidgetsTests: XCTestCase { func testTwo() { XCTAssertEqual(two(), 2) } }\n",
            )

        assertEquals(0, result.exitCode, describe(result))
    }

    /** Writes [files] in a project named [name], runs `loop init --yes` there, then the check it wrote in a fresh workspace. */
    @OptIn(ExperimentalPathApi::class)
    private fun initThenCheck(
        name: String,
        vararg files: Pair<String, String>,
    ): CheckResult {
        val project = root.resolve(name).createDirectories()
        files.forEach { (path, text) -> project.resolve(path).also { it.parent.createDirectories() }.writeText(text) }
        val workspace = root.resolve("$name-workspaces").createDirectories().resolve("Probe-1")
        project.copyToRecursively(workspace, followLinks = false, overwrite = false)
        val host =
            Host(
                env = env,
                launcherProperty = null,
                userHome = home.toString(),
                workingDir = project,
                runnerPreflight = { PreflightResult() },
            )
        val written = InitCommand(host, tool = ::onPath, doctor = { NoDoctor() }).test("--yes")
        assertEquals(0, written.statusCode, written.output)

        val workflow = host.workflowLoader().load(project.resolve("WORKFLOW.md")).getOrThrow()
        val check =
            checkNotNull(workflow.config.kinds?.code)
                .checks
                .filterIsInstance<CheckConfig.Command>()
                .single()
        val runner = CoreCheckRunner(sandbox = Result.success(checkNotNull(checkSandboxFor(workflow, host)).getOrThrow()))
        val result = runBlocking { runner.run(CheckConfig.Command(check.run, timeoutMs = TIMEOUT_MS), workspace, env, CheckProcess.CHECK) }
        println("check: ${check.run}\n  ${describe(result)}")
        return result
    }

    private val env: Map<String, String> by lazy {
        val user = System.getProperty("user.name")
        mapOf(
            "HOME" to home.toString(),
            "PATH" to (System.getenv("PATH") ?: "/usr/bin:/bin:/usr/sbin:/sbin"),
            "LOOP_HOME" to home.resolve(".loop").toString(),
            "USER" to user,
            "LOGNAME" to user,
            "LANG" to "en_US.UTF-8",
        )
    }

    private fun onPath(name: String): Path? =
        env
            .getValue("PATH")
            .split(':')
            .filter { it.isNotBlank() }
            .map { Path.of(it, name) }
            .firstOrNull { it.isExecutable() }

    private fun describe(result: CheckResult): String =
        "exit ${result.exitCode}, could not run: ${result.couldNotRun}, output: ${result.output.takeLast(MAX_SHOWN)}, " +
            "denials: ${result.sandbox?.denials.orEmpty().take(MAX_DENIALS_SHOWN).joinToString("; ") { "${it.operation} ${it.target}" }}"

    /** The doctor is not under test here, and would look at the machine. */
    private class NoDoctor : CliktCommand(name = "doctor") {
        private val path by argument()

        override fun run() = echo("not checked: $path")
    }

    private companion object {
        const val TIMEOUT_MS = 240_000L
        const val MAX_SHOWN = 2_000
        const val MAX_DENIALS_SHOWN = 20
    }
}
