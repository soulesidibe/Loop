package loop.core.waiting

import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.RunId
import loop.api.WaitReason
import loop.api.WaitingIssue
import loop.core.orchestrator.FakeWaitingIssues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

/** m4-32: what `loop send-back` writes, what it refuses, and what the attempt after it is shown. */
class SendBacksTest {
    private val project = ProjectId("p1")
    private val since = Instant.parse("2026-11-25T09:00:00Z")

    private fun wait(
        reason: WaitReason,
        data: Map<String, String> = mapOf("to" to "review"),
    ): Wait = Wait.of(WaitingIssue(project, "id-1", "t-1", reason, AttemptId("a1"), RunId("r1"), since, data))

    private val sentBack =
        wait(WaitReason.Approval, mapOf("to" to "review") + WaitingIssue.sendBackData("soule", "Use Save.", since)) as Wait.Approval

    @Test
    fun `the comment names who sent it back and holds the reason`() {
        assertEquals("Sent back by soule: Use Save.", SendBacks.comment("soule", "  Use Save.\n"))
    }

    @Test
    fun `the findings of the next attempt are the reason as the comment words it, null before a send back`() {
        assertEquals("Sent back by soule: Use Save.", SendBacks.findings(sentBack))
        assertNull(SendBacks.findings(wait(WaitReason.Approval) as Wait.Approval))
    }

    @Test
    fun `a sent back approval wait holds who and why`() {
        assertEquals(true, sentBack.sentBack)
        assertEquals("soule", sentBack.sentBackBy)
        assertEquals("Use Save.", sentBack.sentBackReason)
        assertEquals(false, (wait(WaitReason.Approval) as Wait.Approval).sentBack)
    }

    @Test
    fun `only an approval wait not sent back yet is sent back, approved or not, each refusal with its kind`() {
        assertNull(SendBacks.refusal(wait(WaitReason.Approval)))
        assertNull(SendBacks.refusal(wait(WaitReason.Approval, mapOf("to" to "review", "approved_by" to "s", "approved_at" to "x"))))
        assertEquals(
            SendBacks.Refusal(SendBacks.Kind.NotWaiting, "is already sent back, Loop dispatches it with the first reason"),
            SendBacks.refusal(sentBack),
        )
        // Loop-560: a merge wait is sent back until Loop called the merge.
        assertNull(SendBacks.refusal(wait(WaitReason.Merge, mapOf("to" to "review", "phase" to "check"))))
        assertEquals(
            SendBacks.Refusal(
                SendBacks.Kind.Merge,
                "is waiting for its merge and Loop already called it, so it cannot be sent back, loop status shows its phase",
            ),
            SendBacks.refusal(wait(WaitReason.Merge, mapOf("to" to "review", "phase" to "merge", "merge_called" to "true"))),
        )
        assertEquals(
            SendBacks.Refusal(SendBacks.Kind.Ask, "is waiting for an answer, not for approval, answer it with loop answer"),
            SendBacks.refusal(wait(WaitReason.Ask, mapOf("state" to "todo"))),
        )
        val verify = assertIs<SendBacks.Refusal>(SendBacks.refusal(wait(WaitReason.Verify)))
        assertEquals(SendBacks.Kind.NotWaiting, verify.kind)
        assertEquals("is waiting for verify, not for approval, loop status shows where it stands", verify.message)
    }

    /** Sends back the wait of id-1 through [SendBacks.give] over [store], the events it records kept in [recorded]. */
    private suspend fun give(
        store: FakeWaitingIssues,
        recorded: MutableList<Pair<String, Map<String, String>>>,
    ): SendBacks.Given =
        SendBacks
            .give(Waits(store, project), "id-1", "soule", "Hold the merge.", since) { _, definition, data ->
                recorded += definition.name to data
            }.getOrThrow()

    @Test
    fun `Loop-560 a merge wait not called is sent back as an approval wait, with the events of an approval wait`() =
        runTest {
            val merge = wait(WaitReason.Merge, mapOf("to" to "review", "phase" to "merge")).toRecord()
            val store = FakeWaitingIssues(merge)
            val recorded = mutableListOf<Pair<String, Map<String, String>>>()

            val sent = assertIs<SendBacks.Given.Sent>(give(store, recorded)).wait

            assertEquals(true, sent.sentBack)
            assertEquals("Sent back by soule: Hold the merge.", SendBacks.findings(sent))
            assertEquals(
                WaitReason.Approval,
                store.records.values
                    .single()
                    .reason,
            )
            assertEquals(listOf("sent_back", "human_touch"), recorded.map { it.first })
            assertEquals("send_back", recorded[1].second["touch"])
        }

    @Test
    fun `Loop-560 a merge wait whose merge was called is refused and nothing changes`() =
        runTest {
            val called = wait(WaitReason.Merge, mapOf("to" to "review", "merge_called" to "true")).toRecord()
            val store = FakeWaitingIssues(called)
            val recorded = mutableListOf<Pair<String, Map<String, String>>>()

            val refused = assertIs<SendBacks.Given.Refused>(give(store, recorded))

            assertEquals(SendBacks.Kind.Merge, refused.refusal.kind)
            assertEquals(called, store.records.values.single())
            assertEquals(emptyList(), recorded)
        }

    @Test
    fun `the refusal of an issue that does not wait names loop status`() {
        assertEquals("is not waiting for approval, loop status shows where it stands", SendBacks.NOT_WAITING)
    }
}
