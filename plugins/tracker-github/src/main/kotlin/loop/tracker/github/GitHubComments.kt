package loop.tracker.github

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import loop.api.LoopMarker
import loop.api.ThreadComment
import loop.api.TrackerError
import java.net.URI
import kotlin.time.Instant

/**
 * The comment threads of GitHub issues and pull requests as the comment channel reads them (op-01, op-03): the
 * conversation of a pull request is the comment thread of the issue of the same number, so both read alike.
 */
internal object GitHubComments {
    /** The most pages of one thread read, as for the issues. */
    const val MAX_PAGES: Int = 100

    /** The page size of a thread read. */
    const val PAGE_SIZE: Int = 100

    private const val GHOST = "ghost"

    private const val NOT_MODIFIED = 304

    /**
     * Every comment of the thread at [first], oldest first, page by page through [client] on [apiUrl]. A comment with no
     * id or no readable `created_at` fails the read, since the comment channel could not place it; a missing `updated_at`
     * is its creation time. One [posted] holds, that carries [LoopMarker], or whose author is the bot login of the
     * client's GitHub App (op-07), is [ThreadComment.byLoop].
     *
     * op-16: with [since], GitHub gives only the comments updated at or after it, `since` cut to the second, in UTC. With
     * a [cache], each page is asked with the `ETag` it last had, and a `304 Not Modified`, which GitHub does not count
     * against the rate limit, gives the comments of that page as last read, with no parse.
     */
    suspend fun read(
        client: GitHubClient,
        first: URI,
        apiUrl: URI,
        since: Instant? = null,
        cache: CommentCache? = null,
        posted: (String) -> Boolean,
    ): List<ThreadComment> {
        val start = since?.let { URI("$first&since=${Instant.fromEpochSeconds(it.epochSeconds)}") } ?: first
        val known = cache?.pages(start.toString()).orEmpty().associateBy { it.url }
        var url: URI? = start
        val seenPages = mutableSetOf<String>()
        val pages = mutableListOf<CommentCache.Page>()
        val bot = client.botLogin()
        while (url != null) {
            if (seenPages.size == MAX_PAGES) throw TrackerError.Pagination("more than $MAX_PAGES pages of comments")
            if (!seenPages.add(url.toString())) throw TrackerError.Pagination("the next page link repeats $url")
            val page = known[url.toString()]?.takeIf { it.etag != null && (it.next != null || it.comments.size < PAGE_SIZE) }
            // GitHub's ETag covers the body alone: a full last page keeps it when a comment opens the page after it.
            val extra = page?.etag?.let { mapOf("If-None-Match" to it) }.orEmpty()
            val response = client.exchange("GET", url, expected = if (page != null) setOf(NOT_MODIFIED) else emptySet(), extra = extra)
            val read =
                if (page != null && response.status == NOT_MODIFIED) {
                    page
                } else {
                    val items = GitHubClient.parse(response.body, url) as? JsonArray ?: throw TrackerError.Malformed(url.toString())
                    val comments =
                        items.mapIndexed { index, element ->
                            comment(element, posted, bot) ?: throw TrackerError.Malformed("$url, comment $index")
                        }
                    CommentCache.Page(url.toString(), response.header("etag"), comments, GitHubClient.nextPage(response, url, apiUrl))
                }
            pages += read
            url = read.next
        }
        cache?.keep(start.toString(), pages)
        return pages.flatMap { it.comments }.distinctBy { it.id }
    }

    /**
     * op-16: the host the ids of the comments read on [apiUrl] belong to, lowercase, with its port when not the default.
     * GitHub and every GitHub Enterprise instance number their comments apart.
     */
    fun origin(apiUrl: URI): String {
        val host = apiUrl.host?.lowercase() ?: apiUrl.authority.orEmpty().lowercase()
        return if (apiUrl.port == -1) host else "$host:${apiUrl.port}"
    }

    /** One comment of a thread, null when it has no id or no readable `created_at`. */
    private fun comment(
        element: JsonElement,
        posted: (String) -> Boolean,
        bot: String?,
    ): ThreadComment? {
        val item = element as? JsonObject ?: return null
        val id = item.commentId() ?: return null
        val created = item.string("created_at")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
        val updated = item.string("updated_at")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: created
        val login = (item["user"] as? JsonObject)?.string("login")?.trim()?.takeIf { it.isNotEmpty() } ?: GHOST
        val text = item.string("body").orEmpty()
        val byBot = bot != null && login.equals(bot, ignoreCase = true)
        return ThreadComment(id, login, created, updated, text, byLoop = posted(id) || LoopMarker.carries(text) || byBot)
    }

    /**
     * The login of the token's account, `GET /user` on [apiUrl]. A GitHub App has no account to approve with, and GitHub
     * refuses `GET /user` to its token, so for one this fails with [TrackerError.Rejected] naming `channel.approvers`
     * before any request (op-07), so no failure of another request hides that sentence.
     */
    suspend fun owner(
        client: GitHubClient,
        apiUrl: URI,
    ): String {
        if (client.postsAsApp) {
            throw TrackerError.Rejected("Loop posts as a GitHub App, which is no approver, write channel.approvers")
        }
        val url = URI("${apiUrl.toString().trimEnd('/')}/user")
        val response = client.send("GET", url, absent = emptySet()) ?: error("no status is absent for the user")
        return (GitHubClient.parse(response.body, url) as? JsonObject)?.string("login")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw TrackerError.Malformed(url.toString())
    }

    /** A comment's numeric `id` as text, null when it is missing or not a positive whole number. */
    fun JsonObject.commentId(): String? =
        (this["id"] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.longOrNull
            ?.takeIf { it > 0 }
            ?.toString()

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
