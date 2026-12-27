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
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.ResourceLock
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
 * The checks `loop init` writes for an npm project, a Python project and a Swift package, each run as `loop run` runs it:
 * the workflow init wrote is loaded, its check sandbox built ([checkSandboxFor]) and its command run by the check runner
 * under a real `sandbox-exec`, in a workspace holding the project's files alone. No case needs the network: the npm
 * project depends on a folder of its own, the Python one on nothing, and the remote Swift package is a git repository
 * reached by a `file://` URL. The home is a temporary one with a `.gitconfig`, which the sandbox closes. Skips off macOS,
 * inside an outer sandbox and, for a case, where its tool is missing.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class InitCheckSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "init-check-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        home.resolve(".gitconfig").writeText("[user]\n\tname = Probe\n")
    }

    @AfterAll
    fun tearDown() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }

    @Test
    @ResourceLock(NPM_CACHE_LOCK)
    fun `the npm check installs the dependencies in a fresh workspace and passes`() {
        assumeTrue(onPath("npm") != null, "no npm on the PATH")
        val result = initThenCheck("npm-app", NPM_INSTALL, *npmProject)

        assertEquals(0, result.exitCode, describe(result))
        assertTrue(home.resolve(".npm-loop").exists(), "npm used no cache of its own: ${describe(result)}")
    }

    @Test
    @ResourceLock(NPM_CACHE_LOCK)
    fun `the npm check of a project with a lock file installs what it locks and passes`() {
        assumeTrue(onPath("npm") != null, "no npm on the PATH")
        val lock =
            """
            |{"name": "app", "lockfileVersion": 3, "requires": true, "packages": {
            |  "": {"name": "app", "dependencies": {"dep": "file:dep"}},
            |  "dep": {"version": "1.0.0"},
            |  "node_modules/dep": {"resolved": "dep", "link": true}
            |}}
            """.trimMargin()
        val result = initThenCheck("npm-locked", NPM_CI, *npmProject, "package-lock.json" to lock)

        assertEquals(0, result.exitCode, describe(result))
    }

    private val npmProject =
        arrayOf(
            "package.json" to """{"name": "app", "scripts": {"test": "node test.js"}, "dependencies": {"dep": "file:dep"}}""",
            "dep/package.json" to """{"name": "dep", "version": "1.0.0", "main": "index.js"}""",
            "dep/index.js" to "module.exports = 2;\n",
            "test.js" to "if (require('dep') !== 2) process.exit(1);\n",
        )

    @Test
    fun `the Python check makes a virtual environment in a fresh workspace and runs unittest there`() {
        val python = onPath("python3")
        assumeTrue(python != null, "no python3 on the PATH")
        val result =
            initThenCheck(
                "python-app",
                UNITTEST,
                "requirements.txt" to "# nothing yet\n",
                "widgets.py" to "TWO = 2\n",
                "test_widgets.py" to
                    "import sys, unittest, widgets\n\n\nclass WidgetsTest(unittest.TestCase):\n" +
                    "    def test_two(self):\n        self.assertEqual(2, widgets.TWO)\n" +
                    "        self.assertNotEqual(sys.prefix, sys.base_prefix)\n" +
                    "        print('version', sys.version)\n",
            )

        assertEquals(0, result.exitCode, describe(result))
        assertTrue("Ran 1 test" in result.output, describe(result))
        // The first python3 of the PATH, not the one of macOS that the login shell puts first.
        assertTrue("version ${versionOf(checkNotNull(python))}" in result.output, describe(result))
    }

    @Test
    fun `the Swift check builds and tests a package inside the sandbox`() {
        assumeTrue(onPath("swift") != null, "no swift on the PATH")
        val result =
            initThenCheck(
                "swift-package",
                SWIFT_TEST,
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

    @Test
    fun `the Swift check of a package with a remote dependency gets it with git inside the sandbox`() {
        assumeTrue(onPath("swift") != null, "no swift on the PATH")
        val kit = root.resolve("Kit").createDirectories()
        kit
            .resolve("Sources/Kit")
            .createDirectories()
            .resolve("Kit.swift")
            .writeText("public func one() -> Int { 1 }\n")
        kit.resolve("Package.swift").writeText(
            """
            |// swift-tools-version:5.9
            |import PackageDescription
            |let package = Package(
            |    name: "Kit",
            |    products: [.library(name: "Kit", targets: ["Kit"])],
            |    targets: [.target(name: "Kit")]
            |)
            """.trimMargin(),
        )
        val repo = TestRepo(kit, home)
        repo.init()
        repo.git("tag", "1.0.0")

        val result =
            initThenCheck(
                "swift-remote",
                "GIT_CONFIG_GLOBAL=/dev/null $SWIFT_TEST",
                "Package.swift" to
                    """
                    |// swift-tools-version:5.9
                    |import PackageDescription
                    |let package = Package(
                    |    name: "Widgets",
                    |    dependencies: [.package(url: "file://$kit", from: "1.0.0")],
                    |    targets: [
                    |        .target(name: "Widgets", dependencies: [.product(name: "Kit", package: "Kit")]),
                    |        .testTarget(name: "WidgetsTests", dependencies: ["Widgets"])
                    |    ]
                    |)
                    """.trimMargin(),
                "Sources/Widgets/Widgets.swift" to "import Kit\npublic func two() -> Int { one() + 1 }\n",
                "Tests/WidgetsTests/WidgetsTests.swift" to
                    "import XCTest\nimport Widgets\nfinal class WidgetsTests: XCTestCase { func testTwo() { XCTAssertEqual(two(), 2) } }\n",
            )

        assertEquals(0, result.exitCode, describe(result))
    }

    /**
     * Writes [files] in a project named [name], runs `loop init --yes` there, then the check it wrote, which must be the
     * [expected] one, in a fresh workspace.
     */
    @OptIn(ExperimentalPathApi::class)
    private fun initThenCheck(
        name: String,
        expected: String,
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
                sandboxes = RealSeatbelt.noDenialsPlugins(),
            )
        val written = InitCommand(host, tool = ::onPath, doctor = { NoDoctor() }).test("--yes")
        assertEquals(0, written.statusCode, written.output)

        val workflow = host.workflowLoader().load(project.resolve("WORKFLOW.md")).getOrThrow()
        val check =
            checkNotNull(workflow.config.kinds?.code)
                .checks
                .filterIsInstance<CheckConfig.Command>()
                .single()
        assertEquals(expected, check.run)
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

    /** The first line of `sys.version` of [python], outside the sandbox. */
    private fun versionOf(python: Path): String {
        val process = ProcessBuilder("$python", "-c", "import sys; print(sys.version)").start()
        return process.inputStream
            .bufferedReader()
            .readText()
            .lines()
            .first()
    }

    private fun describe(result: CheckResult): String =
        "exit ${result.exitCode}, could not run: ${result.couldNotRun}, output: ${result.output.takeLast(MAX_SHOWN)}, " +
            "denials: ${result.sandbox?.denials.orEmpty().take(MAX_DENIALS_SHOWN).joinToString("; ") { "${it.operation} ${it.target}" }}"

    /** The doctor is not under test here, and would look at the machine. */
    private class NoDoctor : CliktCommand(name = "doctor") {
        private val path by argument()

        override fun run() = echo("not checked: $path")
    }

    private companion object {
        const val NPM_CACHE_LOCK = "init-check-npm-cache"
        const val NPM_INSTALL = "npm install --no-package-lock --prefer-offline && npm test"
        const val NPM_CI = "npm ci --prefer-offline && npm test"
        const val UNITTEST =
            "python3 -m venv .venv && echo '*' > .venv/.gitignore && " +
                "(.venv/bin/pip wheel -r requirements.txt || true) && .venv/bin/pip install --no-index -r requirements.txt && " +
                ".venv/bin/python -m unittest discover"
        const val SWIFT_TEST = "swift test --disable-sandbox"
        const val TIMEOUT_MS = 240_000L
        const val MAX_SHOWN = 2_000
        const val MAX_DENIALS_SHOWN = 20
    }
}
