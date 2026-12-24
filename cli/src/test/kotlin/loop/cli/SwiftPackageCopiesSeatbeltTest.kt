package loop.cli

import kotlinx.coroutines.runBlocking
import loop.core.verify.CheckProcess
import loop.core.verify.CheckResult
import loop.core.verify.CoreCheckRunner
import loop.core.workflow.CheckConfig
import loop.core.workspace.SwiftPackageCopies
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
import kotlin.io.path.isExecutable
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end Seatbelt proof for [SwiftPackageCopies]: a Swift package depending on a non-existent
 * `https://github.com/loop-probe/kit.git` URL builds and passes `swift test --disable-sandbox` inside the closed check
 * profile with no network when Loop mirrors the pin into `~/.loop-tools/packages` and sets `GIT_CONFIG_GLOBAL`.
 * Without the gitconfig the same build fails, and writes to `~/.loop-tools/packages` are denied by the sandbox.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class SwiftPackageCopiesSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var logHold: RealSeatbelt.LogHold

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(SwiftPackageCopiesSeatbeltTest::class.java)
        root = Files.createTempDirectory(Path.of("/private/tmp"), "swift-pkg-copy-probe-").toRealPath()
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

    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `a Swift build in the closed profile resolves a github package from the Loop copy with no network`() {
        assumeTrue(onPath("swift") != null, "no swift on the PATH")

        // 1. Create local upstream Swift package "Kit" tagged 1.0.0.
        val upstream = root.resolve("upstream-kit").createDirectories()
        upstream
            .resolve("Sources/Kit")
            .createDirectories()
            .resolve("Kit.swift")
            .writeText("public func answer() -> Int { 42 }\n")
        upstream.resolve("Package.swift").writeText(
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
        val upstreamRepo = TestRepo(upstream, home)
        upstreamRepo.init()
        upstreamRepo.git("tag", "1.0.0")
        val revision = upstreamRepo.git("rev-parse", "HEAD").trim()

        // 2. Create project repo on main pointing at a fake https://github.com/loop-probe/kit.git URL.
        val project = root.resolve("widgets-project").createDirectories()
        project.resolve("Package.swift").writeText(
            """
            |// swift-tools-version:5.9
            |import PackageDescription
            |let package = Package(
            |    name: "Widgets",
            |    dependencies: [.package(url: "https://github.com/loop-probe/kit.git", from: "1.0.0")],
            |    targets: [
            |        .target(name: "Widgets", dependencies: [.product(name: "Kit", package: "kit")]),
            |        .testTarget(name: "WidgetsTests", dependencies: ["Widgets"])
            |    ]
            |)
            """.trimMargin(),
        )
        project.resolve("Package.resolved").writeText(
            """
            |{
            |  "pins": [
            |    {
            |      "identity": "kit",
            |      "kind": "remoteSourceControl",
            |      "location": "https://github.com/loop-probe/kit.git",
            |      "state": { "revision": "$revision", "version": "1.0.0" }
            |    }
            |  ],
            |  "version": 2
            |}
            """.trimMargin(),
        )
        project
            .resolve("Sources/Widgets")
            .createDirectories()
            .resolve("Widgets.swift")
            .writeText("import Kit\npublic func computed() -> Int { answer() }\n")
        project
            .resolve("Tests/WidgetsTests")
            .createDirectories()
            .resolve("WidgetsTests.swift")
            .writeText(
                "import XCTest\nimport Widgets\nfinal class WidgetsTests: XCTestCase { func testComputed() { XCTAssertEqual(computed(), 42) } }\n",
            )
        val projectRepo = TestRepo(project, home)
        projectRepo.init()

        // 3. Mirror pinned package into home/.loop-tools/packages using SwiftPackageCopies.
        val packagesDir = SwiftPackageCopies.packagesDir(home)
        val copies =
            SwiftPackageCopies(
                packagesDir,
                fetch = { _, bareRepo ->
                    upstreamRepo.git(
                        "--git-dir",
                        bareRepo.toString(),
                        "fetch",
                        "-q",
                        upstream.toString(),
                        "+refs/heads/*:refs/heads/*",
                        "+refs/tags/*:refs/tags/*",
                    )
                },
            )
        val prepared = assertNotNull(copies.prepare(project, "main"))
        assertNotNull(prepared.gitConfig)

        // 4. Load a real WORKFLOW.md reading ~/.loop-tools/packages and setting GIT_CONFIG_GLOBAL.
        val workflowFile =
            project.resolve("WORKFLOW.md").also {
                it.writeText(
                    """
                    |---
                    |tracker:
                    |  kind: files
                    |workspace:
                    |  root: ../workspaces
                    |  git: clone
                    |runner:
                    |  kind: command
                    |runners:
                    |  command:
                    |    command: ./agent.sh
                    |sandbox:
                    |  kind: seatbelt
                    |  read_home:
                    |    - ~/.loop-tools/packages
                    |  env:
                    |    GIT_CONFIG_GLOBAL: ~/.loop-tools/packages/gitconfig
                    |---
                    |Work on {{ issue.identifier }}
                    """.trimMargin(),
                )
            }
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("Probe-1")
        project.copyToRecursively(workspace, followLinks = false, overwrite = false)

        val host =
            Host(
                env = env,
                launcherProperty = null,
                userHome = home.toString(),
                workingDir = project,
                runnerPreflight = { PreflightResult() },
            )
        val workflow = host.workflowLoader().load(workflowFile).getOrThrow()
        val sandbox = checkNotNull(checkSandboxFor(workflow, host)).getOrThrow()
        val runner = CoreCheckRunner(sandbox = Result.success(sandbox))

        val passed =
            runBlocking {
                runner.run(
                    CheckConfig.Command("swift test --disable-sandbox", timeoutMs = TIMEOUT_MS),
                    workspace,
                    env,
                    CheckProcess.CHECK,
                )
            }
        assertEquals(0, passed.exitCode, describe(passed))

        // 5. Confirm ~/.loop-tools/packages is read-only inside the sandbox.
        val writeAttempt =
            runBlocking {
                runner.run(
                    CheckConfig.Command("touch \"$packagesDir/tamper\"", timeoutMs = 30_000L),
                    workspace,
                    env,
                    CheckProcess.CHECK,
                )
            }
        assertNotEquals(0, writeAttempt.exitCode, "sandbox must not write into ~/.loop-tools/packages: ${describe(writeAttempt)}")
        assertTrue(!packagesDir.resolve("tamper").toFile().exists())

        // 6. Confirm the same build fails without the generated gitconfig (no network).
        val workspaceNoCopy = workspaceRoot.resolve("Probe-2")
        project.copyToRecursively(workspaceNoCopy, followLinks = false, overwrite = false)
        val failed =
            runBlocking {
                runner.run(
                    CheckConfig.Command("GIT_CONFIG_GLOBAL=/dev/null swift test --disable-sandbox", timeoutMs = 60_000L),
                    workspaceNoCopy,
                    env,
                    CheckProcess.CHECK,
                )
            }
        assertNotEquals(0, failed.exitCode, "build without copy should fail offline: ${describe(failed)}")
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
        "exit ${result.exitCode}, could not run: ${result.couldNotRun}, output: ${result.output.take(8_000)}, " +
            "denials: ${result.sandbox?.denials.orEmpty().take(20).joinToString("; ") { "${it.operation} ${it.target}" }}"

    private companion object {
        const val TIMEOUT_MS = 240_000L
    }
}
