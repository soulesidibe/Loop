package loop.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.AttemptId
import loop.api.IssueComment
import loop.api.LoopMarker
import loop.api.PostedComment
import loop.api.ProjectId
import loop.api.RunId
import loop.api.WaitingIssue
import loop.api.WaitingIssues
import loop.core.channel.CommentAnswers
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.EventDefinition
import loop.core.events.QuestionAnswered
import loop.core.events.Tracker
import loop.core.waiting.Wait
import loop.core.waiting.Waits
import loop.tracker.github.GitHubResponse
import loop.tracker.github.GitHubTracker
import loop.tracker.github.GitHubTrackerSettings
import loop.tracker.github.GitHubTransport
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * op-01: the comment channel of spec-core on GitHub's recorded answers, `issue-comments-op01`, read through the real adapter. The
 * question, comment 2310000000, is the anchor. The host's clock runs two hours ahead of GitHub's, so only GitHub's ids
 * and times can place a comment. Each comment that must never be an answer is pinned alone.
 */
class GitHubCommentChannelTest {
    private val github = RecordedGitHub()
    private val clock = TestClock(Instant.parse("2026-12-15T12:00:00Z"))
    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val store = MemoryWaits()
    private val waits = Waits(store, project)
    private val recorded = mutableListOf<Pair<EventDefinition, Map<String, String>>>()
    private val anchor = PostedComment("2310000000", Instant.parse("2026-12-15T10:00:00Z"))

    private val tracker =
        GitHubTracker(
            GitHubTrackerSettings(
                owner = "octocat",
                repo = "Hello-World",
                token = "ghp_op01ChannelToken0123456789abcdefghij",
                apiUrl = URI(RecordedGitHub.API),
            ),
            github,
            clock,
        )

    private val answers =
        CommentAnswers(
            waits = waits,
            clock = clock,
            record = { _, definition, data ->
                recorded += definition to data
                Result.success(Unit)
            },
            post = { wait, text -> tracker.addComment(wait.issueId, IssueComment("loop", clock.now(), text)) },
            redact = { it },
        )

    init {
        github.on("${RecordedGitHub.API}/user", RecordedGitHub.recorded("user"))
        github.on("POST", "${RecordedGitHub.issueUrl(26)}/comments", posted(2310000100, "2026-12-15T10:30:00Z"))
    }

    private fun posted(
        id: Long,
        at: String,
    ) = RecordedGitHub.response(201, """{"id":$id,"created_at":"$at","updated_at":"$at","body":"x","user":{"login":"octocat"}}""")

    /** The recorded thread holding only the comments of [ids]. */
    private fun thread(vararg ids: Long) {
        val items =
            (RecordedGitHub.recordedJson("issue-comments-op01") as JsonArray).filter { item ->
                ids.any {
                    it.toString() ==
                        (item as JsonObject)["id"].toString()
                }
            }
        github.on(RecordedGitHub.commentsUrl(26), RecordedGitHub.response(200, JsonArray(items).toString()))
    }

    private suspend fun read(): Wait.Ask {
        val wait =
            Wait
                .ask(project, "26", "#26", AttemptId("a1"), RunId("r1"), anchor.at, "in_progress", "product")
                .asking("Question for a human (product): Which option?")
                .anchored(anchor)
        if (store.records.isEmpty()) waits.save(wait).getOrThrow()
        val current = waits.read().getOrThrow().single() as Wait.Ask
        answers.read(current, tracker.commentThread("26")!!, approvers = null)
        return waits.read().getOrThrow().single() as Wait.Ask
    }

    private val replies get() = github.writes.filter { it.method == "POST" }

    private fun events(definition: EventDefinition) = recorded.filter { it.first == definition }.map { it.second }

