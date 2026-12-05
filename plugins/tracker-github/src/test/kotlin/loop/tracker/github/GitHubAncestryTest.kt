package loop.tracker.github

import kotlinx.coroutines.test.runTest
import loop.api.DeliveryError
import loop.api.PullRequestState
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * m5-29: the reads of the remote part of the audit on GitHub, on the compare answers m5-06 recorded from the playground:
 * a commit is reachable from a branch when the compare of the branch with it says `behind` or `identical`, not when it
 * says `diverged` or `ahead`, nor when GitHub does not know the commit. The release branches come from the matching
 * refs, a pull request by its number from its own read.
 */
class GitHubAncestryTest {
    private val github = FakeGitHub()
    private val clock = TestClock(Instant.parse("2026-12-05T10:00:00Z"))

    @TempDir
    lateinit var projectDir: Path

    private val repoUrl = "${FakeGitHub.API}/repos/owner/playground"

    private fun delivery(base: String = "main") =
        GitHubDelivery(
            owner = "owner",
            repo = "playground",
            token = "ghp_m529AncestryToken0123456789abcdefghij",
            projectDir = projectDir,
            apiUrl = URI(FakeGitHub.API),
            base = base,
            env = emptyMap(),
            transport = github,
            clock = clock,
        )

    private fun compareUrl(
        branch: String,
        sha: String,
    ) = "$repoUrl/compare/$branch...$sha"

    @Test
    fun `GitHub reads the ancestry of a commit`() {
        assertTrue(delivery().readsAncestry)
    }

    @Test
    fun `the head of a merged pull request is reachable from main, its compare says behind`() =
        runTest {
            github.on(compareUrl("main", MERGED_HEAD), FakeGitHub.recorded("compare-reachable"))

            assertEquals(true, delivery().reachable(MERGED_HEAD, "main").getOrThrow())
            assertEquals(listOf("GET" to compareUrl("main", MERGED_HEAD)), github.requests.map { it.method to it.url })
        }

    @Test
    fun `the tip of a branch never merged is not reachable from main, its compare says diverged`() =
        runTest {
            github.on(compareUrl("main", NEVER_MERGED), FakeGitHub.recorded("compare-not-reachable"))

            assertEquals(false, delivery().reachable(NEVER_MERGED, "main").getOrThrow())
        }

    @Test
    fun `a commit below a release branch is reachable from it`() =
        runTest {
            github.on(compareUrl("release/1.0", RELEASE_PARENT), FakeGitHub.recorded("compare-release-reachable"))

            assertEquals(true, delivery().reachable(RELEASE_PARENT, "release/1.0").getOrThrow())
            assertEquals(listOf(compareUrl("release/1.0", RELEASE_PARENT)), github.requests.map { it.url })
        }

    @Test
    fun `identical is reachable, ahead is not`() =
        runTest {
            github.on(compareUrl("main", NEVER_MERGED), FakeGitHub.response(200, """{"status":"identical","ahead_by":0}"""))
            assertEquals(true, delivery().reachable(NEVER_MERGED, "main").getOrThrow())
            github.on(compareUrl("main", NEVER_MERGED), FakeGitHub.response(200, """{"status":"ahead","ahead_by":2}"""))
            assertEquals(false, delivery().reachable(NEVER_MERGED, "main").getOrThrow())
        }

    @Test
    fun `a commit GitHub does not know, answered 404, is not reachable`() =
        runTest {
            github.on(compareUrl("main", NEVER_MERGED), FakeGitHub.recorded("issue-not-found"))

            assertEquals(false, delivery().reachable(NEVER_MERGED, "main").getOrThrow())
        }

