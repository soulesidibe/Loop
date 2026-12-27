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
 * installation of the App on [owner]/[repo] is looked up at the first token and kept, and looked up again in the same
 * call when GitHub no longer knows the kept one, after the App was uninstalled and installed again (op-14). Each token
 * is asked for [repo] alone (op-14), so it grants nothing on the other repositories the App is installed on. Each new
 * token is given to [onToken] first, so the host can hide it in logs, and each token past its end time to [onRetired],
 * so the host can stop hiding it (op-14). [onRetry] gets one line each time a call GitHub refused is sent again with a
 * new token, see [retried]. Requests go straight to [transport]: they carry the App's own short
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
    private val onRetry: (String) -> Unit = {},
) : GitHubCredential {
    private val lock = Mutex()

    private var installation: Long? = null

    private var current: Minted? = null

    /** The tokens minted that have not ended yet, refused or not, oldest first: [onRetired] gets each once it ends. */
    private val live = ArrayDeque<Minted>()

    private var slug: String? = null

    override val refreshable: Boolean get() = true

    /** The installation token to send now, a new one when none is held or the held one ends within 5 minutes. */
    override suspend fun token(): String =
        lock.withLock {
            retire()
            current?.let { if (clock.now() < it.expiresAt - REFRESH_BEFORE) return@withLock it.token }
            val minted = mintInstalled()
            onToken(minted.token)
            current = minted
            live.removeAll { it.token == minted.token }
            live.addLast(minted)
            minted.token
        }

    /**
     * A new token of the installation: the kept one, and when GitHub answers 404 for it, the App was uninstalled and
     * installed again, so the installation is looked up again and asked once more, in this call (op-14). A refused
     * token's one retry is not spent on the old installation then.
     */
    private suspend fun mintInstalled(): Minted {
        installation?.let { kept ->
            try {
                return mint(kept)
            } catch (e: TrackerError.Status) {
                if (e.status != NOT_FOUND) throw e
                installation = null
            }
        }
        val id = installationId().also { installation = it }
        return try {
            mint(id)
        } catch (e: TrackerError.Status) {
            // Looked up again at the next call.
            if (e.status == NOT_FOUND) installation = null
            throw e
        }
    }

    /** op-14: gives [onRetired] each token past its end time, which no request or push can still use. */
    private fun retire() {
        val now = clock.now()
        val ended = live.filter { it.expiresAt <= now }
        if (ended.isEmpty()) return
        live.removeAll(ended)
        if (current in ended) current = null
        ended.forEach { onRetired(it.token) }
    }

    /** Drops the held token when it is [token], which GitHub refused, so the next [token] call gets a new one. */
    override suspend fun refused(token: String) {
        lock.withLock { if (current?.token == token) current = null }
    }

    /** op-14: logs, through [onRetry], that [what] GitHub refused with a dropped token is sent again with a new one. */
    override fun retried(what: String) {
        onRetry("GitHub refused the installation token of the GitHub App $clientId, $what is sent again with a new token")
    }

    /** The login GitHub shows on what the App writes, `<slug>[bot]`, read once from `GET /app`. */
    suspend fun botLogin(): String =
        lock.withLock {
            val name = slug ?: appSlug().also { slug = it }
            "$name$BOT_SUFFIX"
        }

    /** Loop-641: whether the App is installed on the repository now, asked at each call. It mints no token. */
    suspend fun installed(): Boolean =
        try {
            installationId()
            true
        } catch (e: TrackerError.Status) {
            if (e.status != NOT_FOUND) throw e
            false
        }

    /** Loop-641: the App as GitHub describes it to its own key, `GET /app`, so an answer also proves the key. */
    suspend fun describe(): GitHubAppInfo {
        val url = URI("$apiUrl/app")
        val json = success(send("GET", url), url)
        val appOwner = json["owner"] as? JsonObject
        return GitHubAppInfo(
            slug = json.string("slug")?.takeIf { GitHubAppManifest.SLUG.matches(it) } ?: throw TrackerError.Malformed(url.toString()),
            clientId = json.string("client_id")?.takeIf { GitHubTrackerSettings.CLIENT_ID.matches(it) } ?: clientId,
            owner = appOwner?.string("login") ?: throw TrackerError.Malformed(url.toString()),
            inOrganization = appOwner.string("type") == GitHubAppManifest.ORGANIZATION,
            permissions = GitHubAppManifest.permissionsOf(json),
        )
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

/** Loop-641: a GitHub App as GitHub describes it, with no secret. */
class GitHubAppInfo(
    val slug: String,
    val clientId: String,
    /** The login of the account that owns the App. */
    val owner: String,
    /** Whether [owner] is an organization, so no person is known from the App alone. */
    val inOrganization: Boolean,
    val permissions: Map<String, String>,
)
