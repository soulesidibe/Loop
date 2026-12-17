package loop.tracker.github

import kotlinx.coroutines.test.runTest
import loop.api.DeliveryError
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * op-03: the conversation of a pull request the comment channel reads for a wait that holds one, on the recorded
 * conversation `pull-comments-op03`: the comments of the issue of the pull request's number, never its review comments
 * or reviews; and the token's owner, the default approver.
 */
class GitHubPullRequestThreadTest {
    private val tmp: Path = createTempDirectory("github-pull-request-thread")
    private val github = FakeGitHub()

    private val delivery =
        GitHubDelivery(
            owner = "octocat",
            repo = "Hello-World",
            token = "ghp_op03ThreadToken0123456789abcdefghijk",
            projectDir = tmp,
            apiUrl = URI(FakeGitHub.API),
            transport = github,
            clock = TestClock(Instant.parse("2026-12-15T12:00:00Z")),
        )

    @Test
    fun `the conversation of a pull request of the repository is read from its issue comments, never its reviews`() =
        runTest {
            github.on(FakeGitHub.commentsUrl(31), FakeGitHub.recorded("pull-comments-op03"))

            val thread = assertNotNull(delivery.pullRequestThread("https://github.com/octocat/Hello-World/pull/31"))
            val comments = thread.comments().getOrThrow()

            assertEquals(listOf("2320000020"), comments.map { it.id })
            assertEquals("octocat", comments.single().author)
            assertEquals(Instant.parse("2026-12-15T10:20:00Z"), comments.single().createdAt)
            assertEquals("loop: looks good, merge it", comments.single().text)
            assertEquals(listOf(FakeGitHub.commentsUrl(31)), github.requests.map { it.url })
            assertTrue(github.requests.none { "/pulls/" in it.url })
        }

    @Test
    fun `the conversation is read since a time, its ETag sent on the next poll and a 304 answered from the first read`() =
        runTest {
            val url = "${FakeGitHub.commentsUrl(31)}&since=2026-12-15T10:00:00Z"
            github.on(
                url,
                FakeGitHub.recorded("pull-comments-op03").let { it.copy(headers = it.headers + ("etag" to listOf("\"c\""))) },
                FakeGitHub.response(304, ""),
            )
            val thread = assertNotNull(delivery.pullRequestThread("https://github.com/octocat/Hello-World/pull/31"))
            val since = Instant.parse("2026-12-15T10:00:00Z")

            val read = thread.comments(since).getOrThrow()
            val again = thread.comments(since).getOrThrow()

            assertEquals(listOf("2320000020"), again.map { it.id })
            assertEquals(read, again)
            assertEquals(listOf(url, url), github.requests.map { it.url })
            assertEquals(listOf(null, "\"c\""), github.requests.map { it.headers["If-None-Match"] })
        }

    @Test
    fun `the conversation's origin is the host of the delivery's API, apart from another instance's`() {
        val enterprise =
            GitHubDelivery(
                owner = "octocat",
                repo = "Hello-World",
                token = "ghp_op03ThreadToken0123456789abcdefghijk",
                projectDir = tmp,
                apiUrl = URI("https://ghe.example.com/api/v3"),
                transport = github,
            )

        assertEquals("api.github.com", delivery.pullRequestThread("https://github.com/octocat/Hello-World/pull/31")?.origin)
        assertEquals("ghe.example.com", enterprise.pullRequestThread("https://ghe.example.com/octocat/Hello-World/pull/31")?.origin)
    }

    @Test
    fun `the token's owner is read once and kept`() =
        runTest {
            github.on("${FakeGitHub.API}/user", FakeGitHub.recorded("user"))
            val thread = assertNotNull(delivery.pullRequestThread("https://github.com/octocat/Hello-World/pull/31"))

            assertEquals("octocat", thread.tokenOwner().getOrThrow())
            assertEquals("octocat", thread.tokenOwner().getOrThrow())
            assertEquals(1, github.requests.size)
        }

    @Test
    fun `a URL that is not a pull request of the repository has no conversation`() {
        assertNull(delivery.pullRequestThread("https://github.com/someone/else/pull/31"))
        assertNull(delivery.pullRequestThread("https://github.com/octocat/Hello-World/issues/31"))
        assertNull(delivery.pullRequestThread("https://github.com/octocat/Hello-World/pull/31/files"))
        assertNull(delivery.pullRequestThread("https://github.com/octocat/Hello-World/pull/-1"))
        assertNull(delivery.pullRequestThread("not a url at all"))
    }

    @Test
    fun `a conversation GitHub cannot give is a delivery failure, not a throw`() =
        runTest {
            val thread = assertNotNull(delivery.pullRequestThread("https://github.com/octocat/Hello-World/pull/31"))

            val read = thread.comments()

            assertIs<DeliveryError>(read.exceptionOrNull())
        }
}
