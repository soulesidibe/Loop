package loop.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.AttemptId
import loop.api.IssueComment
import loop.api.LoopMarker
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.core.approvals.ApprovalLog
import loop.core.approvals.ApprovalRequest
import loop.core.approvals.ApprovalTransaction
import loop.core.approvals.RequestAnswers
import loop.core.channel.RequestComments
import loop.core.events.ApprovalRequestAnchored
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.Tracker
import loop.tracker.github.GitHubTracker
import loop.tracker.github.GitHubTrackerSettings
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * op-04: the comment channel of a mid run approval request on GitHub's recorded answers, `issue-comments-op04`, read
 * through the real adapter. Loop posts the request as comment 2320000001, its anchor. The host's clock runs two hours
 * ahead of GitHub's, so only GitHub's ids and times can place a reply. Each reply that must never decide is pinned
 * alone.
 */
class GitHubRequestChannelTest {
    private val github = RecordedGitHub()
    private var host = Instant.parse("2026-12-15T12:00:00Z")
    private val clock =
        object : Clock {
            override fun now(): Instant = host
        }
    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val store = mutableListOf<RecordedEvent>()

    private val tracker =
        GitHubTracker(
            GitHubTrackerSettings(
                owner = "octocat",
                repo = "Hello-World",
                token = "ghp_op04ChannelToken0123456789abcdefghij",
                apiUrl = URI(RecordedGitHub.API),
            ),
            github,
            clock,
        )

    private val transaction =
        ApprovalTransaction { projectId, decide ->
            store += decide(store.filter { it.projectId == projectId && it.kind in ApprovalLog.KINDS })
            Result.success(Unit)
        }

    private val comments =
        RequestComments(
            events = { projectId, since ->
                Result.success(store.filter { it.projectId == projectId && it.kind in RequestComments.KINDS && it.ts > since })
            },
            answers = RequestAnswers(transaction, clock),
            clock = clock,
            record = { request, definition, data ->
                store +=
                    definition.event(
                        ts = clock.now(),
                        projectId = request.projectId,
                        data = data,
                        runId = RunId("r1"),
                        issueId = request.issueId,
                        issueIdentifier = request.identifier,
                        attemptId = request.attemptId,
                    )
                Result.success(Unit)
            },
            post = { request, text -> tracker.addComment(request.issueId, IssueComment("loop", clock.now(), text)) },
            redact = { it },
        )

    private var nextPost = 2320000001L

    init {
        github.on("${RecordedGitHub.API}/user", RecordedGitHub.recorded("user"))
        postsNext("2026-12-15T10:00:00Z")
    }

    /** The next comment Loop posts gets the next id, created at [at] on GitHub's clock. */
    private fun postsNext(at: String) {
        val id = nextPost++
        github.on(
            "POST",
            "${RecordedGitHub.issueUrl(26)}/comments",
            RecordedGitHub.response(201, """{"id":$id,"created_at":"$at","updated_at":"$at","body":"x","user":{"login":"octocat"}}"""),
        )
    }

    /** The recorded thread holding only the comments of [ids], the anchor always. */
    private fun thread(vararg ids: Long) {
        val wanted = ids.toSet() + 2320000001L
        val items =
            (RecordedGitHub.recordedJson("issue-comments-op04") as JsonArray).filter { item ->
                (item as JsonObject)["id"].toString().toLong() in wanted
            }
        github.on(RecordedGitHub.commentsUrl(26), RecordedGitHub.response(200, JsonArray(items).toString()))
    }

