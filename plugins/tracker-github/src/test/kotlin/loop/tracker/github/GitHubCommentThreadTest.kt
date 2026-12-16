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
}

private fun JsonObject.withId(id: Long): JsonObject = JsonObject(this + ("id" to JsonPrimitive(id)))
