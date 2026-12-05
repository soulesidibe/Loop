package loop.cli

import loop.api.DenyClass
import loop.api.DenyEntry
import loop.core.approvals.ApprovalCommand
import loop.core.approvals.ApprovalsConfig
import loop.core.approvals.DeniedAction
import loop.core.sandbox.DenyList
import loop.core.workflow.WorkflowConfig
import loop.runner.process.DenyMatcher
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * m5-30: `loop deny <issue> --request <id> [reason]` denies an agent's mid run approval request, records the answer
 * with the reason and a human touch of `deny`, and refuses to run inside an attempt, like `loop approve`.
 */
class DenyCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val operator = mapOf("USER" to "soule")

    private fun deny(
        vararg args: String,
        env: Map<String, String> = operator,
    ): LoopResult = fixture.inProcess("deny", *args, "--workflow", fixture.workflow.toString(), env = env)

    private fun events(kind: String): List<Map<String, String?>> =
        fixture.query("SELECT attempt_id, data FROM events WHERE kind = '$kind' ORDER BY seq")

    private fun requested() {
        fixture.issue("t-1")
        fixture.seed(fixture.attemptStarted("attempt-1", "t-1"), fixture.approvalRequested("3f9a1c2e", "attempt-1", "t-1"))
    }

    @Test
    fun `loop deny --request denies the agent's pending request with its reason and a human touch, once`() {
        requested()

        val denied = deny("t-1", "--request", "3f9a1c2e", "not from an agent")

        assertEquals(0, denied.exitCode, denied.toString())
        assertEquals(
            "Denied host registry.npmjs.org (ports 443 and 80) for t-1, request 3f9a1c2e. The agent gets the answer the next time it asks.",
            denied.stdout.trim(),
        )
        assertEquals(
            """{"request":"3f9a1c2e","answer":"denied","by":"soule","reason":"not from an agent"}""",
            events("approval_request_answered").single()["data"],
        )
        assertEquals(listOf("attempt-1"), events("human_touch").map { it["attempt_id"] })
        assertContains(events("human_touch").single()["data"].orEmpty(), "\"touch\":\"deny\"")

        val again = deny("t-1", "--request", "3f9a1c2e")
        assertEquals(4, again.exitCode, again.toString())
        assertEquals("loop deny: approval request 3f9a1c2e of t-1 was already denied by soule. Nothing changed.", again.stderr.trim())
        assertEquals(1, events("approval_request_answered").size)
    }

    @Test
    fun `m5-31 loop deny --request after the timeout clears the notice and the status entry, and the request stays denied`() {
        fixture.issue("t-1")
        val late = Clock.System.now() - 1.minutes
        val requested = fixture.approvalRequested("3f9a1c2e", "attempt-1", "t-1", deadline = late).copy(ts = late - 30.minutes)
        fixture.seed(fixture.attemptStarted("attempt-1", "t-1"), requested)
        assertContains(fixture.inProcess("status", fixture.workflow.toString()).stdout, "Approval request 3f9a1c2e")

        val denied = deny("t-1", "--request", "3f9a1c2e", "too late anyway")

        assertEquals(0, denied.exitCode, denied.toString())
        assertEquals(
            "Approval request 3f9a1c2e of t-1 had no answer in 30 minutes, so it was denied and stays denied: no host is added. " +
                "Its notice and its loop status entry are cleared.",
            denied.stdout.trim(),
        )
        assertEquals(
            """{"request":"3f9a1c2e","answer":"denied","by":"soule","reason":"too late anyway","dismissed":"true"}""",
            events("approval_request_answered").single()["data"],
        )
        assertEquals(emptyList(), events("human_touch"), "a dismissal changes nothing for the issue")
        assertEquals(emptyList(), events("approved_command_ran"), "nothing runs")
        assertFalse("Approval request" in fixture.inProcess("status", fixture.workflow.toString()).stdout)
    }

    @Test
    fun `loop deny without a reason, and of an unknown request`() {
        requested()

        val unknown = deny("t-1", "--request", "00000000")
        assertEquals(2, unknown.exitCode, unknown.toString())
        assertEquals(
            "loop deny: t-1 has no approval request 00000000, loop status lists the pending ones. Nothing changed.",
            unknown.stderr.trim(),
        )
        val missing = deny("t-1")
        assertEquals(2, missing.exitCode, missing.toString())
        assertContains(missing.stderr, "--request")

        assertEquals(0, deny("t-1", "--request", "3f9a1c2e").exitCode)
        assertEquals("""{"request":"3f9a1c2e","answer":"denied","by":"soule"}""", events("approval_request_answered").single()["data"])
    }

    @Test
    fun `the human's denial reason is redacted before it is recorded`() {
        requested()
        val token = "ghp_" + "A1b2C3d4".repeat(5)

        val denied = deny("t-1", "--request", "3f9a1c2e", "use $token yourself")

        assertEquals(0, denied.exitCode, denied.toString())
        assertEquals(
            """{"request":"3f9a1c2e","answer":"denied","by":"soule","reason":"use [redacted:github-token] yourself"}""",
            events("approval_request_answered").single()["data"],
        )
    }

    @Test
    fun `of an approval and a denial at once, one answers and the other is told the request was already answered`() {
        repeat(3) { round ->
            val request = "0000000$round"
            fixture.issue("t-$round")
            fixture.seed(
                fixture.attemptStarted("attempt-$round", "t-$round"),
                fixture.approvalRequested(request, "attempt-$round", "t-$round"),
            )
            val pool = Executors.newFixedThreadPool(2)
            try {
                val start = CountDownLatch(1)
                val answers =
                    listOf("approve", "deny").map { verb ->
                        pool.submit<LoopResult> {
                            start.await()
                            fixture.inProcess(
                                verb,
                                "t-$round",
                                "--request",
                                request,
                                "--workflow",
                                fixture.workflow.toString(),
                                env = operator,
                            )
                        }
                    }
                start.countDown()
                val results = answers.map { it.get(60, TimeUnit.SECONDS) }

                assertEquals(listOf(0, 4), results.map { it.exitCode }.sorted(), results.toString())
                assertContains(results.single { it.exitCode == 4 }.stderr, "was already")
                val mine = fixture.query("SELECT data FROM events WHERE attempt_id = 'attempt-$round' ORDER BY seq")
                assertEquals(1, mine.count { "\"answer\":" in it["data"].orEmpty() }, mine.toString())
                assertEquals(1, mine.count { "\"touch\":" in it["data"].orEmpty() }, mine.toString())
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `loop run warns at startup about a command of approvals commands that is on the deny list`() {
        val deny = listOf(DenyEntry("push_base", DenyClass.Violation, listOf("git push")))
        val denied = DeniedAction { entries, action -> DenyMatcher(entries).idOf(action) }

        val warnings = approvalCommandWarnings(listOf("make deploy-staging", "git push origin main"), deny, denied)

        assertEquals(
            listOf(
                "approvals.commands lists \"git push origin main\", which matches the deny list entry push_base, so an agent " +
                    "asking for it is refused at once and no human is asked, remove it from approvals.commands",
            ),
            warnings,
        )
    }

    @Test
    fun `loop run warns on a reload about a listed command the reload puts on the deny list, once`() {
        val push = DenyEntry("push_base", DenyClass.Violation, listOf("git push"))
        val denied = DeniedAction { entries, action -> DenyMatcher(entries).idOf(action) }
        val started =
            WorkflowConfig(approvals = ApprovalsConfig(listOf(ApprovalCommand("make deploy-staging"))), deny = DenyList(listOf(push)))
        val listed =
            started.copy(
                approvals = ApprovalsConfig(listOf(ApprovalCommand("make deploy-staging"), ApprovalCommand("git push origin main"))),
            )
        val publish = DenyEntry("publish", DenyClass.Violation, listOf("make deploy-staging"))

        assertEquals(
            listOf(
                "approvals.commands lists \"git push origin main\", which matches the deny list entry push_base, so an agent " +
                    "asking for it is refused at once and no human is asked, remove it from approvals.commands",
            ),
            approvalReloadWarnings(started, listed, denied),
        )
        assertEquals(emptyList(), approvalReloadWarnings(listed, listed, denied))
        assertEquals(
            listOf(
                "approvals.commands lists \"make deploy-staging\", which matches the deny list entry publish, so an agent " +
                    "asking for it is refused at once and no human is asked, remove it from approvals.commands",
            ),
            approvalReloadWarnings(listed, listed.copy(deny = DenyList(listOf(push, publish))), denied),
        )
    }

    @Test
    fun `loop deny refuses to run inside an attempt and answers nothing`() {
        requested()

        val refused = deny("t-1", "--request", "3f9a1c2e", env = operator + ("LOOP_ATTEMPT_ID" to "attempt-1"))

        assertEquals(5, refused.exitCode, refused.toString())
        assertEquals(
            "loop deny: refused inside a Loop attempt, only an operator denies an approval request. Nothing changed.",
            refused.stderr.trim(),
        )
        assertEquals("", refused.stdout.trim())
        assertEquals(emptyList(), events("approval_request_answered"))
        assertEquals(emptyList(), events("human_touch"))

        // The same command from an operator shell, without the variable, still denies.
        assertEquals(0, deny("t-1", "--request", "3f9a1c2e").exitCode)
    }
}
