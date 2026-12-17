package loop.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import loop.api.AttemptId
import loop.api.IssueComment
import loop.api.LedgerTokens
import loop.api.LoopMarker
import loop.api.PostedComment
import loop.api.ProjectId
import loop.api.RiskReview
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunId
import loop.core.channel.CommentApprovals
import loop.core.channel.CommentReader
import loop.core.events.ApprovalGiven
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.EventDefinition
import loop.core.events.SentBack
import loop.core.events.Tracker
import loop.core.waiting.Wait
import loop.core.waiting.Waits
import loop.tracker.github.GitHubDelivery
import loop.tracker.github.GitHubTracker
import loop.tracker.github.GitHubTrackerSettings
import java.net.URI
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * op-03: the comment channel of a verified result waiting for approval on GitHub's recorded answers, the issue thread
 * `issue-comments-op03` and the pull request conversation `pull-comments-op03`, read through the real adapters. The
 * evidence summary, comment 2320000000, is the anchor. The host's clock runs two hours ahead of GitHub's, so only
 * GitHub's ids and times can place a comment. The reader's answers are recorded too: its session gets the comment, and
 * answers what a model answered for it.
 */
class GitHubApprovalChannelTest {
    private val github = RecordedGitHub()
    private val clock = TestClock(Instant.parse("2026-12-15T12:00:00Z"))
    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val store = MemoryWaits()
    private val waits = Waits(store, project)
    private val recorded = mutableListOf<Pair<EventDefinition, Map<String, String>>>()
    private val anchor = PostedComment("2320000000", Instant.parse("2026-12-15T10:00:00Z"))
    private val asked = mutableListOf<String>()

    private val tracker =
        GitHubTracker(
            GitHubTrackerSettings(
                owner = "octocat",
                repo = "Hello-World",
                token = "ghp_op03ChannelToken0123456789abcdefghij",
                apiUrl = URI(RecordedGitHub.API),
            ),
            github,
            clock,
        )

    private val delivery =
        GitHubDelivery(
            owner = "octocat",
            repo = "Hello-World",
            token = "ghp_op03ChannelToken0123456789abcdefghij",
            projectDir = Files.createTempDirectory("op03-delivery"),
            apiUrl = URI(RecordedGitHub.API),
            transport = github,
            clock = clock,
        )

    /** The reader's recorded answers, by the comment its prompt holds. */
    private val answers =
        mapOf(
            "looks good, merge it" to """{"decision": "approve"}""",
            "rename the button first" to """{"decision": "send_back"}""",
            "let me check tonight" to """{"decision": "none"}""",
            "do not merge this yet" to """{"decision": "none"}""",
            "The preview build took long on this one." to """{"decision": "none"}""",
        )

    private val reviewer =
        RiskReviewer { request: RiskReviewRequest ->
            val comment =
                request.prompt
                    .substringAfterLast("<untrusted-$FENCE>\n")
                    .substringBefore("</untrusted-$FENCE>")
                    .trim()
            asked += comment
            val answer = answers[comment] ?: error("no recorded answer for $comment")
            Result.success(RiskReview(answer, LedgerTokens(900, 12, 0, 0), 0.0011))
        }

    private val reader = CommentReader(reviewer, "claude-haiku-4-5", Files.createTempDirectory("op03-reader"), fence = { FENCE })

    private val approvals =
        CommentApprovals(
            waits = waits,
            clock = clock,
            record = { _, definition, data ->
                recorded += definition to data
                Result.success(Unit)
            },
            post = { wait, text -> tracker.addComment(wait.issueId, IssueComment("loop", clock.now(), text)) },
            redact = { it },
            read = { wait, _, text -> reader.read(wait.identifier, wait.issueId, wait.attemptId, text).map { it.decision } },
            to = { it.to.orEmpty() },
        )

    init {
        github.on("${RecordedGitHub.API}/user", RecordedGitHub.recorded("user"))
        github.on("POST", "${RecordedGitHub.issueUrl(27)}/comments", posted(2320000100, "2026-12-15T10:30:00Z"))
    }

    private fun posted(
        id: Long,
        at: String,
    ) = RecordedGitHub.response(201, """{"id":$id,"created_at":"$at","updated_at":"$at","body":"x","user":{"login":"octocat"}}""")

    /** The recorded thread [name] of [number] holding only the comments of [ids]. */
    private fun thread(
        number: Int,
        name: String,
        vararg ids: Long,
    ) {
        val items =
            (RecordedGitHub.recordedJson(name) as JsonArray).filter { item ->
                (item as JsonObject)["id"].toString() in
                    ids.map { it.toString() }
            }
        github.on(RecordedGitHub.commentsUrl(number), RecordedGitHub.response(200, JsonArray(items).toString()))
    }

    private fun issueThread(vararg ids: Long) = thread(27, "issue-comments-op03", *ids)

    private fun approval(pullRequest: String? = null): Wait.Approval =
        Wait.approval(
            project,
            "27",
            "#27",
            AttemptId("a1"),
            RunId("r1"),
            anchor.at,
            to = "review",
            fingerprint = "git:0123456789abcdef0123456789abcdef01234567:clean",
            pullRequest = pullRequest,
            state = "in_progress",
        )

