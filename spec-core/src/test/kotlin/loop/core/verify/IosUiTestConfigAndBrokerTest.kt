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
                |            - AppTests/Cart/total(of:)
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
        assertEquals(listOf("AppTests", "AppUITests/HomeTests/testTap", "AppTests/Cart/total(of:)"), first.onlyTesting)
        assertTrue(first.allowLocalhost)

        val second = assertIs<CheckConfig.IosUiTest>(checks[1])
        assertEquals("App.xcworkspace", second.workspace)
        assertEquals(IosSandboxMode.Unconfined, second.sandboxMode)
    }

    @Test
    fun `test_plan names the plan of the check, none by default`() {
        val checks =
            loadWorkflow(
                """
                |        - { type: ios_ui_test, project: App.xcodeproj, scheme: App, test_plan: " Smoke tests " }
                |        - { type: ios_ui_test, project: App.xcodeproj, scheme: App }
                """.trimMargin(),
            )
        assertEquals("Smoke tests", assertIs<CheckConfig.IosUiTest>(checks[0]).testPlan)
        assertEquals("ios_ui_test App.xcodeproj -scheme App -testPlan Smoke tests", checks[0].label)
        assertEquals(null, assertIs<CheckConfig.IosUiTest>(checks[1]).testPlan)
        assertEquals("ios_ui_test App.xcodeproj -scheme App", checks[1].label)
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
                // An option, or nothing, where a name goes
                "        - { type: ios_ui_test, project: A.xcodeproj, scheme: A, test_plan: -quiet }",
                "        - { type: ios_ui_test, project: A.xcodeproj, scheme: A, test_plan: ' ' }",
                "        - { type: ios_ui_test, project: A.xcodeproj, scheme: A, device_type: -x }",
                "        - { type: ios_ui_test, project: A.xcodeproj, scheme: A, runtime: -x }",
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

    private fun grant(
        id: String,
        workspace: Path,
        runner: CheckRunner,
    ) = AttemptGrant(
        projectId = ProjectId("p1"),
        runId = RunId("r1"),
        attemptId = AttemptId(id),
        issueId = "i1",
        issueIdentifier = "LOOP-1",
        attemptDir = workspace,
        definedStates = listOf("todo"),
        workspace = { workspace },
        checks = { runner },
        iosUiTestCheck = CheckConfig.IosUiTest(project = "App.xcodeproj", scheme = "App"),
    )

    @Test
    fun `run_ui_tests answers an error with no exit code when no test ran`() =
        runTest {
            val runner = CheckRunner { _, _, _ -> CheckResult(0, timedOut = false, durationMs = 1, startError = "no test ran") }
            val grant = grant("a1", Path.of("."), runner)
            val uiTests = BrokerUiTests(scope = backgroundScope)
            val broker = ToolBroker({ if (it == "tok") grant else null }, noopSink, Redactor.NONE, FixedClock(), uiTests = uiTests)

            val reply = broker.handle(BrokerRequest(token = "tok", tool = BrokerTools.RUN_UI_TESTS, requestId = "req-1"))

            assertEquals("""{"status":"error","duration_ms":1,"summary":"no test ran"}""", reply.answer)
            assertTrue(reply.answerError == true)
        }

    @Test
    fun `an uncollected result never answers a call with other filters`() =
        runTest {
            val runner =
                CheckRunner.byProcess { cfg, _, _, _ ->
                    delay(100)
                    CheckResult(0, timedOut = false, durationMs = 1, output = "ran ${(cfg as CheckConfig.IosUiTest).onlyTesting}")
                }
            val uiTests = BrokerUiTests(waitWindow = 50.milliseconds, scope = backgroundScope)
            val grant = grant("a1", root, runner)

            assertTrue("running" in uiTests.run(grant, listOf("A"), Redactor.NONE).json)
            delay(200)
            assertTrue("running" in uiTests.run(grant, listOf("B"), Redactor.NONE).json)
            delay(200)
            assertTrue("ran [B]" in uiTests.run(grant, listOf("B"), Redactor.NONE).json)
        }

    @Test
    fun `no run starts after a turn or an attempt ended, even as the first call`() =
        runTest {
            var runs = 0
            val runner =
                CheckRunner.byProcess { _, _, _, _ ->
                    runs++
                    CheckResult(0, timedOut = false, durationMs = 1)
                }
            val uiTests = BrokerUiTests(scope = backgroundScope)
            val grant = grant("a1", root, runner)

            uiTests.stopRuns(grant.attemptId)
            assertEquals("turn_ended", uiTests.run(grant, emptyList(), Redactor.NONE).error)
            uiTests.resumeRuns(grant.attemptId)
            assertEquals(null, uiTests.run(grant, emptyList(), Redactor.NONE).error)
            uiTests.forget(grant.attemptId)
            uiTests.resumeRuns(grant.attemptId)
            assertEquals("turn_ended", uiTests.run(grant, emptyList(), Redactor.NONE).error)
            assertEquals(1, runs)
        }

    @Test
    fun `a secret at the cut of a long output is redacted whole, and a timeout says why`() =
        runTest {
            val secret = "s3cret-value-0123456789"
            val runner =
                CheckRunner.byProcess { _, _, _, _ ->
                    CheckResult(null, timedOut = true, durationMs = 5_000, output = "x".repeat(3_960) + secret)
                }
            val answer =
                BrokerUiTests(
                    scope = backgroundScope,
                ).run(grant("a1", root, runner), emptyList(), Redactor { it.replace(secret, "***") })

            assertTrue("timed out after 5 s" in answer.json, answer.json)
            assertFalse("s3cret" in answer.json, answer.json)
        }
}
