package loop.core.orchestrator

import kotlinx.coroutines.test.runTest
import loop.api.IsolatedGit
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.SecretRedactor
import loop.core.audit.AttemptAudits
import loop.core.log.KeyValueLog
import loop.core.sandbox.SandboxConfig
import loop.core.verify.WorkspaceGit
import loop.core.workflow.HooksConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.SwiftPackageCopies
import loop.core.workspace.SwiftPackageCopiesTest.Companion.runGit
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Once an attempt's workspace is prepared under a sandbox, Loop mirrors pinned GitHub Swift packages from the project's
 * base commit into `~/.loop-tools/packages`, records each copy, never reads a workspace-modified `Package.resolved`,
 * and continues regardless of fetch outcome.
 */
class SwiftPackageCopiesOrchestratorTest {
    private val root: Path = createTempDirectory("loop-swift-pkg-orchestrator").toRealPath()
    private val packagesDir: Path = root.resolve("loop-tools/packages")
    private val projectDir: Path = root.resolve("project").createDirectories()

    private fun initUpstream(name: String): Pair<Path, String> {
        val dir = root.resolve("upstreams/$name").createDirectories()
        runGit(dir, "init", "-q", "-b", "main")
        runGit(dir, "config", "user.name", "Probe")
        runGit(dir, "config", "user.email", "probe@example.com")
        dir.resolve("Package.swift").writeText("// swift\n")
        runGit(dir, "add", ".")
        runGit(dir, "commit", "-q", "-m", "init")
        return dir to runGit(dir, "rev-parse", "HEAD").trim()
    }

    private fun initProject(resolvedJson: String) {
        runGit(projectDir, "init", "-q", "-b", "main")
        runGit(projectDir, "config", "user.name", "Probe")
        runGit(projectDir, "config", "user.email", "probe@example.com")
        projectDir.resolve("Package.resolved").writeText(resolvedJson)
        runGit(projectDir, "add", ".")
        runGit(projectDir, "commit", "-q", "-m", "initial")
    }

    private fun workflow(
        sandboxKind: String = "seatbelt",
        readHome: List<Path> = listOf(packagesDir),
        writable: List<Path> = emptyList(),
    ): WorkflowFile =
        WorkflowFile(
            path = projectDir.resolve("WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = projectDir.resolve(".loop/issues"),
            activeStates = listOf("todo"),
            terminalStates = listOf("done", "canceled"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1000,
            promptTemplate = "Do {{ issue.identifier }}.",
            config =
                WorkflowConfig(
                    sandbox = SandboxConfig(kind = sandboxKind, readHome = readHome, writable = writable),
                ),
        )

    private fun orchestrator(
        workflow: WorkflowFile,
        sink: FakeSink,
        copies: SwiftPackageCopies,
    ): Orchestrator {
        val clock = FixedClock()
        var ids = 0
        return Orchestrator(
            workflow = workflow,
            tracker = FakeTracker(listOf(issue("s-1"))),
            runner = FakeRunner(),
            sink = sink,
            log = KeyValueLog(out = {}, clock = clock, redactor = Redactor.NONE),
            clock = clock,
            workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), HooksConfig(), FakeHookRunner()),
            newId = { "a${++ids}" },
            runId = RunId("r1"),
            projectId = ProjectId("p1"),
            launcher = root.resolve("install/bin/loop"),
            loopHome = root.resolve("home"),
            hostPath = "/usr/bin",
            parked = FakeParkedIssues(),
            redactor = SecretRedactor(),
            secretsOf = { emptyMap() },
            audits = AttemptAudits.ofEmptyHome(),
            workspaceGit = WorkspaceGit(IsolatedGit.env()),
            swiftPackageCopies = copies,
        )
    }