    private suspend fun read(
        wait: Wait.Approval = approval().anchored(anchor),
        withPullRequest: Boolean = false,
    ): Wait.Approval {
        if (store.records.isEmpty()) waits.save(wait).getOrThrow()
        val current = waits.read().getOrThrow().single() as Wait.Approval
        val pullRequest = current.pullRequest?.takeIf { withPullRequest }?.let { delivery.pullRequestThread(it) }
        approvals.read(current, tracker.commentThread("27")!!, pullRequest, approvers = null, state = "in_progress")
        return waits.read().getOrThrow().single() as Wait.Approval
    }

    private val replies get() = github.writes.filter { it.method == "POST" }

    private fun events(definition: EventDefinition) = recorded.filter { it.first == definition }.map { it.second }

    @Test
    fun `on the whole recorded thread the remarks do nothing and rename the button first sends the result back`() =
        runBlocking {
            issueThread(
                2319999990,
                2320000000,
                2320000001,
                2320000002,
                2320000003,
                2320000004,
                2320000005,
                2320000006,
                2320000007,
                2320000008,
                2320000009,
            )

            val wait = read()

            assertTrue(wait.sentBack)
            assertFalse(wait.approved)
            assertEquals("rename the button first", wait.sentBackReason)
            assertEquals(
                listOf("2320000008"),
                events(SentBack).map { it[Comments.COMMENT_ID] },
            )
            // The reader saw the three remarks, the quote dropped, then the send back; never the later approval.
            assertEquals(
                listOf(
                    "let me check tonight",
                    "do not merge this yet",
                    "The preview build took long on this one.",
                    "rename the button first",
                ),
                asked,
            )
            assertTrue(events(ApprovalGiven).isEmpty())
            // The stranger, the edited comment and each remark (op-11), once each; before the anchor, no prefix and Loop's own, nothing.
            assertEquals(
                listOf(
                    "2320000002" to CommentIgnored.NOT_APPROVER,
                    "2320000003" to CommentIgnored.EDITED,
                    "2320000005" to CommentIgnored.REMARK,
                    "2320000006" to CommentIgnored.REMARK,
                    "2320000007" to CommentIgnored.REMARK,
                ),
                events(CommentIgnored).map { it[Comments.COMMENT_ID] to it[Tracker.REASON] },
            )
            // One reply to the edited comment, one to each remark, one to the send back, none to the stranger.
            assertEquals(5, replies.size)
            assertTrue(replies.all { LoopMarker.TEXT in it.body.orEmpty() })
        }

    @Test
    fun `looks good merge it after the anchor approves a wait with no pull request`() =
        runBlocking {
            issueThread(2320000000, 2320000009)

            val wait = read()

            assertTrue(wait.approved)
            assertEquals("octocat", wait.approvedBy)
            assertEquals(
                listOf(
                    mapOf(
                        "by" to "octocat",
                        "to" to "review",
                        Comments.VIA to Comments.VIA_COMMENT,
                        Comments.COMMENT_ID to "2320000009",
                    ),
                ),
                events(ApprovalGiven),
            )
            assertEquals(1, replies.size)
        }

    @Test
    fun `a wait that holds a pull request is approved from its conversation`() =
        runBlocking {
            issueThread(2320000000)
            thread(31, "pull-comments-op03", 2320000020)

            val wait =
                read(approval(pullRequest = "https://github.com/octocat/Hello-World/pull/31").anchored(anchor), withPullRequest = true)

            assertTrue(wait.approved)
            assertEquals("2320000020", events(ApprovalGiven).single()[Comments.COMMENT_ID])
        }

    @Test
    fun `each comment that must never decide is pinned alone`() =
        runBlocking {
            for (id in listOf(2319999990L, 2320000001L, 2320000002L, 2320000003L, 2320000004L)) {
                store.records.clear()
                issueThread(2320000000, id)

                val wait = read()

                assertFalse(wait.approved, "comment $id")
                assertFalse(wait.sentBack, "comment $id")
            }
            assertTrue(asked.isEmpty())
        }

    @Test
    fun `a fall back posts a new anchor saying why, and an approval written before it never approves the wait`() =
        runBlocking {
            // The approval of comment 2320000009 was written during the merge wait; the merge was refused on a red CI.
            val merge = approval().anchored(anchor).merging(31, "https://github.com/octocat/Hello-World/pull/31", anchor.at)
            waits.save(merge.refused(clock.now(), "CI is red on the merged commit")).getOrThrow()

            val anchored = approvals.anchor(waits.read().getOrThrow().single() as Wait.Approval)

            assertEquals("2320000100", anchored?.anchor?.id)
            val text = replies.single().body.orEmpty()
            assertTrue(text.contains("waits for approval again"), text)
            assertTrue(text.contains("CI is red on the merged commit"), text)
            assertTrue(text.contains("0123456789abcdef0123456789abcdef01234567"), text)
            assertTrue(text.contains(CommentApprovals.HOW_TO_ANSWER_WITH_PULL_REQUEST), text)

            issueThread(2320000000, 2320000009)
            thread(31, "pull-comments-op03", 2320000020)
            val wait = read(withPullRequest = true)

            assertFalse(wait.approved)
            assertTrue(asked.isEmpty())
            assertEquals(1, replies.size)
        }

    @Test
    fun `a later tick reads nothing again, one reply per comment and one comment_ignored per refused comment`() =
        runBlocking {
            issueThread(2320000000, 2320000002, 2320000003, 2320000005)

            read()
            read()

            assertEquals(listOf("let me check tonight"), asked)
            // The stranger, the edited comment and the remark (op-11).
            assertEquals(3, events(CommentIgnored).size)
            assertEquals(2, replies.size)
        }

    private companion object {
        const val FENCE = "0p03fence"
    }
}
