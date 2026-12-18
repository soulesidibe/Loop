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
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkAsk
import loop.core.sandbox.NetworkConfig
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
        scoped: Boolean = true,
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
                    ) + if (scoped) mapOf(ApprovalRequestedMidRun.SCOPE to ApprovalRequestedMidRun.SCOPE_ISSUE) else emptyMap(),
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
        assertEquals(
            "- example.com (ports 443 and 80)\n- api.example.com:8443",
            HostApprovals.prompt(HostApprovals.of(events, ISSUE), NetworkConfig()),
        )
        assertNull(HostApprovals.prompt(emptyList(), NetworkConfig()))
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
                HumanTouched to mapOf(HumanTouched.TOUCH to "move", HumanTouched.TO_STATE to "done", HumanTouched.RELEASED to "true"),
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
    fun `every event that says Loop let go of the issue ends its approvals, failing closed`() {
        val ends =
            listOf("not_active", "not_eligible", "not_found").flatMap { reason ->
                listOf(
                    AttemptFinished to mapOf(AttemptFinished.OUTCOME to "canceled", AttemptFinished.REASON to reason),
                    AttemptFinished to mapOf(AttemptFinished.OUTCOME to "succeeded", AttemptFinished.EXIT_REASON to reason),
                    RetryDropped to mapOf(RetryDropped.REASON to reason),
                )
            } +
                listOf(
                    // The agent's own handoff in a workflow with no kinds.
                    IssueMoved to mapOf(Tracker.TO to "review", Tracker.BY to Tracker.BY_HOST, Tracker.HANDOFF to "true"),
                    // A human move that ended a wait or a park outside the active states.
                    HumanTouched to
                        mapOf(HumanTouched.TOUCH to "move", HumanTouched.TO_STATE to "needs_info", HumanTouched.RELEASED to "true"),
                    HumanTouched to mapOf(HumanTouched.TOUCH to "move", HumanTouched.RELEASED to "true"),
                )
        for ((definition, data) in ends) {
            events.clear()
            approved("r1", "example.com")
            issueEvent(definition, data)

            assertEquals(emptyList(), hosts(), "${definition.name} $data ends the approvals")
        }
    }

    @Test
    fun `an ask, an approval wait, a send back, a retry and a move to another active state keep the approvals`() {
        val keeps =
            listOf(
                AttemptFinished to mapOf(AttemptFinished.OUTCOME to "succeeded", AttemptFinished.EXIT_REASON to "waiting_ask"),
                AttemptFinished to mapOf(AttemptFinished.OUTCOME to "succeeded", AttemptFinished.EXIT_REASON to "waiting_approval"),
                AttemptFinished to mapOf(AttemptFinished.OUTCOME to "failed", AttemptFinished.REASON to "refuted"),
                AttemptFinished to mapOf(AttemptFinished.OUTCOME to "succeeded", AttemptFinished.EXIT_REASON to "max_turns"),
                RetryDropped to mapOf(RetryDropped.REASON to "max_attempts"),
                SentBack to mapOf("by" to "soule"),
                IssueMoved to mapOf(Tracker.TO to "in_progress", Tracker.BY to Tracker.BY_HOST),
                HumanTouched to mapOf(HumanTouched.TOUCH to "answer"),
                HumanTouched to
                    mapOf(HumanTouched.TOUCH to "move", HumanTouched.FROM_STATE to "todo", HumanTouched.TO_STATE to "in_progress"),
            )
        for ((definition, data) in keeps) {
            events.clear()
            approved("r1", "example.com")
            issueEvent(definition, data)

            assertEquals(listOf("example.com"), hosts(), "${definition.name} $data keeps the approvals")
        }
    }

    @Test
    fun `an approval recorded before the change, with no scope, counts for its own attempt only`() {
        approved("r1", "example.com", attempt = "a1", scoped = false)

        assertEquals(emptyList(), hosts(), "a later attempt does not get it")
        assertEquals(listOf("r1"), HostApprovals.of(events, ISSUE, AttemptId("a1")).map { it.id }, "its own attempt does")
        assertEquals(emptyList(), HostApprovals.of(events, ISSUE, AttemptId("a2")))
    }

    @Test
    fun `loop approved_hosts lists only the hosts the attempt's proxy opens`() {
        approved("r1", "example.com")
        approved("r2", "api.example.com:8443")
        val approvals = HostApprovals.of(events, ISSUE)

        assertNull(HostApprovals.prompt(approvals, network = null), "no proxy, nothing is opened")
        val narrowed = NetworkConfig(ask = listOf(NetworkAsk(HostPattern("example.com"))))
        assertEquals("- example.com (ports 443 and 80)", HostApprovals.prompt(approvals, narrowed), "no longer under ask")
        val https = NetworkConfig(ask = listOf(NetworkAsk(HostPattern("example.com", port = 443))))
        // Loop-504: the line names only the ports the proxy opens, here 443, never 80.
        assertEquals("- example.com (port 443)", HostApprovals.prompt(approvals, https), "opened at one port at least")
        val http = NetworkConfig(ask = listOf(NetworkAsk(HostPattern("example.com", port = 80))))
        assertEquals("- example.com (port 80)", HostApprovals.prompt(approvals, http))
        val both =
            NetworkConfig(
                ask = listOf(NetworkAsk(HostPattern("example.com", port = 443)), NetworkAsk(HostPattern("example.com", port = 80))),
            )
        assertEquals("- example.com (ports 443 and 80)", HostApprovals.prompt(approvals, both), "two entries open both ports")
        val apiOnly = NetworkConfig(ask = listOf(NetworkAsk(HostPattern("api.example.com", port = 8443))))
        assertEquals("- api.example.com:8443", HostApprovals.prompt(approvals, apiOnly), "a port of its own is shown as approved")
        assertNull(HostApprovals.prompt(approvals, NetworkConfig(ask = listOf(NetworkAsk(HostPattern("other.org"))))))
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
