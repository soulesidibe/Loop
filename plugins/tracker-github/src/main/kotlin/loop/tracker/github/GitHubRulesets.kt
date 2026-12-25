package loop.tracker.github

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import loop.api.TrackerError
import java.net.URI
import java.net.URLEncoder
import kotlin.coroutines.cancellation.CancellationException

/** What GitHub says about the rules of one branch (m5-28): the rules [GitHubRulesets.read] read, or why it could not. */
sealed interface BranchRules {
    /**
     * The rules read, by their GitHub `type`, such as `pull_request`, `non_fast_forward` and `deletion`. GitHub has no
     * rule for a direct push: a required pull request is what refuses one, and so does `update`, which lets no one
     * update the branch.
     */
    data class Read(
        val types: Set<String>,
        /** The most approvals that a pull request rule requires, 0 when none does. GitHub blocks a merge without them. */
        val approvals: Int = 0,
    ) : BranchRules {
        val pullRequestRequired: Boolean get() = PULL_REQUEST in types

        val directPushRefused: Boolean get() = pullRequestRequired || UPDATE in types

        val forcePushRefused: Boolean get() = NON_FAST_FORWARD in types

        val deletionRefused: Boolean get() = DELETION in types

        /** True when a pull request is required and a direct push, a force push and a deletion are refused. */
        val protected: Boolean get() = pullRequestRequired && directPushRefused && forcePushRefused && deletionRefused
    }

    /** The rules could not be read: [reason] says why, as a clause with no final period, never naming the token. */
    data class Unreadable(
        val reason: String,
    ) : BranchRules

    /**
     * Loop-553: GitHub refused the read because the plan of the repository's owner has no rulesets on a private
     * repository, a 403 asking to upgrade. The owner cannot change this in Loop, so it is no warning.
     */
    data object NotOnPlan : BranchRules

    companion object {
        const val PULL_REQUEST: String = "pull_request"
        const val UPDATE: String = "update"
        const val NON_FAST_FORWARD: String = "non_fast_forward"
        const val DELETION: String = "deletion"
    }
}

/**
 * The rules that apply to a branch of [owner]/[repo] through [client] (m5-28, story 158), whatever ruleset they come
 * from, read with `GET /repos/{owner}/{repo}/rules/branches/{branch}`. `loop status` shows them for the base of each pull
 * request repository. One request, sent once, with the rate limit hold of the shared [GitHubClient].
 */
class GitHubRulesets(
    private val client: GitHubClient,
    private val owner: String,
    private val repo: String,
) {
    /**
     * The rules of [branch], never thrown but for cancellation: any failure is [BranchRules.Unreadable], but for a 403
     * asking to upgrade the plan, a private repository on a plan with no rulesets, which is [BranchRules.NotOnPlan]
     * (Loop-553). Another 403, such as a token without the permission, and a 404, a token with no access to the
     * repository, say what GitHub answered; so do an unreachable GitHub, a rate limit and an answer that is not a list of rules. A [branch]
     * that is not a branch name Loop reads ([GitPush.isBaseName]) sends no request. Since Loop-201 a request that cannot
     * be sent, such as a token holding a line ending that no header accepts, is unreadable too, its reason never quoting
     * the request.
     */
    suspend fun read(branch: String): BranchRules {
        if (!GitPush.isBaseName(branch)) {
            val shown = GitHubClient.short(branch.map { if (it.isISOControl()) '?' else it }.joinToString(""))
            return BranchRules.Unreadable("\"$shown\" is not a branch name Loop reads")
        }
        val path = branch.split('/').joinToString("/") { URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20") }
        val url = URI("${client.apiUrl}/repos/$owner/$repo/rules/branches/$path")
        val response =
            try {
                client.send("GET", url, absent = emptySet()) ?: error("no status is absent for a rules read")
            } catch (e: CancellationException) {
                throw e
            } catch (e: TrackerError.Status) {
                val message = e.message.orEmpty().substringAfter("${e.status}: ")
                // Loop-553: GitHub asks to upgrade to Pro (a user) or Team (an organization) on a private repository.
                if (e.status == 403 && message.startsWith(UPGRADE)) return BranchRules.NotOnPlan
                return BranchRules.Unreadable("GitHub answered ${e.status}: $message")
            } catch (e: TrackerError.RateLimited) {
                return BranchRules.Unreadable("GitHub's rate limit is exhausted" + (e.retryAt?.let { ", requests resume at $it" } ?: ""))
            } catch (e: TrackerError.Unavailable) {
                return BranchRules.Unreadable("GitHub cannot be reached: ${e.message}")
            } catch (e: IllegalArgumentException) {
                // Loop-201: the JDK refuses a header value holding a line ending, such as a token read from a CRLF file.
                // Its message quotes the header, the token included, so it is never shown.
                return BranchRules.Unreadable(REFUSED_HEADER)
            } catch (e: Exception) {
                // Loop-201: any other failure is unreadable too, named by its class alone for the same reason.
                return BranchRules.Unreadable("the request could not be sent, ${e.javaClass.simpleName}")
            }
        val rules =
            runCatching { GitHubClient.parse(response.body, url) }.getOrNull() as? JsonArray
                ?: return BranchRules.Unreadable(NOT_RULES)
        val types =
            rules.map { rule ->
                ((rule as? JsonObject)?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return BranchRules.Unreadable(NOT_RULES)
            }
        val approvals =
            rules.maxOfOrNull { rule ->
                val parameters = (rule as? JsonObject)?.get("parameters") as? JsonObject
                (parameters?.get(REQUIRED_APPROVALS) as? JsonPrimitive)?.intOrNull ?: 0
            }
        return BranchRules.Read(types.toSet(), approvals ?: 0)
    }

    override fun toString(): String = "GitHubRulesets($owner/$repo, ${client.apiUrl})"

    private companion object {
        const val UPGRADE = "Upgrade to GitHub "

        const val REQUIRED_APPROVALS = "required_approving_review_count"

        const val NOT_RULES = "GitHub answered with something that is not a list of rules"

        const val REFUSED_HEADER =
            "the request could not be sent, the token or another header holds a character a header refuses, such as a line ending"
    }
}
