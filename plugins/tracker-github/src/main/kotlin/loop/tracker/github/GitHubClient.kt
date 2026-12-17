package loop.tracker.github

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.TrackerError
import java.io.IOException
import java.net.URI
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * One token's requests to the GitHub REST API, shared by [GitHubTracker] and [GitHubPullRequests] (m2-25). Every
 * request carries the token and GitHub's headers, a write its JSON body too, and is sent once, sent again only after
 * a 401 to a GitHub App, with a new token (op-14). After a rate limit answer, or a success that spends the last
 * request, no request is sent until GitHub's reset time, and every request fails fast with
 * [TrackerError.RateLimited]. Since m4-48 that [hold] is the one of the API origin and token, which [GitHubClients]
 * shares with every other client of the run for them (bl-50). [toString] never shows the token.
 */
class GitHubClient(
    /** The API root, such as `https://api.github.com`, with no trailing `/`. */
    val apiUrl: URI,
    /** op-07: the token each request carries, read right before it is sent, so a GitHub App's hourly token is current. */
    private val credential: GitHubCredential,
    private val transport: GitHubTransport = JdkGitHubTransport(),
    private val clock: Clock = Clock.System,
    /** The rate limit hold of this client's origin and token, its own unless [GitHubClients] shares one (m4-48). */
    private val hold: RateLimitHold = RateLimitHold(clock),
) {
    /** A client that sends the fixed [token]. */
    constructor(
        apiUrl: URI,
        token: String,
        transport: GitHubTransport = JdkGitHubTransport(),
        clock: Clock = Clock.System,
        hold: RateLimitHold = RateLimitHold(clock),
    ) : this(apiUrl, GitHubToken(token), transport, clock, hold)

    /**
     * op-07: the login of the GitHub App this client writes as, `<slug>[bot]`, read once from `GET /app`; null for a
     * token, whose account is a person.
     */
    suspend fun botLogin(): String? = (credential as? GitHubAppAuth)?.botLogin()

    /** op-07: true when this client sends a GitHub App's tokens, known with no request. */
    val postsAsApp: Boolean get() = credential is GitHubAppAuth

    private fun headers(
        token: String,
        write: Boolean,
        extra: Map<String, String>,
    ): Map<String, String> {
        val headers =
            mapOf(
                "Authorization" to "Bearer $token",
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to API_VERSION,
                "User-Agent" to USER_AGENT,
            )
        return (if (write) headers + ("Content-Type" to "application/json") else headers) + extra
    }

    /**
     * Sends one request, once, again only after a 401 to a GitHub App (op-14). The response on a success, null
     * when the status is in [absent]. Fails with [TrackerError.Unavailable] when GitHub cannot be reached, with
     * [TrackerError.RateLimited] while requests are held and on a rate limit answer, with [TrackerError.Status] on any
     * other non success. The [extra] headers go with GitHub's, such as `If-None-Match` (op-16).
     */
    suspend fun send(
        method: String,
        url: URI,
        absent: Set<Int>,
        body: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): GitHubResponse? = exchange(method, url, absent, body, extra).takeIf { it.status in SUCCESS }

    /**
     * Sends one request like [send], but returns the response when its status is a success or in [expected], so the
     * caller reads the body of an expected failure, such as a 422 that names its reason (m2-25).
     */
    suspend fun exchange(
        method: String,
        url: URI,
        expected: Set<Int>,
        body: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): GitHubResponse {
        val first = once(method, url, expected, body, extra)
        // op-14: a GitHub App's token refused with a 401, revoked by a reinstall, is sent again once with a new token.
        // GitHub did nothing with a request it refused this way, so a write is sent again too.
        if (first.status == UNAUTHORIZED &&
            credential.refreshable &&
            UNAUTHORIZED !in expected
        ) {
            credential.retried("the request $method ${url.path}")
            return checked(once(method, url, expected, body, extra))
        }
        return checked(first)
    }

    /** The response of one exchange once its rate limit headers are read: returned when kept, else its failure. */
    private class Sent(
        val response: GitHubResponse,
        val failure: TrackerError?,
    ) {
        val status: Int get() = response.status
    }

    private fun checked(sent: Sent): GitHubResponse = sent.failure?.let { throw it } ?: sent.response

    /** One request of [exchange], its rate limit headers read: the response and what [exchange] fails with, if anything. */
    private suspend fun once(
        method: String,
        url: URI,
        expected: Set<Int>,
        body: String?,
        extra: Map<String, String>,
    ): Sent {
        val ticket = hold.ticket()
        val token = credential.token()
        val headers = headers(token, write = body != null, extra)
        val response =
            try {
                transport.send(method, url, headers, body)
            } catch (e: IOException) {
                throw TrackerError.Unavailable(e)
            }
        // op-07: a GitHub App's token GitHub no longer takes, revoked by a reinstall, is not sent again.
        if (response.status == UNAUTHORIZED) credential.refused(token)
        val remaining = response.header("x-ratelimit-remaining")?.trim()
        val reset =
            response
                .header("x-ratelimit-reset")
                ?.trim()
                ?.toLongOrNull()
                ?.let(Instant::fromEpochSeconds)
        val limited = response.status == 429 || (response.status == 403 && (remaining == "0" || response.header("retry-after") != null))
        if (response.status in SUCCESS || response.status in expected || !limited) {
            // bl-22: an answer with requests to spare ends the hold only when no newer hold was set since it was sent.
            if (remaining == "0" && reset != null) hold.hold(reset) else hold.clear(ticket)
        }
        if (response.status in SUCCESS) return Sent(response, null)
        if (response.status in expected) return Sent(response, null)
        if (limited) {
            val retryAfter =
                response
                    .header("retry-after")
                    ?.trim()
                    ?.toLongOrNull()
                    ?.let { clock.now() + it.seconds }
            val until = retryAfter ?: reset?.takeIf { remaining == "0" } ?: (clock.now() + SECONDARY_LIMIT_WAIT)
            hold.hold(until)
            return Sent(response, TrackerError.RateLimited(until))
        }
        return Sent(response, TrackerError.Status(response.status, detail(response.body)))
    }

    override fun toString(): String = "GitHubClient(apiUrl=$apiUrl)"

    companion object {
        const val API_VERSION: String = "2022-11-28"

        const val USER_AGENT: String = "loop"

        private val SUCCESS = 200..299
        private const val UNAUTHORIZED = 401

        /** GitHub asks to wait at least a minute after a secondary rate limit that names no time. */
        private val SECONDARY_LIMIT_WAIT = 60.seconds

        private const val MAX_DETAIL = 200

        private val LINK_PART = Regex("<([^>]*)>\\s*;\\s*rel=\"([^\"]*)\"")

        /**
         * The `rel="next"` URL of the `Link` header of [response], read at [current], null on the last page. A link that
         * is not an address or that leaves the origin of [apiUrl] fails with [TrackerError.Pagination].
         */
        fun nextPage(
            response: GitHubResponse,
            current: URI,
            apiUrl: URI,
        ): URI? {
            val link = response.header("link") ?: return null
            val next =
                link.split(",").firstNotNullOfOrNull { part ->
                    val target = LINK_PART.matchEntire(part.trim()) ?: return@firstNotNullOfOrNull null
                    target.groupValues[1].takeIf { target.groupValues[2].split(" ").contains("next") }
                } ?: return null
            val uri =
                try {
                    current.resolve(next)
                } catch (e: IllegalArgumentException) {
                    throw TrackerError.Pagination("the next page link is not an address: $next")
                }
            if (!sameOrigin(uri, apiUrl)) throw TrackerError.Pagination("the next page link leaves $apiUrl: $uri")
            return uri
        }

        private fun sameOrigin(
            a: URI,
            b: URI,
        ): Boolean =
            a.scheme.equals(b.scheme, ignoreCase = true) &&
                a.host.equals(b.host, ignoreCase = true) &&
                effectivePort(a) == effectivePort(b)

        private fun effectivePort(uri: URI): Int =
            if (uri.port != -1) {
                uri.port
            } else if (uri.scheme.equals("https", ignoreCase = true)) {
                443
            } else {
                80
            }

        /** [body] as JSON; a body that is not JSON fails with [TrackerError.Malformed] naming [url]. */
        fun parse(
            body: String,
            url: URI,
        ): JsonElement =
            try {
                Json.parseToJsonElement(body)
            } catch (e: SerializationException) {
                throw TrackerError.Malformed(url.toString(), e)
            }

        /**
         * GitHub's `message` and every `errors[].message` of an error body, joined with `: `, else the body's first
         * line, kept short. A 422 names its cause only in `errors` (bl-68).
         */
        fun detail(body: String): String {
            val json = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            val messages =
                listOfNotNull(json?.string("message")) +
                    (json?.get("errors") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.string("message") }
            val text =
                messages.joinToString(": ").ifEmpty { null }
                    ?: body.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                    ?: "no message"
            return short(text)
        }

        /** [text] cut at 200 characters, with `...` when cut. */
        fun short(text: String): String = if (text.length > MAX_DETAIL) text.take(MAX_DETAIL) + "..." else text

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