    @Test
    fun `a compare that cannot be read is permanent, 502, a rate limit or unreachable is unavailable`() =
        runTest {
            for (body in listOf("""{"status":"sideways"}""", """{"ahead_by":0}""", "not json")) {
                github.on(compareUrl("main", NEVER_MERGED), FakeGitHub.response(200, body))
                assertIs<DeliveryError.Rejected>(delivery().reachable(NEVER_MERGED, "main").exceptionOrNull(), body)
            }
            github.on(compareUrl("main", NEVER_MERGED), FakeGitHub.recorded("write-forbidden"))
            assertIs<DeliveryError.Rejected>(delivery().reachable(NEVER_MERGED, "main").exceptionOrNull())
            github.on(compareUrl("main", NEVER_MERGED), FakeGitHub.response(502, "Bad Gateway"))
            assertIs<DeliveryError.Unavailable>(delivery().reachable(NEVER_MERGED, "main").exceptionOrNull())
            github.on(compareUrl("main", NEVER_MERGED), FakeGitHub.recorded("rate-limited"))
            assertIs<DeliveryError.Unavailable>(delivery().reachable(NEVER_MERGED, "main").exceptionOrNull())
        }

    @Test
    fun `a commit that is not a full id or a branch Loop does not read sends nothing`() =
        runTest {
            assertIs<DeliveryError.Rejected>(delivery().reachable("056f58b", "main").exceptionOrNull())
            assertIs<DeliveryError.Rejected>(delivery().reachable(NEVER_MERGED, "main..x").exceptionOrNull())
            assertEquals(emptyList(), github.requests)
        }

    @Test
    fun `the release branches are the matching refs under heads release`() =
        runTest {
            val url = "$repoUrl/git/matching-refs/heads/release/?per_page=100"
            github.on(url, FakeGitHub.recorded("matching-refs-release"))

            assertEquals(listOf("release/1.0", "release/2.0"), delivery().releaseBranches().getOrThrow())
            assertEquals(listOf(url), github.requests.map { it.url })
        }

    @Test
    fun `no release branch is an empty list, an unreadable answer is permanent`() =
        runTest {
            val url = "$repoUrl/git/matching-refs/heads/release/?per_page=100"
            github.on(url, FakeGitHub.response(200, "[]"))
            assertEquals(emptyList(), delivery().releaseBranches().getOrThrow())
            github.on(url, FakeGitHub.response(200, """{"ref":"refs/heads/release/1.0"}"""))
            assertIs<DeliveryError.Rejected>(delivery().releaseBranches().exceptionOrNull())
        }

    @Test
    fun `a pull request read by its number gives its state and head`() =
        runTest {
            github.on("$repoUrl/pulls/7", FakeGitHub.recorded("pull-request-7-dirty"))

            val pull = delivery().pullRequest(7).getOrThrow()

            assertEquals(7, pull.number)
            assertEquals(PullRequestState.Open, pull.state)
            assertEquals("6dcb09b5b57875f334f61aebed695e2e4193db5e", pull.headSha)
            assertEquals(false, pull.created)
        }

    @Test
    fun `a pull request answer with no state or an unknown one is a failure, never read as open`() =
        runTest {
            val head = """"head":{"ref":"loop/m5-29","sha":"$NEVER_MERGED"}"""
            for (state in listOf("", """"state":null,""", """"state":"draft",""")) {
                val body = """{"number":7,"html_url":"https://github.com/owner/playground/pull/7",$state$head}"""
                github.on("$repoUrl/pulls/7", FakeGitHub.response(200, body))
                assertIs<DeliveryError.Rejected>(delivery().pullRequest(7).exceptionOrNull(), body)
            }
            val closed = """{"number":7,"html_url":"https://github.com/owner/playground/pull/7","state":"closed",$head}"""
            github.on("$repoUrl/pulls/7", FakeGitHub.response(200, closed))
            assertEquals(PullRequestState.Closed, delivery().pullRequest(7).getOrThrow().state)
        }

    private companion object {
        /** The head of pull request 14 of the playground, merged by Loop's token in m5-06. */
        const val MERGED_HEAD = "1f5043862e971cfad19bc8f96fa93c4bbeb4a619"

        /** The tip of `loop/m5-06-ancestry`, never merged. */
        const val NEVER_MERGED = "056f58b6b63506cc8aa12b67375ea453f64be21d"

        /** The first commit of `loop/m5-06-ancestry`, whose second commit is `release/1.0`. */
        const val RELEASE_PARENT = "71ce435137427d24eb6d11e1044c692fb48ac01c"
    }
}
