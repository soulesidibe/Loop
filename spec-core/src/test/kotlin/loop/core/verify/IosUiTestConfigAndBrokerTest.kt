package loop.core.verify

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import loop.core.broker.AttemptGrant
import loop.core.broker.BrokerReply
import loop.core.broker.BrokerRequest
import loop.core.broker.BrokerTools
import loop.core.broker.BrokerUiTests
import loop.core.broker.ToolBroker
import loop.core.delivery.AutoMerge
import loop.core.orchestrator.FixedClock
import loop.core.workflow.CheckConfig
import loop.core.workflow.IosSandboxMode
import loop.core.workflow.WorkflowError
import loop.core.workflow.WorkflowLoader
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Tests for `type: ios_ui_test` workflow parsing, [AutoMerge.hasUnconfinedSimulator] gating on `sandbox_mode`,
 * and [ToolBroker] / [BrokerUiTests] mid-turn `run_ui_tests` execution and turn-end cancellation.
 */
class IosUiTestConfigAndBrokerTest {
    @TempDir
    lateinit var root: Path

    private val noopSink =
        object : EventSink {
            override suspend fun record(event: RecordedEvent): Result<Unit> = Result.success(Unit)
        }

    private fun loadWorkflow(checkYaml: String): List<CheckConfig> {
        val file =
            root.resolve("WORKFLOW-${System.nanoTime()}.md").also {
                it.writeText(
                    """
                    |---
                    |tracker:
                    |  kind: files
                    |runner:
                    |  kind: command
                    |runners:
                    |  command:
                    |    command: ./agent.sh
                    |kinds:
                    |  code:
                    |    verify:
                    |      checks:
                    |$checkYaml
                    |---
                    |Do {{ issue.identifier }}
                    """.trimMargin(),
                )
            }
        val wf = WorkflowLoader(env = emptyMap(), home = root).load(file).getOrThrow()
        return checkNotNull(wf.config.kinds?.code).checks
    }

    @Test
    fun `parses ios_ui_test with sandboxed default, unconfined mode, and only_testing filters`() {
        val checks =
            loadWorkflow(
                """
                |        - type: ios_ui_test
                |          project: App.xcodeproj
                |          scheme: App
                |          device_type: iPhone 17
                |          only_testing:
                |            - AppTests
                |            - AppUITests/HomeTests/testTap
                |          allow_localhost: true
                |        - type: ios_ui_test
                |          workspace: App.xcworkspace
                |          scheme: App
                |          sandbox_mode: unconfined
                """.trimMargin(),
            )
        assertEquals(2, checks.size)
        val first = assertIs<CheckConfig.IosUiTest>(checks[0])
        assertEquals("App.xcodeproj", first.project)
        assertEquals(IosSandboxMode.Sandboxed, first.sandboxMode)
        assertEquals("iPhone 17", first.deviceType)
        assertEquals(listOf("AppTests", "AppUITests/HomeTests/testTap"), first.onlyTesting)
        assertTrue(first.allowLocalhost)

        val second = assertIs<CheckConfig.IosUiTest>(checks[1])
        assertEquals("App.xcworkspace", second.workspace)
        assertEquals(IosSandboxMode.Unconfined, second.sandboxMode)
    }

    @Test
    fun `rejects invalid ios_ui_test configs`() {
        val badConfigs =
            listOf(
                // Both project and workspace
                "        - type: ios_ui_test\n          project: A.xcodeproj\n          workspace: A.xcworkspace\n          scheme: A",
                // Neither project nor workspace
                "        - type: ios_ui_test\n          scheme: A",
                // Path traversal
                "        - type: ios_ui_test\n          project: ../A.xcodeproj\n          scheme: A",
                // Unknown sandbox_mode
                "        - type: ios_ui_test\n          project: A.xcodeproj\n          scheme: A\n          sandbox_mode: magic",
                // Shell injection in only_testing
                "        - type: ios_ui_test\n          project: A.xcodeproj\n          scheme: A\n          only_testing: ['App; rm -rf /']",
            )
        for (bad in badConfigs) {
            assertFailsWith<WorkflowError.InvalidConfig>(bad) { loadWorkflow(bad) }
        }
    }

