package loop.tracker.github

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.putJsonArray
import loop.api.TrackerError
import java.io.IOException
import java.net.URI
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * op-07: the installation tokens of one GitHub App on one repository. GitHub gives a token that lasts an hour: [token]
 * gives the current one and gets a new one 5 minutes before it ends, signing its request with the App's [key]. The
 * installation of the App on [owner]/[repo] is looked up at the first token and kept. Each token is asked for [repo]
 * alone (op-14), so it grants nothing on the other repositories the App is installed on. Each new token is given to
 * [onToken] first, so the host can hide it in logs, and the token held before the previous one, expired by then, to
 * [onRetired], so the host can stop hiding it. Requests go straight to [transport]: they carry the App's own short
 * token, never an installation token, and count against the App's rate limit, not the installation's. A rate limit
 * answer to one of them sets [hold], the one [GitHubClients] shares with the client of these tokens, so no App request
 * and no request of that client is sent before GitHub's time (op-14). [toString] shows no secret.
 */
class GitHubAppAuth(
    /** The App's client id, or its numeric App id, which GitHub also takes as the token's issuer. */
    val clientId: String,
    private val key: GitHubAppKey,
    private val apiUrl: URI,
    private val owner: String,
    private val repo: String,
    private val transport: GitHubTransport = JdkGitHubTransport(),
    private val clock: Clock = Clock.System,
    private val onToken: (String) -> Unit = {},
    private val hold: RateLimitHold = RateLimitHold(clock),
    private val onRetired: (String) -> Unit = {},
) : GitHubCredential {
    private val lock = Mutex()

    private var installation: Long? = null

    private var current: Minted? = null

    /** The last token minted, refused or not, and the one before it, which [onRetired] gets at the next mint. */
    private var latest: String? = null
    private var previous: String? = null

    private var slug: String? = null

    override val refreshable: Boolean get() = true

    /** The installation token to send now, a new one when none is held or the held one ends within 5 minutes. */
    override suspend fun token(): String =
        lock.withLock {
            current?.let { if (clock.now() < it.expiresAt - REFRESH_BEFORE) return@withLock it.token }
            val id = installation ?: installationId().also { installation = it }
            val minted =
                try {
                    mint(id)
                } catch (e: TrackerError.Status) {
                    // The App was uninstalled and installed again: look the installation up again next time.
                    if (e.status == NOT_FOUND) installation = null
                    throw e
                }
            onToken(minted.token)
            current = minted
            // op-14: the token before the previous one has ended; the previous one may still be in a request or a push.
            previous?.takeIf { it != minted.token }?.let(onRetired)
            previous = latest
            latest = minted.token
            minted.token
        }

    /** Drops the held token when it is [token], which GitHub refused, so the next [token] call gets a new one. */
    override suspend fun refused(token: String) {
        lock.withLock { if (current?.token == token) current = null }
    }

    /** The login GitHub shows on what the App writes, `<slug>[bot]`, read once from `GET /app`. */
    suspend fun botLogin(): String =
        lock.withLock {
            val name = slug ?: appSlug().also { slug = it }
            "$name$BOT_SUFFIX"
        }

    /** What tells two App credentials apart: the API, the App, its key and the repository, never a secret. */
    internal val identity: String = identity(apiUrl, clientId, key, owner, repo)

    override fun toString(): String = "GitHubAppAuth(clientId=$clientId, repo=$owner/$repo)"

    private suspend fun installationId(): Long {
        val url = URI("$apiUrl/repos/$owner/$repo/installation")
        val response = send("GET", url)
        if (response.status == NOT_FOUND) {
            throw TrackerError.Status(NOT_FOUND, "the GitHub App $clientId is not installed on $owner/$repo, install it on that repository")
        }
        val json = success(response, url)
        return (json["id"] as? JsonPrimitive)?.longOrNull ?: throw TrackerError.Malformed(url.toString())
    }

    private suspend fun mint(installation: Long): Minted {
        val url = URI("$apiUrl/app/installations/$installation/access_tokens")
        val body = buildJsonObject { putJsonArray("repositories") { add(repo) } }.toString()
        val json = success(send("POST", url, body), url)
        val token = json.string("token") ?: throw TrackerError.Malformed(url.toString())
        val expiresAt =
            json.string("expires_at")?.let { runCatching { Instant.parse(it) }.getOrNull() }
                ?: throw TrackerError.Malformed(url.toString())
        return Minted(token, expiresAt)
    }

    private suspend fun appSlug(): String {
        val url = URI("$apiUrl/app")
        return success(send("GET", url), url).string("slug") ?: throw TrackerError.Malformed(url.toString())
    }

    /** Sends one App request, none while [hold] lasts: that fails fast with [TrackerError.RateLimited]. */
    private suspend fun send(
        method: String,
        url: URI,
        body: String? = null,
    ): GitHubResponse {
        hold.ticket()
        val headers =
            mapOf(
                "Authorization" to "Bearer ${key.jwt(clientId, clock.now())}",
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to GitHubClient.API_VERSION,
                "User-Agent" to GitHubClient.USER_AGENT,
            )
        return try {
            transport.send(method, url, if (body != null) headers + ("Content-Type" to "application/json") else headers, body)
        } catch (e: IOException) {
            throw TrackerError.Unavailable(e)
        }
    }

    private fun success(
        response: GitHubResponse,
        url: URI,
    ): JsonObject {
        if (response.status !in SUCCESS) {
            // GitHub's rate limit answers, as GitHubClient reads them, pass with time: a delivery waits, never parks.
            val remaining = response.header("x-ratelimit-remaining")?.trim()
            if (response.status == TOO_MANY ||
                (response.status == FORBIDDEN && (remaining == "0" || response.header("retry-after") != null))
            ) {
                val retryAfter =
                    response
                        .header("retry-after")
                        ?.trim()
                        ?.toLongOrNull()
                        ?.let { clock.now() + it.seconds }
                val reset =
                    response
                        .header("x-ratelimit-reset")
                        ?.trim()
                        ?.toLongOrNull()
                        ?.let(Instant::fromEpochSeconds)
                // op-14: held like GitHubClient holds, a secondary limit that names no time for a minute.
                val until = retryAfter ?: reset?.takeIf { remaining == "0" } ?: (clock.now() + SECONDARY_LIMIT_WAIT)
                hold.hold(until)
                throw TrackerError.RateLimited(until)
            }
            val detail = GitHubClient.detail(response.body)
            throw TrackerError.Status(response.status, "the GitHub App $clientId: $detail")
        }
        return GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed(url.toString())
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private class Minted(
        val token: String,
        val expiresAt: Instant,
    )

    companion object {
        /** What GitHub adds to an App's slug to make the login of what it writes. */
        const val BOT_SUFFIX: String = "[bot]"

        /** What tells two App credentials apart: the API, the App, the SHA-256 of its key and the repository. */
        internal fun identity(
            apiUrl: URI,
            clientId: String,
            key: GitHubAppKey,
            owner: String,
            repo: String,
        ): String = "$apiUrl|$clientId|${key.digest}|$owner/$repo"

        private val REFRESH_BEFORE = 5.minutes
        private val SECONDARY_LIMIT_WAIT = 60.seconds
        private const val NOT_FOUND = 404
        private const val FORBIDDEN = 403
        private const val TOO_MANY = 429
        private val SUCCESS = 200..299
    }
}
