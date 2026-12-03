package loop.core.delivery

import loop.api.Issue
import loop.core.workflow.DeliveryConfig
import loop.core.workflow.KindConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.PullRequestConfig
import loop.core.workflow.RunnerSettings
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Loop-221: the issue's base is its milestone's mapped branch, else `delivery.pull_request.base`. */
class IssueBaseTest {
    private fun workflow(pullRequest: PullRequestConfig?): WorkflowFile =
        WorkflowFile(
            path = Path.of("/tmp/WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = Path.of("/tmp/issues"),
            activeStates = listOf("todo"),
            terminalStates = listOf("done"),
            requiredLabels = emptyList(),
            workspaceRoot = Path.of("/tmp/workspaces"),
            runner = RunnerSettings(kind = "command"),
            pollingIntervalMs = 1_000,
            promptTemplate = "",
            config =
                WorkflowConfig(
                    kinds = KindsConfig(KindConfig(checks = emptyList(), delivery = DeliveryConfig(pullRequest = pullRequest))),
                ),
            sourceHash = "hash",
        )

    private val mapped =
        workflow(PullRequestConfig(repo = "acme/widgets", tokenEnvName = "T", base = "main", milestoneBases = mapOf("M5" to "release/m5")))

    private fun issue(milestone: String?) =
        Issue("1", "T-1", "Title", "todo", 1, emptyList(), emptyList(), null, null, milestone = milestone)

    @Test
    fun `Loop-221 an issue in a mapped milestone has the mapped branch as its base`() {
        assertEquals("release/m5", IssueBase.of(mapped, issue("M5")))
    }

    @Test
    fun `Loop-221 an issue with no milestone and one whose milestone is not in the map have the pull request base`() {
        assertEquals("main", IssueBase.of(mapped, issue(null)))
        assertEquals("main", IssueBase.of(mapped, issue("M6")))
        assertEquals(false, IssueBase.mapped(mapped, "main"))
        assertEquals(true, IssueBase.mapped(mapped, "release/m5"))
    }

    @Test
    fun `Loop-221 a workflow without pull request delivery gives no base`() {
        assertNull(IssueBase.of(workflow(null), issue("M5")))
    }

    @Test
    fun `Loop-221 withBase gives the workflow whose pull request base is the issue's, the same workflow for its default base`() {
        val released = mapped.withBase("release/m5")
        assertEquals(
            "release/m5",
            released.config.kinds
                ?.code
                ?.delivery
                ?.pullRequest
                ?.base,
        )
        assertEquals(mapped.sourceHash, released.sourceHash)
        assertEquals(
            mapOf("M5" to "release/m5"),
            released.config.kinds
                ?.code
                ?.delivery
                ?.pullRequest
                ?.milestoneBases,
        )
        assertSame(mapped, mapped.withBase("main"))
        assertSame(mapped, mapped.withBase(null))
        val none = workflow(null)
        assertSame(none, none.withBase("release/m5"))
    }
}