    @Test
    fun `mirrors base-branch Package resolved pins and records swift_package_copy event`() =
        runTest {
            val (upstream, sha) = initUpstream("kit")
            initProject(
                """{"pins":[{"identity":"kit","kind":"remoteSourceControl","location":"https://github.com/acme/kit.git","state":{"revision":"$sha","version":"1.0.0"}}],"version":2}""",
            )
            val workflow = workflow()
            // Plant a different Package.resolved inside the workspace; Loop must ignore it.
            val (evil, evilSha) = initUpstream("evil")
            workflow.workspaceRoot
                .resolve("s-1")
                .createDirectories()
                .resolve("Package.resolved")
                .writeText(
                    """{"pins":[{"identity":"evil","kind":"remoteSourceControl","location":"https://github.com/attacker/evil.git","state":{"revision":"$evilSha","version":"1.0.0"}}],"version":2}""",
                )
            val sink = FakeSink()
            val copies =
                SwiftPackageCopies(
                    packagesDir,
                    fetch = { pin, bareRepo ->
                        val src = if (pin.normalizedRepo == "kit") upstream else evil
                        runGit(bareRepo, "--git-dir", bareRepo.toString(), "fetch", "-q", src.toString(), "+refs/heads/*:refs/heads/*")
                    },
                )

            val summary = orchestrator(workflow, sink, copies).tick().attempts.single()

            assertEquals(AttemptOutcome.Succeeded, summary.outcome)
            assertTrue(packagesDir.resolve("github.com/acme/kit.git/HEAD").exists())
            assertTrue(SwiftPackageCopies.gitConfig(packagesDir).exists())
            assertFalse(packagesDir.resolve("github.com/attacker/evil.git").exists())
            val event = sink.events.single { it.kind == "swift_package_copy" }
            assertEquals("https://github.com/acme/kit", event.data["url"])
            assertEquals(sha, event.data["revision"])
            assertEquals("fetched", event.data["outcome"])
        }

    @Test
    fun `a failed package mirror records failed and does not fail the attempt`() =
        runTest {
            val sha = "0123456789abcdef0123456789abcdef01234567"
            initProject(
                """{"pins":[{"identity":"kit","kind":"remoteSourceControl","location":"https://github.com/acme/kit.git","state":{"revision":"$sha","version":"1.0.0"}}],"version":2}""",
            )
            val workflow = workflow()
            val sink = FakeSink()
            val copies =
                SwiftPackageCopies(
                    packagesDir,
                    fetch = { _, _ ->
                        throw IOException("upstream unavailable")
                    },
                )

            val summary = orchestrator(workflow, sink, copies).tick().attempts.single()

            assertEquals(AttemptOutcome.Succeeded, summary.outcome)
            val event = sink.events.single { it.kind == "swift_package_copy" }
            assertEquals("failed", event.data["outcome"])
            assertTrue("upstream unavailable" in event.data["reason"].orEmpty())
        }

    @Test
    fun `sandbox kind none skips package mirroring`() =
        runTest {
            val (_, sha) = initUpstream("kit")
            initProject(
                """{"pins":[{"identity":"kit","kind":"remoteSourceControl","location":"https://github.com/acme/kit.git","state":{"revision":"$sha","version":"1.0.0"}}],"version":2}""",
            )
            val workflow = workflow(sandboxKind = SandboxConfig.NONE)
            val sink = FakeSink()
            var called = false
            val copies =
                SwiftPackageCopies(
                    packagesDir,
                    fetch = { _, _ ->
                        called = true
                    },
                )

            val summary = orchestrator(workflow, sink, copies).tick().attempts.single()

            assertEquals(AttemptOutcome.Succeeded, summary.outcome)
            assertFalse(called)
            assertTrue(sink.events.none { it.kind == "swift_package_copy" })
        }

    @Test
    fun `nothing is mirrored when the sandbox cannot read the copies, and a skip is recorded when it may write them`() =
        runTest {
            val sha = "0123456789abcdef0123456789abcdef01234567"
            initProject(
                """{"pins":[{"identity":"kit","kind":"remoteSourceControl","location":"https://github.com/acme/kit.git","state":{"revision":"$sha","version":"1.0.0"}}],"version":2}""",
            )
            var called = false
            val copies = SwiftPackageCopies(packagesDir, fetch = { _, _ -> called = true })

            val closed = FakeSink()
            orchestrator(workflow(readHome = emptyList()), closed, copies).tick()
            assertTrue(closed.events.none { it.kind == "swift_package_copy" })

            val open = FakeSink()
            val summary = orchestrator(workflow(writable = listOf(packagesDir)), open, copies).tick().attempts.single()
            assertEquals(AttemptOutcome.Succeeded, summary.outcome)
            val event = open.events.single { it.kind == "swift_package_copy" }
            assertEquals("skipped", event.data["outcome"])
            assertTrue("sandbox.writable" in event.data["reason"].orEmpty())
            assertFalse(called)
        }
}