    @Test
    fun `AutoMerge allows sandboxed ios_ui_test and vetoes unconfined ios_ui_test`() {
        val sandboxed = CheckConfig.IosUiTest(project = "App.xcodeproj", scheme = "App", sandboxMode = IosSandboxMode.Sandboxed)
        val unconfined = CheckConfig.IosUiTest(project = "App.xcodeproj", scheme = "App", sandboxMode = IosSandboxMode.Unconfined)

        assertFalse(AutoMerge.hasUnconfinedSimulator(listOf(sandboxed)))
        assertTrue(AutoMerge.hasUnconfinedSimulator(listOf(unconfined)))
        assertTrue(AutoMerge.hasUnconfinedSimulator(listOf(sandboxed, unconfined)))
    }

    @Test
    fun `ToolBroker run_ui_tests validates filters, runs check, polls slow runs, and stops on turnEnded`() =
        runTest {
            val attemptDir = root.resolve("attempt").createDirectories()
            val workspace = root.resolve("workspace").createDirectories()
            val check = CheckConfig.IosUiTest(project = "App.xcodeproj", scheme = "App")
            val seenChecks = mutableListOf<CheckConfig.IosUiTest>()
            val runner =
                CheckRunner.byProcess { cfg, _, _, _ ->
                    seenChecks += cfg as CheckConfig.IosUiTest
                    CheckResult(exitCode = 0, timedOut = false, durationMs = 42, output = "** TEST SUCCEEDED **")
                }
            val grant =
                AttemptGrant(
                    projectId = ProjectId("p1"),
                    runId = RunId("r1"),
                    attemptId = AttemptId("a1"),
                    issueId = "i1",
                    issueIdentifier = "LOOP-1",
                    attemptDir = attemptDir,
                    definedStates = listOf("todo", "review"),
                    workspace = { workspace },
                    checks = { runner },
                    iosUiTestCheck = check,
                )
            val uiTests = BrokerUiTests(scope = backgroundScope)
            val broker = ToolBroker({ if (it == "tok") grant else null }, noopSink, Redactor.NONE, FixedClock(), uiTests = uiTests)

            // Reject invalid filter.
            val bad =
                broker.handle(
                    BrokerRequest(
                        token = "tok",
                        tool = BrokerTools.RUN_UI_TESTS,
                        requestId = "req-bad",
                        onlyTesting = listOf("AppUITests;evil"),
                    ),
                )
            assertFalse(bad.ok)
            assertEquals(BrokerReply.EXIT_REJECTED_ARGUMENT, bad.exit)

            // Valid run passes filter through to the check runner.
            val good =
                broker.handle(
                    BrokerRequest(
                        token = "tok",
                        tool = BrokerTools.RUN_UI_TESTS,
                        requestId = "req-1",
                        onlyTesting = listOf("AppUITests/HomeTests/testTap"),
                    ),
                )
            assertTrue(good.ok, good.toString())
            assertTrue(""""status":"passed"""" in good.answer.orEmpty(), good.answer.orEmpty())
            assertEquals(listOf("AppUITests/HomeTests/testTap"), seenChecks.single().onlyTesting)

            // Slow run returns status=running after waitWindow, and turnEnded stops it.
            val slowRunner =
                CheckRunner.byProcess { _, _, _, _ ->
                    delay(5_000)
                    CheckResult(exitCode = 0, timedOut = false, durationMs = 5_000, output = "done")
                }
            val slowGrant = grant.copy(attemptId = AttemptId("a2"), checks = { slowRunner })
            val slowUiTests = BrokerUiTests(waitWindow = 50.milliseconds, scope = backgroundScope)
            val slowBroker =
                ToolBroker({ if (it == "tok2") slowGrant else null }, noopSink, Redactor.NONE, FixedClock(), uiTests = slowUiTests)
            val running =
                slowBroker.handle(
                    BrokerRequest(token = "tok2", tool = BrokerTools.RUN_UI_TESTS, requestId = "req-slow"),
                )
            assertTrue(running.ok)
            assertTrue(""""status":"running"""" in running.answer.orEmpty(), running.answer.orEmpty())

            slowBroker.turnEnded(AttemptId("a2"))
            val afterEnd =
                slowBroker.handle(
                    BrokerRequest(token = "tok2", tool = BrokerTools.RUN_UI_TESTS, requestId = "req-after"),
                )
            assertTrue(afterEnd.answerError == true)
            assertTrue("turn_ended" in afterEnd.answer.orEmpty(), afterEnd.answer.orEmpty())
        }
}
