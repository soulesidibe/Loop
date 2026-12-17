package loop.tracker.github

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.IssueComment
import loop.api.TrackerError
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * op-01: the comment thread the comment channel reads, on the recorded thread `issue-comments-op01`: every comment with
 * its id, author, GitHub's own `created_at` and `updated_at`, and whether Loop posted it; and the token's owner.
 */
class GitHubCommentThreadTest {
    private val github = FakeGitHub()
    private val clock = TestClock(Instant.parse("2026-12-15T12:00:00Z"))

    private fun tracker() =
        GitHubTracker(
            GitHubTrackerSettings(
                owner = "octocat",
                repo = "Hello-World",
                token = "ghp_op01ThreadToken0123456789abcdefghijk",
                apiUrl = URI(FakeGitHub.API),
            ),
            github,
            clock,
        )

    @Test
    fun `the thread gives every comment with GitHub's ids and times, an edit and Loop's marker`() =
        runTest {
            github.on(FakeGitHub.commentsUrl(26), FakeGitHub.recorded("issue-comments-op01"))

            val comments = tracker().commentThread("26")!!.comments().getOrThrow()

            assertEquals(
                listOf("2309999990", "2310000000", "2310000001", "2310000002", "2310000003", "2310000004", "2310000005"),
                comments.map { it.id },
            )
            assertEquals(listOf("octocat", "octocat", "octocat", "mallory", "octocat", "octocat", "octocat"), comments.map { it.author })
            assertEquals(Instant.parse("2026-12-15T10:00:00Z"), comments[1].createdAt)
            assertEquals(listOf(false, false, false, false, true, false, false), comments.map { it.edited })
            assertEquals(listOf(false, true, false, false, false, true, false), comments.map { it.byLoop })
            assertEquals("Loop: use the second option", comments.last().text)
        }

    @Test
    fun `a comment this tracker posted is Loop's even without the marker in the thread`() =
        runTest {
            github.on("POST", "${FakeGitHub.issueUrl(26)}/comments", FakeGitHub.recorded("create-comment-26"))
            github.on(
                FakeGitHub.commentsUrl(26),
                FakeGitHub.json(listOf(FakeGitHub.comment("octocat", "2026-11-13T10:00:00Z", "loop: Done").withId(1146825))),
            )
            val tracker = tracker()

            tracker.addComment("26", IssueComment("loop", clock.now(), "Done")).getOrThrow()
            val comments = tracker.commentThread("26")!!.comments().getOrThrow()

            assertEquals(listOf(true), comments.map { it.byLoop })
        }

    @Test
    fun `the token's owner is read once from GET user`() =
        runTest {
            github.on("${FakeGitHub.API}/user", FakeGitHub.recorded("user"))
            val thread = tracker().commentThread("26")!!

            assertEquals("octocat", thread.tokenOwner().getOrThrow())
            assertEquals("octocat", thread.tokenOwner().getOrThrow())
            assertEquals(1, github.requests.count { it.url == "${FakeGitHub.API}/user" })
        }

    @Test
    fun `a comment with no id fails the read, and an id that is not an issue number has no thread`() =
        runTest {
            github.on(FakeGitHub.commentsUrl(26), FakeGitHub.response(200, """[{"created_at":"2026-12-15T10:00:00Z","body":"x"}]"""))

            assertIs<TrackerError.Malformed>(tracker().commentThread("26")!!.comments().exceptionOrNull())
            assertNull(tracker().commentThread("x"))
        }

    @Test
    fun `a read since a time asks GitHub with since in ISO-8601 UTC, cut to the second`() =
        runTest {
            val since = "${FakeGitHub.commentsUrl(26)}&since=2026-12-15T09:59:00Z"
            github.on(since, FakeGitHub.json(listOf(FakeGitHub.comment("octocat", "2026-12-15T10:00:00Z", "loop: yes").withId(7))))

            val comments = tracker().commentThread("26")!!.comments(Instant.parse("2026-12-15T09:59:00.750Z")).getOrThrow()

            assertEquals(listOf("7"), comments.map { it.id })
            assertEquals(listOf(since), github.requests.map { it.url })
        }

    @Test
    fun `the thread's origin is the host of its API`() {
        assertEquals("api.github.com", tracker().commentThread("26")!!.origin)
    }

    @Test
    fun `a second poll sends the ETag, and a 304 gives the comments read before with no other request`() =
        runTest {
            val url = "${FakeGitHub.commentsUrl(26)}&since=2026-12-15T09:59:00Z"
            val first =
                FakeGitHub.json(
                    listOf(FakeGitHub.comment("octocat", "2026-12-15T10:00:00Z", "loop: yes").withId(7)),
                    "ETag" to "W/\"a\"",
                )
            github.on(url, first, FakeGitHub.response(304, "", "ETag" to "W/\"a\""))
            val thread = tracker().commentThread("26")!!
            val since = Instant.parse("2026-12-15T09:59:00Z")

            val read = thread.comments(since).getOrThrow()
            val again = thread.comments(since).getOrThrow()

            assertEquals(read, again)
            assertEquals(listOf("7"), again.map { it.id })
            assertEquals(2, github.requests.size)
            assertNull(github.requests[0].headers["If-None-Match"])
            assertEquals("W/\"a\"", github.requests[1].headers["If-None-Match"])
        }

