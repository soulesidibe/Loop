package loop.core.orchestrator

import kotlinx.coroutines.test.runTest
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.SecretRedactor
import loop.core.audit.AttemptAudits
import loop.core.log.KeyValueLog
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkConfig
import loop.core.sandbox.SandboxConfig
import loop.core.workflow.HooksConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.GradleDistributions
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.io.IOException
import java.net.URI
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-551: once an attempt's workspace is prepared, Loop puts the distribution of its Gradle wrapper in the sandbox's own
 * Gradle home, records the fetch, and goes on whatever its outcome.
 */
class GradleDistributionOrchestratorTest {
    private val root: Path = createTempDirectory("loop-gradle-dist-orchestrator").toRealPath()
    private val home: Path = root.resolve("gradle-loop")
    private val url = "https://services.gradle.org/distributions/gradle-9.6.1-bin.zip"
    private val zip = "a distribution".toByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(zip).joinToString("") { "%02x".format(it) }

    private fun workflow(allow: List<HostPattern> = listOf(HostPattern("gradle.org", wildcard = true))): WorkflowFile =
        WorkflowFile(
            path = root.resolve("WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("todo"),
            terminalStates = listOf("done", "canceled"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1000,
            promptTemplate = "Do {{ issue.identifier }}.",
            config =
                WorkflowConfig(
                    sandbox =
                        SandboxConfig(
                            kind = "seatbelt",
                            env = mapOf("GRADLE_USER_HOME" to home.toString()),
                            network = NetworkConfig(allow = allow),
                        ),
                ),
        )

    private fun orchestrator(
        workflow: WorkflowFile,
        sink: FakeSink,
        distributions: GradleDistributions,
    ): Orchestrator {
        val clock = FixedClock()
        var ids = 0
        return Orchestrator(
            workflow = workflow,
            tracker = FakeTracker(listOf(issue("g-1"))),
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
            gradleDistributions = distributions,
        )
    }

    private fun wrapper(
        workflow: WorkflowFile,
        sum: String,
    ) {
        workflow.workspaceRoot
            .resolve("g-1/gradle/wrapper")
            .createDirectories()
            .resolve("gradle-wrapper.properties")
            .writeText("distributionUrl=${url.replace(":", "\\:")}\ndistributionSha256Sum=$sum\n")
    }

    private val download =
        GradleDistributions.Download { uri: URI, to: Path ->
            if (uri.toString() != url) throw IOException("404 for $uri")
            to.writeBytes(zip)
        }

    @Test
    fun `with an empty Gradle home, the zip is at the wrapper's path once the workspace is prepared, and the fetch is recorded`() =
        runTest {
            val workflow = workflow()
            wrapper(workflow, sha)
            val sink = FakeSink()

            val summary = orchestrator(workflow, sink, GradleDistributions(download)).tick().attempts.single()

            assertTrue(GradleDistributions.zipPath(home, url)!!.exists())
            val fetch = sink.events.single { it.kind == "gradle_distribution_fetch" }
            assertEquals(url, fetch.data["url"])
            assertEquals("fetched", fetch.data["outcome"])
            assertTrue(fetch.data.getValue("duration_ms").toLong() >= 0)
            assertEquals(AttemptOutcome.Succeeded, summary.outcome)
        }

    @Test
    fun `a wrong distributionSha256Sum leaves no zip and the attempt goes on`() =
        runTest {
            val workflow = workflow()
            wrapper(workflow, "0".repeat(64))
            val sink = FakeSink()

            val summary = orchestrator(workflow, sink, GradleDistributions(download)).tick().attempts.single()

            assertFalse(GradleDistributions.zipPath(home, url)!!.exists())
            val fetch = sink.events.single { it.kind == "gradle_distribution_fetch" }
            assertEquals("failed", fetch.data["outcome"])
            assertTrue("SHA-256" in fetch.data.getValue("reason"), fetch.data.toString())
            assertEquals(AttemptOutcome.Succeeded, summary.outcome)
        }

    @Test
    fun `with services gradle org off sandbox network allow, nothing is fetched and the skip is recorded`() =
        runTest {
            val workflow = workflow(allow = listOf(HostPattern("repo.maven.apache.org")))
            wrapper(workflow, sha)
            val sink = FakeSink()

            val summary = orchestrator(workflow, sink, GradleDistributions(download)).tick().attempts.single()

            assertFalse(GradleDistributions.zipPath(home, url)!!.exists())
            val fetch = sink.events.single { it.kind == "gradle_distribution_fetch" }
            assertEquals("skipped", fetch.data["outcome"])
            assertTrue("sandbox.network.allow" in fetch.data.getValue("reason"), fetch.data.toString())
            assertEquals(AttemptOutcome.Succeeded, summary.outcome)
        }
}
