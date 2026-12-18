package loop.core.approvals

import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.AttemptFinished
import loop.core.events.EventDefinition
import loop.core.events.HumanTouched
import loop.core.events.IssueMoved
import loop.core.events.PullRequestMerged
import loop.core.events.RetryDropped
import loop.core.events.SentBack
import loop.core.events.Tracker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * Loop-499: a host approved for an issue stays approved for its later attempts until the issue is delivered or closed,
 * and never for another issue.
 */
class HostApprovalsTest {
    private val at = Instant.parse("2026-12-18T10:00:00Z")
    private val events = mutableListOf<RecordedEvent>()

    private fun approved(
        id: String,
        host: String,
        issue: String = ISSUE,
        attempt: String = "a1",
        answer: String = ApprovalRequestAnswered.APPROVED,
    ) {
        events +=
            ApprovalRequestedMidRun.event(
                ts = at,
                projectId = PROJECT,
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to id,
                        ApprovalRequestedMidRun.ACTION_KIND to ApprovalRequestedMidRun.HOST,
                        ApprovalRequestedMidRun.ACTION to host,
                        ApprovalRequestedMidRun.REASON to "needed",
                    ),
                issueId = issue,
                issueIdentifier = issue,
                attemptId = AttemptId(attempt),
            )
        events +=
            ApprovalRequestAnswered.event(
                ts = at,
                projectId = PROJECT,
                data =
                    mapOf(
                        ApprovalRequestAnswered.REQUEST to id,
                        ApprovalRequestAnswered.ANSWER to answer,
                        ApprovalRequestAnswered.BY to "soule",
                    ),
                issueId = issue,
            )
    }

    private fun issueEvent(
        definition: EventDefinition,
        data: Map<String, String>,
        issue: String = ISSUE,
    ) {
        events += definition.event(ts = at, projectId = PROJECT, data = data, issueId = issue, issueIdentifier = issue)
    }

    private fun hosts(issue: String = ISSUE) = HostApprovals.of(events, issue).map { it.action }

    @Test
    fun `an approved host of any attempt of the issue stays, a denied one and another issue's do not count`() {
        approved("r1", "example.com", attempt = "a1")
        approved("r2", "denied.example.com", answer = ApprovalRequestAnswered.DENIED)
        approved("r3", "other.example.com", issue = "default:t-2")
        issueEvent(AttemptFinished, mapOf(AttemptFinished.OUTCOME to "succeeded", AttemptFinished.EXIT_REASON to "waiting_ask"))
        issueEvent(SentBack, mapOf("by" to "soule"))
        issueEvent(IssueMoved, mapOf(Tracker.TO to "review", Tracker.BY to Tracker.BY_HOST), issue = ISSUE)
        approved("r4", "api.example.com:8443", attempt = "a2")

        assertEquals(listOf("example.com", "api.example.com:8443"), hosts())
        assertEquals(listOf("other.example.com"), hosts("default:t-2"))
        assertEquals("- example.com (ports 443 and 80)\n- api.example.com:8443", HostApprovals.prompt(HostApprovals.of(events, ISSUE)))
        assertNull(HostApprovals.prompt(emptyList()))
    }

    @Test
    fun `a delivery or a closing of the issue ends its approvals, and an approval after it starts anew`() {
        val ends =
            listOf(
                IssueMoved to mapOf(Tracker.TO to "review", Tracker.VERIFIED to "true"),
                PullRequestMerged to mapOf("number" to "12"),
                AttemptFinished to mapOf(AttemptFinished.OUTCOME to "canceled", AttemptFinished.REASON to "terminal"),
                AttemptFinished to mapOf(AttemptFinished.OUTCOME to "succeeded", AttemptFinished.EXIT_REASON to "terminal"),
                RetryDropped to mapOf(RetryDropped.REASON to "terminal"),
                HumanTouched to mapOf(HumanTouched.TOUCH to "move", HumanTouched.TO_STATE to "done", HumanTouched.TERMINAL to "true"),
            )
        for ((definition, data) in ends) {
            events.clear()
            approved("r1", "example.com")
            approved("r2", "other.example.com", issue = "default:t-2")
            issueEvent(definition, data)

            assertEquals(emptyList(), hosts(), "${definition.name} $data ends the approvals")
            assertEquals(listOf("other.example.com"), hosts("default:t-2"), "another issue's end ends nothing of it")

            approved("r3", "example.com", attempt = "a3")
            assertEquals(listOf("r3"), HostApprovals.of(events, ISSUE).map { it.id }, "a new approval after the end")
        }
    }

    @Test
    fun `an approval covers a request for the same host, a port it opens, and no other`() {
        approved("r1", "example.com")
        approved("r2", "*.npmjs.org")
        val approvals = HostApprovals.of(events, ISSUE)

        assertEquals("r1", HostApprovals.covering(approvals, "example.com")?.id)
        assertEquals("r1", HostApprovals.covering(approvals, "example.com:443")?.id)
        assertEquals("r1", HostApprovals.covering(approvals, "example.com", 80)?.id)
        assertEquals("r2", HostApprovals.covering(approvals, "registry.npmjs.org")?.id)
        assertNull(HostApprovals.covering(approvals, "example.com:8443"))
        assertNull(HostApprovals.covering(approvals, "example.org"))
        assertNull(HostApprovals.covering(approvals, "example.com", 22))
    }

    private companion object {
        val PROJECT = ProjectId("p")
        const val ISSUE = "default:t-1"
    }
}
