package loop.tracker.github

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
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
 * installation of the App on [owner]/[repo] is looked up at the first token and kept. Each new token is given to
 * [onToken] first, so the host can hide it in logs. Requests go straight to [transport]: they carry the App's own short
 * token, never an installation token, and count against the App's rate limit, not the installation's. [toString] shows
 * no secret.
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
) : GitHubCredential {
    private val lock = Mutex()

    private var installation: Long? = null

    private var current: Minted? = null

    private var slug: String? = null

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
    internal val identity: String = "$apiUrl|$clientId|${key.hashCode()}|$owner/$repo"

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
        val json = success(send("POST", url), url)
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

    private suspend fun send(
        method: String,
        url: URI,
    ): GitHubResponse {
        val headers =
            mapOf(
                "Authorization" to "Bearer ${key.jwt(clientId, clock.now())}",
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to GitHubClient.API_VERSION,
                "User-Agent" to GitHubClient.USER_AGENT,
            )
        return try {
            transport.send(method, url, headers, null)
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
                throw TrackerError.RateLimited(retryAfter ?: reset?.takeIf { remaining == "0" })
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

        private val REFRESH_BEFORE = 5.minutes
        private const val NOT_FOUND = 404
        private const val FORBIDDEN = 403
        private const val TOO_MANY = 429
        private val SUCCESS = 200..299
    }
}