    /** The request of issue 26 the broker recorded at the host's noon, posted on its issue as the notice runs. */
    private suspend fun asked(): ApprovalRequest {
        store +=
            ApprovalRequestedMidRun.event(
                ts = host,
                projectId = project,
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to "3f9a1c2e",
                        ApprovalRequestedMidRun.ACTION_KIND to ApprovalRequestedMidRun.HOST,
                        ApprovalRequestedMidRun.ACTION to "registry.npmjs.org",
                        ApprovalRequestedMidRun.REASON to "npm install needs the registry",
                        ApprovalRequestedMidRun.DEADLINE to (host + 30.minutes).toString(),
                    ),
                runId = RunId("r1"),
                issueId = "26",
                issueIdentifier = "#26",
                attemptId = AttemptId("a1"),
            )
        val request = request()
        comments.anchor(request)
        return request
    }

    private suspend fun tick() = comments.read(project, { tracker.commentThread(it) }, null) { false }

    private fun request() = ApprovalLog.requests(store).single()

    private val posts get() = github.writes.filter { it.method == "POST" }

    private fun bodyOf(request: RecordedGitHub.Request): String =
        Json
            .parseToJsonElement(request.body.orEmpty())
            .jsonObject["body"]!!
            .jsonPrimitive.content

    private fun ignored() = store.filter { it.kind == CommentIgnored.name }.map { it.data[Comments.COMMENT_ID] to it.data[Tracker.REASON] }

    @Test
    fun `a new request is posted as one comment with its id, the action, the reason and the two replies, and a poll posts nothing`() =
        runBlocking {
            val request = asked()
            // A poll of the same request never calls the notice again; the anchor called twice posts nothing more.
            comments.anchor(request)
            thread()
            tick()

            val anchor = bodyOf(posts.single())
            assertTrue(
                anchor.startsWith("Approval request 3f9a1c2e: the agent asks for host ` registry.npmjs.org (ports 443 and 80) `."),
                anchor,
            )
            assertTrue("The agent's reason, as it wrote it: ` npm install needs the registry `" in anchor, anchor)
            assertTrue("Deadline: 2026-12-15T12:30:00Z" in anchor, anchor)
            assertTrue("`loop: approve 3f9a1c2e`" in anchor && "`loop: deny 3f9a1c2e`" in anchor, anchor)
            // op-12: the anchor ends with the marker that carries the request's key.
            assertTrue(LoopMarker.carries(anchor), anchor)
            assertEquals("r.3f9a1c2e", LoopMarker.anchorOf(anchor), anchor)
            val anchored = store.single { it.kind == ApprovalRequestAnchored.name }.data
            assertEquals("2320000001", anchored[Comments.COMMENT_ID])
            assertEquals("2026-12-15T10:00:00Z", anchored[ApprovalRequestAnchored.COMMENT_AT])
        }

    @Test
    fun `on the whole recorded thread only the approver's exact approval after the anchor decides, in any case`() =
        runBlocking {
            asked()
            postsNext("2026-12-15T10:30:00Z")
            thread(2320000000, 2320000002, 2320000003, 2320000004, 2320000005, 2320000006, 2320000007, 2320000008, 2320000009, 2320000010)

            tick()

            val answer = request().answer!!
            assertTrue(answer.approved)
            assertEquals("octocat", answer.by)
            val answered = store.single { it.kind == ApprovalRequestAnswered.name }.data
            assertEquals(Comments.VIA_COMMENT, answered[Comments.VIA])
            assertEquals("2320000009", answered[Comments.COMMENT_ID])
            assertEquals(
                listOf(
                    "2320000003" to CommentIgnored.NOT_APPROVER,
                    "2320000004" to CommentIgnored.EDITED,
                    "2320000006" to CommentIgnored.REMARK,
                    "2320000007" to CommentIgnored.REMARK,
                    "2320000008" to CommentIgnored.REMARK,
                    "2320000010" to CommentIgnored.NOT_WAITING,
                ),
                ignored(),
            )
            // The anchor, then one reply per approver reply read: edited, three remarks, the approval, the late denial.
            assertEquals(7, posts.size)
            assertTrue(posts.all { LoopMarker.carries(bodyOf(it)) })
        }

    @Test
    fun `an approver's denial with a reason denies it with that reason`() =
        runBlocking {
            asked()
            thread(2320000010)

            tick()

            val answer = request().answer!!
            assertFalse(answer.approved)
            assertEquals("use the internal mirror", answer.reason)
            assertTrue("reason: use the internal mirror" in bodyOf(posts.last()))
        }

    @Test
    fun `a reply before the request's comment never decides it, though the host's clock is ahead of both`() =
        runBlocking {
            asked()
            thread(2320000000)

            tick()

            assertTrue(request().pending)
            assertEquals(emptyList(), ignored())
            assertEquals(1, posts.size)
        }

    @Test
    fun `a reply without the prefix decides nothing and is not read`() =
        runBlocking {
            asked()
            thread(2320000002)

            tick()

            assertTrue(request().pending)
            assertEquals(emptyList(), ignored())
            assertEquals(1, posts.size)
        }

    @Test
    fun `a reply by someone outside approvers never decides and gets no reply`() =
        runBlocking {
            asked()
            thread(2320000003)

            tick()

            assertTrue(request().pending)
            assertEquals(listOf("2320000003" to CommentIgnored.NOT_APPROVER), ignored())
            assertEquals(1, posts.size)
        }

    @Test
    fun `a reply edited before it was read decides nothing`() =
        runBlocking {
            asked()
            thread(2320000004)

            tick()

            assertTrue(request().pending)
            assertEquals(listOf("2320000004" to CommentIgnored.EDITED), ignored())
        }

    @Test
    fun `a comment with Loop's marker never decides`() =
        runBlocking {
            asked()
            thread(2320000005)

            tick()

            assertTrue(request().pending)
            assertEquals(emptyList(), ignored())
        }

    @Test
    fun `loop approve id followed by more text is a remark`() =
        runBlocking {
            asked()
            thread(2320000006)

            tick()

            assertTrue(request().pending)
            assertEquals(listOf("2320000006" to CommentIgnored.REMARK), ignored())
        }

    @Test
    fun `a reply with another request's id never decides this one`() =
        runBlocking {
            asked()
            thread(2320000007)

            tick()

            assertTrue(request().pending)
            assertEquals(listOf("2320000007" to CommentIgnored.REMARK), ignored())
        }

    @Test
    fun `free text addressed to Loop never decides`() =
        runBlocking {
            asked()
            thread(2320000008)

            tick()

            assertTrue(request().pending)
            assertEquals(listOf("2320000008" to CommentIgnored.REMARK), ignored())
        }

    @Test
    fun `an approval read on the first tick after the deadline, though posted before it, is a dismissal`() =
        runBlocking {
            asked()
            thread(2320000009)
            host += 31.minutes

            tick()

            assertNull(request().answer)
            assertFalse(request().pending)
            assertEquals("true", store.single { it.kind == ApprovalRequestAnswered.name }.data[ApprovalRequestAnswered.DISMISSED])
            assertTrue(bodyOf(posts.last()).startsWith("Request 3f9a1c2e had no answer in 30 minutes"))
        }

    @Test
    fun `a later tick reads nothing again and Loop's replies, listed by GitHub with the marker, are never read back`() =
        runBlocking {
            asked()
            postsNext("2026-12-15T10:30:00Z")
            thread(2320000004, 2320000008)
            tick()
            val first = posts.size
            val replies =
                posts.drop(1).mapIndexed { index, post ->
                    JsonObject(
                        mapOf(
                            "id" to JsonPrimitive(2320000100L + index),
                            "user" to JsonObject(mapOf("login" to JsonPrimitive("octocat"))),
                            "created_at" to JsonPrimitive("2026-12-15T10:30:00Z"),
                            "updated_at" to JsonPrimitive("2026-12-15T10:30:00Z"),
                            "body" to JsonPrimitive(bodyOf(post)),
                        ),
                    )
                }
            val items =
                (RecordedGitHub.recordedJson("issue-comments-op04") as JsonArray).filter {
                    (it as JsonObject)["id"].toString() in setOf("2320000001", "2320000004", "2320000008")
                }
            github.on(RecordedGitHub.commentsUrl(26), RecordedGitHub.response(200, JsonArray(items + replies).toString()))

            tick()
            tick()

            assertEquals(3, first)
            assertEquals(first, posts.size)
            assertEquals(2, ignored().size)
            assertTrue(request().pending)
        }
}
