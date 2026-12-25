package loop.tracker.github

import kotlinx.coroutines.test.runTest
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * m5-28, story 158: the rules that apply to a base branch, read with `GET /repos/{owner}/{repo}/rules/branches/{branch}`
 * on the playground recordings of m5-06: a protected base, an unprotected one and a read the token may not make.
 */
class GitHubRulesetsTest {
    private val token = "github_pat_m528RulesToken0123456789abcdefghijk"
    private val github = FakeGitHub()
    private val clock = TestClock(Instant.parse("2026-12-02T12:00:00Z"))

    private val rulesUrl = "${FakeGitHub.API}/repos/owner/playground/rules/branches"

    private fun rulesets() = GitHubRulesets(GitHubClient(URI(FakeGitHub.API), token, github, clock), "owner", "playground")

    @Test
    fun `a base with the ruleset requires a pull request and refuses a direct push, a force push and a deletion`() =
        runTest {
            github.on("$rulesUrl/main", FakeGitHub.recorded("rules-branch-main"))

            val rules = assertIs<BranchRules.Read>(rulesets().read("main"))

            assertTrue(rules.pullRequestRequired)
            assertTrue(rules.directPushRefused)
            assertTrue(rules.forcePushRefused)
            assertTrue(rules.deletionRefused)
            assertTrue(rules.protected)
            assertEquals(listOf("$rulesUrl/main"), github.requests.map { it.url })
            assertEquals("Bearer $token", github.requests.single().headers["Authorization"])
        }

    @Test
    fun `the approvals are the most that a pull request rule requires, 0 with none`() =
        runTest {
            val rule = { count: String -> """{"type":"pull_request","parameters":{"required_approving_review_count":$count}}""" }
            github.on("$rulesUrl/main", FakeGitHub.recorded("rules-branch-main"))
            github.on("$rulesUrl/reviewed", GitHubResponse(200, emptyMap(), "[${rule("1")},${rule("2")},{\"type\":\"deletion\"}]"))
            github.on("$rulesUrl/odd", GitHubResponse(200, emptyMap(), "[${rule("\"many\"")}]"))

            assertEquals(0, assertIs<BranchRules.Read>(rulesets().read("main")).approvals)
            assertEquals(2, assertIs<BranchRules.Read>(rulesets().read("reviewed")).approvals)
            assertEquals(0, assertIs<BranchRules.Read>(rulesets().read("odd")).approvals)
        }

    @Test
    fun `a base with no ruleset is read and not protected`() =
        runTest {
            github.on("$rulesUrl/main", FakeGitHub.recorded("rules-branch-none"))

            val rules = assertIs<BranchRules.Read>(rulesets().read("main"))

            assertFalse(rules.pullRequestRequired)
            assertFalse(rules.directPushRefused)
            assertFalse(rules.forcePushRefused)
            assertFalse(rules.deletionRefused)
            assertFalse(rules.protected)
        }

    @Test
    fun `a release base keeps its slash in the path and holds the pull request rule alone`() =
        runTest {
            github.on("$rulesUrl/release/1.0", FakeGitHub.recorded("rules-branch-release"))

            val rules = assertIs<BranchRules.Read>(rulesets().read("release/1.0"))

            assertTrue(rules.pullRequestRequired)
            assertTrue(rules.directPushRefused)
            assertFalse(rules.forcePushRefused)
            assertFalse(rules.deletionRefused)
            assertFalse(rules.protected)
        }

    // Loop-553: the name is the one m5-28 gave. Since Loop-553 this answer is NotOnPlan, not Unreadable.
    @Test
    fun `a private repository on a free plan refuses the read, so protection is unknown`() =
        runTest {
            github.on("$rulesUrl/main", FakeGitHub.recorded("rules-branch-unavailable"))

            assertEquals(BranchRules.NotOnPlan, rulesets().read("main"))
        }

    @Test
    fun `Loop-553 an organization on a free plan names GitHub Team, and the rules are not on this plan either`() =
        runTest {
            github.on(
                "$rulesUrl/main",
                FakeGitHub.response(403, """{"message":"Upgrade to GitHub Team to enable this feature.","status":"403"}"""),
            )

            assertEquals(BranchRules.NotOnPlan, rulesets().read("main"))
        }

    @Test
    fun `Loop-553 a 403 of a token without the permission stays unreadable`() =
        runTest {
            github.on(
                "$rulesUrl/main",
                FakeGitHub.response(403, """{"message":"Resource not accessible by personal access token","status":"403"}"""),
            )

            val rules = assertIs<BranchRules.Unreadable>(rulesets().read("main"))

            assertEquals("GitHub answered 403: Resource not accessible by personal access token", rules.reason)
        }

    @Test
    fun `a token with no access to the repository reads a 404, so protection is unknown`() =
        runTest {
            github.on("$rulesUrl/main", FakeGitHub.recorded("rules-branch-not-found"))

            val rules = assertIs<BranchRules.Unreadable>(rulesets().read("main"))

            assertEquals("GitHub answered 404: Not Found", rules.reason)
        }

    @Test
    fun `an unreachable GitHub, a rate limit and an answer that is not a list of rules are unknown too`() =
        runTest {
            github.unreachable = true
            assertContains(assertIs<BranchRules.Unreadable>(rulesets().read("main")).reason, "GitHub cannot be reached")

            github.unreachable = false
            github.on("$rulesUrl/main", FakeGitHub.recorded("rate-limited"))
            assertContains(assertIs<BranchRules.Unreadable>(rulesets().read("main")).reason, "rate limit")

            val fresh = FakeGitHub()
            fresh.on("$rulesUrl/main", FakeGitHub.response(200, """{"type":"deletion"}"""))
            val read = GitHubRulesets(GitHubClient(URI(FakeGitHub.API), token, fresh, clock), "owner", "playground").read("main")
            assertEquals("GitHub answered with something that is not a list of rules", assertIs<BranchRules.Unreadable>(read).reason)
        }

    @Test
    fun `Loop-201 a token a header refuses, a trailing carriage return or a line separator, is unknown and never thrown`() =
        runTest {
            listOf("$token\r", "$token\u2028").forEach { refused ->
                // The JDK request builder refuses the header before any connection, so the closed port is never reached.
                val client = GitHubClient(URI("http://127.0.0.1:9/api"), refused, JdkGitHubTransport(), clock)

                val rules = assertIs<BranchRules.Unreadable>(GitHubRulesets(client, "owner", "playground").read("main"))

                assertEquals(
                    "the request could not be sent, the token or another header holds a character a header refuses, such as a line ending",
                    rules.reason,
                )
                assertFalse(token in rules.reason)
            }
        }

    @Test
    fun `a base that is not a branch name sends no request`() =
        runTest {
            val rules = assertIs<BranchRules.Unreadable>(rulesets().read("main..x"))

            assertContains(rules.reason, "is not a branch name")
            assertEquals(emptyList(), github.requests)
        }
}