    @Test
    fun `on the whole recorded thread the token owner's loop comment after the anchor is the answer, prefix dropped`() =
        runBlocking {
            thread(2309999990, 2310000000, 2310000001, 2310000002, 2310000003, 2310000004, 2310000005)

            val wait = read()

            assertTrue(wait.answered)
            assertEquals("use the second option", wait.answer)
            assertEquals("octocat", wait.answeredBy)
            assertEquals(
                listOf(
                    mapOf(
                        Tracker.BY to "octocat",
                        Tracker.CHARS to "21",
                        Comments.VIA to Comments.VIA_COMMENT,
                        Comments.COMMENT_ID to "2310000005",
                    ),
                ),
                events(QuestionAnswered),
            )
            // The stranger and the edited comment, once each; the rest is skipped with no record.
            assertEquals(
                listOf("2310000002" to CommentIgnored.NOT_APPROVER, "2310000003" to CommentIgnored.EDITED),
                events(CommentIgnored).map { it[Comments.COMMENT_ID] to it[Tracker.REASON] },
            )
            // One reply to the edited comment, one to the answer, none to the stranger, each with Loop's marker.
            assertEquals(2, replies.size)
            assertTrue(replies.all { LoopMarker.TEXT in it.body.orEmpty() })
        }

    @Test
    fun `a comment without the prefix is never an answer`() =
        runBlocking {
            thread(2310000000, 2310000001)

            assertFalse(read().answered)
            assertEquals(emptyList(), recorded)
            assertEquals(emptyList(), replies)
        }

    @Test
    fun `a loop comment by someone outside approvers is never an answer and gets no reply`() =
        runBlocking {
            thread(2310000000, 2310000002)

            assertFalse(read().answered)
            assertEquals(listOf(CommentIgnored.NOT_APPROVER), events(CommentIgnored).map { it[Tracker.REASON] })
            assertEquals(emptyList(), replies)
        }

    @Test
    fun `a loop comment before the anchor is never an answer, though the host's clock is ahead of both`() =
        runBlocking {
            thread(2309999990, 2310000000)

            assertFalse(read().answered)
            assertEquals(emptyList(), recorded)
        }

    @Test
    fun `a loop comment edited before it was read is never an answer`() =
        runBlocking {
            thread(2310000000, 2310000003)

            assertFalse(read().answered)
            assertEquals(listOf(CommentIgnored.EDITED), events(CommentIgnored).map { it[Tracker.REASON] })
            assertEquals(1, replies.size)
        }

    @Test
    fun `a loop comment with Loop's marker is never an answer`() =
        runBlocking {
            thread(2310000000, 2310000004)

            assertFalse(read().answered)
            assertEquals(emptyList(), recorded)
        }

    @Test
    fun `a loop comment this Loop posted is never an answer, even with its marker removed`() =
        runBlocking {
            github.on("POST", "${RecordedGitHub.issueUrl(26)}/comments", posted(2310000006, "2026-12-15T10:06:00Z"))
            tracker.addComment("26", IssueComment("loop", clock.now(), "loop: posted by Loop")).getOrThrow()
            val own =
                JsonObject(
                    mapOf(
                        "id" to JsonPrimitive(2310000006),
                        "user" to JsonObject(mapOf("login" to JsonPrimitive("octocat"))),
                        "created_at" to JsonPrimitive("2026-12-15T10:06:00Z"),
                        "updated_at" to JsonPrimitive("2026-12-15T10:06:00Z"),
                        "body" to JsonPrimitive("loop: posted by Loop"),
                    ),
                )
            val anchorItem = (RecordedGitHub.recordedJson("issue-comments-op01") as JsonArray)[1]
            github.on(RecordedGitHub.commentsUrl(26), RecordedGitHub.response(200, JsonArray(listOf(anchorItem, own)).toString()))
            val before = replies.size

            assertFalse(read().answered)
            assertEquals(emptyList(), recorded)
            assertEquals(before, replies.size)
        }

