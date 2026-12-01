package loop.tracker.github

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** m5-14, story 157: which token shapes the preflight lets a pull request or tracker write with. */
class GitHubTokenShapeTest {
    private val rest = "m514Rest0123456789abcdefghijklmnopqrst"

    private fun problem(
        token: String,
        allowed: Boolean = false,
    ): String? = GitHubTokenShape.problem("tracker.provider.token", token, allowed, "tracker.provider.allow_classic_token")

    @Test
    fun `fine grained and installation tokens pass`() {
        assertNull(problem("github_pat_$rest"))
        assertNull(problem("ghs_$rest"))
    }

    @Test
    fun `every other GitHub prefix is refused, naming the setting, the prefix and the way out, never the rest`() {
        for (prefix in listOf("ghp_", "gho_", "ghu_", "ghr_")) {
            val message = assertNotNull(problem(prefix + rest), prefix)

            assertEquals(
                "tracker.provider.token is a token with the prefix $prefix, which is neither fine grained (github_pat_) nor a GitHub " +
                    "App installation token (ghs_), so a leaked copy could reach every repository of its owner. Give a fine grained " +
                    "token, or set tracker.provider.allow_classic_token: true",
                message,
            )
            assertFalse(rest in message, message)
        }
    }

    @Test
    fun `a token with no GitHub prefix is refused without quoting any of it`() {
        for (token in listOf(rest, "0123456789abcdef0123456789abcdef01234567", "GITHUB_PAT_$rest", "gh_$rest")) {
            val message = assertNotNull(problem(token), token)

            assertContains(message, "a token with no GitHub prefix")
            assertFalse(token.take(6) in message, message)
        }
    }

    @Test
    fun `allow_classic_token lets any shape pass`() {
        for (token in listOf("ghp_$rest", "gho_$rest", rest)) assertNull(problem(token, allowed = true), token)
    }
}
