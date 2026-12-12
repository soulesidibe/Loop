package loop.core.orchestrator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.SecretRedactor
import loop.api.WaitingIssue
import loop.core.audit.AttemptAudits
import loop.core.log.KeyValueLog
import loop.core.trackers.TrackerEntry
import loop.core.trackers.TrackerPoll
import loop.core.trackers.TrackerRegistry
import loop.core.verify.CheckResult
import loop.core.verify.CheckRunner
import loop.core.verify.EvidenceFiles
import loop.core.workflow.AgentConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.DeliveryConfig
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.KindConfig
import loop.core.workflow.KindDeliverable
import loop.core.workflow.KindMatch
import loop.core.workflow.KindsConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * bl-266: one kind takes the issues of a primary `files` tracker `local` and of a GitHub extra tracker `gh`, its
 * `on_delivered.move_to` a map by tracker id, `{ local: done, gh: closed }`. The approval wait of each issue targets the
 * state of its own tracker, and the approved delivery moves a `files` issue to `done` and a GitHub issue to `closed`,
 * each through its own tracker.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MoveMapOrchestratorTest {
    private val root: Path = createTempDirectory("loop-move-map").toRealPath()
    private val loopHome: Path = root.resolve("home")

    private val local = FakeTracker(listOf(issue("l-1", labels = listOf("ready-for-agent", "posts")))).apply { filterByStates = true }
    private val github =
        FakeTracker(listOf(issue("26", state = "open", labels = listOf("gh-ready", "posts")))).apply {
            filterByStates = true
            definedStatesOverride = listOf("open", "closed", "review", "needs_info")
        }

    private val ghEntry =
        TrackerEntry(
            id = "gh",
            kind = "github",
            dir = root,
            settings = null,
            activeStates = listOf("open"),
            terminalStates = listOf("closed"),
            requiredLabels = listOf("gh-ready"),
        )

    private val code = KindConfig(listOf(CheckConfig.Command("code-check")), delivery = DeliveryConfig(DeliveryPolicy.Human))

    /** The attach kind of m4-22 under `human`, matched by label on both trackers, with the move map. */
    private val posts =
        KindConfig(
            listOf(CheckConfig.Command("content-check")),
            match = KindMatch(label = "posts"),
            deliverable = KindDeliverable(listOf("out/**/*.md")),
            delivery =
                DeliveryConfig(
                    DeliveryPolicy.Human,
                    attach = true,
                    onDeliveredMoveToByTracker = mapOf("local" to "done", "gh" to "closed"),
                ),
        )

    private val workflow =
        WorkflowFile(
            path = root.resolve("WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("todo"),
            terminalStates = listOf("done", "canceled"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1_000,
            promptTemplate = "Work on {{ issue.identifier }}",
            config =
                WorkflowConfig(
                    agent = AgentConfig(maxConcurrentAgents = 5, maxTurns = 1),
                    kinds =
                        KindsConfig(
                            linkedMapOf(
                                "code" to code,
                                "posts" to posts,
                            ),
                        ),
                ),
            trackerId = "local",
            extraTrackers = listOf(ghEntry),
        )

    private val trackers: TrackerPoll =
        TrackerPoll.of(TrackerRegistry.build(workflow.trackers) { entry -> if (entry.id == "local") local else github })

    /** Writes the deliverable in the workspace and asks for the handoff state, for every issue. */
    private val runner =
        FakeRunner().apply {
            onCall = { ctx ->
                ctx.workspace
                    .resolve("out/post.md")
                    .also { it.parent.createDirectories() }
                    .writeText("# Post\n")
                ToolRequestQueue(Path.of(checkNotNull(ctx.env["LOOP_TOOL_CONFIG"])).parent).enqueue(ToolRequest.Move("review"))
            }
        }

    private fun TestScope.orchestrator(waiting: FakeWaitingIssues): Orchestrator {
        var next = 0
        val clock = SchedulerClock(testScheduler)
        return Orchestrator(
            workflow = workflow,
            tracker = trackers,
            runner = runner,
            sink = FakeSink(),
            log = KeyValueLog(out = {}, clock = clock, redactor = Redactor.NONE),
            clock = clock,
            workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), workflow.config.hooks, FakeHookRunner()),
            newId = { "a${++next}" },
            runId = RunId("r1"),
            projectId = PROJECT,
            launcher = root.resolve("install/bin/loop"),
            loopHome = loopHome,
            hostPath = "/usr/bin:/bin",
            parked = FakeParkedIssues(),
            redactor = SecretRedactor(),
            secretsOf = { emptyMap() },
            checkRunnerFor = { CheckRunner { _, _, _ -> CheckResult(0, timedOut = false, durationMs = 1, output = "ok") } },
            waiting = waiting,
            evidence = EvidenceFiles(loopHome, Redactor.NONE),
            deliveryFor = { null },
            audits = AttemptAudits.ofEmptyHome(),
        )
    }

    @Test
    fun `an approved files issue moves to done and an approved GitHub issue of the same kind moves to closed`() =
        runTest {
            val waiting = FakeWaitingIssues()
            val orchestrator = orchestrator(waiting)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            assertEquals(
                mapOf("local:id-l-1" to "done", "gh:id-26" to "closed"),
                waiting.records.values.associate { it.issueId to it.data["to"] },
                "each approval wait targets the state of its own tracker",
            )
            assertEquals(emptyList(), local.moves + github.moves, "nothing moves before the approval")
            waiting.records.replaceAll { _, wait ->
                wait.copy(data = wait.data + mapOf(WaitingIssue.APPROVED_BY to "soule", WaitingIssue.APPROVED_AT to "2026-11-29T10:00:00Z"))
            }

            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            assertEquals(listOf("id-l-1" to "done"), local.moves)
            assertEquals(listOf("id-26" to "closed"), github.moves)
            assertTrue(waiting.records.isEmpty(), waiting.records.toString())
        }

    private companion object {
        val PROJECT = ProjectId("p1")
    }
}