    @Test
    fun `a 304 on every page of a long thread gives every page read before`() =
        runTest {
            val page1 = FakeGitHub.commentsUrl(26)
            val page2 = FakeGitHub.commentsUrl(26, page = 2)
            val full = (1L..100L).map { FakeGitHub.comment("octocat", "2026-12-15T10:00:00Z", "c$it").withId(it) }
            github.on(
                page1,
                FakeGitHub.json(full, "ETag" to "\"p1\"", "Link" to "<$page2>; rel=\"next\""),
                FakeGitHub.response(304, "", "ETag" to "\"p1\""),
            )
            github.on(
                page2,
                FakeGitHub.json(listOf(FakeGitHub.comment("octocat", "2026-12-15T11:00:00Z", "c101").withId(101)), "ETag" to "\"p2\""),
                FakeGitHub.response(304, "", "ETag" to "\"p2\""),
            )
            val thread = tracker().commentThread("26")!!

            thread.comments().getOrThrow()
            val again = thread.comments().getOrThrow()

            assertEquals((1L..101L).map { it.toString() }, again.map { it.id })
            assertEquals(listOf(page1, page2, page1, page2), github.requests.map { it.url })
            assertEquals(listOf("\"p1\"", "\"p2\""), github.requests.drop(2).map { it.headers["If-None-Match"] })
        }

    @Test
    fun `a full last page is asked again without its ETag, so a new page behind it is read`() =
        runTest {
            val page1 = FakeGitHub.commentsUrl(26)
            val page2 = FakeGitHub.commentsUrl(26, page = 2)
            val full = (1L..100L).map { FakeGitHub.comment("octocat", "2026-12-15T10:00:00Z", "c$it").withId(it) }
            github.on(
                page1,
                FakeGitHub.json(full, "ETag" to "\"p1\""),
                FakeGitHub.json(full, "ETag" to "\"p1\"", "Link" to "<$page2>; rel=\"next\""),
            )
            github.on(page2, FakeGitHub.json(listOf(FakeGitHub.comment("octocat", "2026-12-15T11:00:00Z", "c101").withId(101))))
            val thread = tracker().commentThread("26")!!

            thread.comments().getOrThrow()
            val again = thread.comments().getOrThrow()

            assertEquals(101, again.size)
            assertNull(github.requests[1].headers["If-None-Match"])
        }

    @Test
    fun `a new comment changes the ETag, so the poll gives it and the next poll sends the new ETag`() =
        runTest {
            val url = FakeGitHub.commentsUrl(26)
            val one = FakeGitHub.comment("octocat", "2026-12-15T10:00:00Z", "first").withId(7)
            val two = FakeGitHub.comment("octocat", "2026-12-15T10:05:00Z", "loop: yes").withId(8)
            github.on(
                url,
                FakeGitHub.json(listOf(one), "ETag" to "\"a\""),
                FakeGitHub.json(listOf(one, two), "ETag" to "\"b\""),
                FakeGitHub.response(304, ""),
            )
            val thread = tracker().commentThread("26")!!

            thread.comments().getOrThrow()
            val second = thread.comments().getOrThrow()
            val third = thread.comments().getOrThrow()

            assertEquals(listOf("7", "8"), second.map { it.id })
            assertEquals(second, third)
            assertEquals(listOf(null, "\"a\"", "\"b\""), github.requests.map { it.headers["If-None-Match"] })
        }

    @Test
    fun `a comment Loop posts on the thread drops its ETag, so the next poll reads it whole`() =
        runTest {
            github.on("POST", "${FakeGitHub.issueUrl(26)}/comments", FakeGitHub.recorded("create-comment-26"))
            val url = FakeGitHub.commentsUrl(26)
            github.on(
                url,
                FakeGitHub.json(
                    listOf(FakeGitHub.comment("octocat", "2026-12-15T10:00:00Z", "first").withId(7)),
                    "ETag" to "\"a\"",
                ),
            )
            val tracker = tracker()
            val thread = tracker.commentThread("26")!!

            thread.comments().getOrThrow()
            tracker.addComment("26", IssueComment("loop", clock.now(), "Done")).getOrThrow()
            thread.comments().getOrThrow()

            assertEquals(listOf(null, null), github.requests.filter { it.method == "GET" }.map { it.headers["If-None-Match"] })
        }

    @Test
    fun `the ids of the comments this tracker posted stay bounded past their cap, the oldest forgotten first`() =
        runTest {
            var next = 5_000_000L
            github.writeFallback = { _, _, _ ->
                next += 1
                FakeGitHub.response(201, """{"id":$next,"created_at":"2026-12-15T10:00:00Z"}""")
            }
            val tracker = tracker()

            repeat(GitHubTracker.MAX_POSTED_COMMENTS + 5) {
                tracker.addComment("26", IssueComment("loop", clock.now(), "Done $it")).getOrThrow()
            }
            github.on(
                FakeGitHub.commentsUrl(26),
                FakeGitHub.json(
                    listOf(
                        FakeGitHub.comment("octocat", "2026-12-15T10:00:00Z", "oldest").withId(5_000_001),
                        FakeGitHub.comment("octocat", "2026-12-15T10:00:00Z", "newest").withId(next),
                    ),
                ),
            )

            assertEquals(GitHubTracker.MAX_POSTED_COMMENTS, tracker.postedCount)
            assertEquals(
                listOf(false, true),
                tracker
                    .commentThread("26")!!
                    .comments()
                    .getOrThrow()
                    .map { it.byLoop },
            )
        }
}

private fun JsonObject.withId(id: Long): JsonObject = JsonObject(this + ("id" to JsonPrimitive(id)))