    @Test
    fun `a later tick reads nothing again, no second record, no second reply, Loop's replies never read back`() =
        runBlocking {
            thread(2310000000, 2310000002, 2310000003)
            read()
            val first = replies.size
            // GitHub now lists Loop's reply too, with the marker the adapter added.
            val reply =
                JsonObject(
                    mapOf(
                        "id" to JsonPrimitive(2310000100),
                        "user" to JsonObject(mapOf("login" to JsonPrimitive("octocat"))),
                        "created_at" to JsonPrimitive("2026-12-15T10:30:00Z"),
                        "updated_at" to JsonPrimitive("2026-12-15T10:30:00Z"),
                        "body" to JsonPrimitive(replies.single().body.orEmpty()),
                    ),
                )
            val items =
                (RecordedGitHub.recordedJson("issue-comments-op01") as JsonArray).filter {
                    (it as JsonObject)["id"].toString() in
                        setOf("2310000000", "2310000002", "2310000003")
                }
            github.on(RecordedGitHub.commentsUrl(26), RecordedGitHub.response(200, JsonArray(items + reply).toString()))

            read()
            read()

            assertEquals(first, replies.size)
            assertEquals(2, events(CommentIgnored).size)
            assertNull(
                store.records.values
                    .single()
                    .data[WaitingIssue.ANSWERED_AT],
            )
        }
}

/**
 * A GitHub API with no network: exact URLs answer with scripted responses, usually the recordings of the GitHub
 * adapter's tests (`loop.githubRecorded`), and every request is kept. Any other URL answers 404.
 */
internal class RecordedGitHub : GitHubTransport {
    data class Request(
        val url: String,
        val method: String,
        val body: String?,
    )

    val requests = mutableListOf<Request>()

    private val routes = mutableMapOf<String, GitHubResponse>()

    fun on(
        url: String,
        response: GitHubResponse,
    ) = on("GET", url, response)

    fun on(
        method: String,
        url: String,
        response: GitHubResponse,
    ) {
        routes["$method $url"] = response
    }

    val writes: List<Request> get() = requests.filter { it.method != "GET" }

    override suspend fun send(
        method: String,
        url: URI,
        headers: Map<String, String>,
        body: String?,
    ): GitHubResponse {
        requests += Request(url.toString(), method, body)
        // op-16: `since` is a hint the channel still filters after, so a route answers the whole thread for any since.
        val route = url.toString().replace(SINCE, "")
        return routes["$method $route"] ?: response(404, """{"message":"Not Found"}""")
    }

    companion object {
        const val API = "https://api.github.com"

        private val SINCE = Regex("&since=[^&]*")

        private val dir: Path
            get() = Path.of(System.getProperty("loop.githubRecorded") ?: fail("system property loop.githubRecorded is not set"))

        fun issueUrl(number: Int): String = "$API/repos/octocat/Hello-World/issues/$number"

        fun commentsUrl(number: Int): String = "${issueUrl(number)}/comments?per_page=100"

        /** The recorded response [name]: its body and its `.headers` file, `status: <code>` first. */
        fun recorded(name: String): GitHubResponse {
            val lines = dir.resolve("$name.headers").readLines().filter { it.isNotBlank() }
            val status =
                lines
                    .first()
                    .substringAfter(":")
                    .trim()
                    .toInt()
            val headers =
                lines.drop(1).associate { line ->
                    line.substringBefore(":").trim().lowercase() to listOf(line.substringAfter(":").trim())
                }
            return GitHubResponse(status, headers, dir.resolve("$name.json").readText())
        }

        /** The body of a recorded response, parsed. */
        fun recordedJson(name: String) = Json.parseToJsonElement(dir.resolve("$name.json").readText())

        fun response(
            status: Int,
            body: String,
        ) = GitHubResponse(status, mapOf("content-type" to listOf("application/json; charset=utf-8")), body)
    }
}

/** A clock that stands still. */
internal class TestClock(
    private val now: Instant,
) : Clock {
    override fun now(): Instant = now
}

/** An in-memory store of waits for the comment channel tests. */
internal class MemoryWaits : WaitingIssues {
    val records = mutableMapOf<String, WaitingIssue>()

    override suspend fun startWaiting(issue: WaitingIssue): Result<Unit> {
        records[issue.issueId] = issue
        return Result.success(Unit)
    }

    override suspend fun waitingIssues(projectId: ProjectId): Result<List<WaitingIssue>> =
        Result.success(records.values.filter { it.projectId == projectId })

    override suspend fun endWaiting(
        projectId: ProjectId,
        issueId: String,
    ): Result<Unit> {
        records.remove(issueId)
        return Result.success(Unit)
    }
}
