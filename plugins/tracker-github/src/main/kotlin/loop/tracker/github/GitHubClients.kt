package loop.tracker.github

import loop.api.TrackerError
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The rate limit hold of one API origin and token (m4-48, bl-50): no request is sent before [heldUntil]. A request
 * takes a [ticket] before it is sent, which fails fast with [TrackerError.RateLimited] while the hold lasts. Its answer
 * then either [hold]s, which keeps the later of two holds, or [clear]s with its ticket, which removes nothing when a hold
 * was set after the ticket was taken: an answer to a request sent before a newer hold never ends that hold (bl-22).
 * Holds nothing secret, so [toString] shows only the time.
 */
class RateLimitHold(
    private val clock: Clock = Clock.System,
) {
    private var heldUntil: Instant? = null

    /** Counts the holds set, so a clear knows whether one came after its ticket. */
    private var generation = 0L

    /**
     * The ticket a request takes right before it is sent, to [clear] with later. Throws [TrackerError.RateLimited]
     * naming the end of the hold while it lasts: then nothing may be sent.
     */
    @Synchronized
    fun ticket(): Long {
        heldUntil?.let { if (clock.now() < it) throw TrackerError.RateLimited(it) }
        return generation
    }

    /** Holds every request until [until], or until the end of the current hold when that is later. */
    @Synchronized
    fun hold(until: Instant) {
        val current = heldUntil
        heldUntil = if (current != null && current > until) current else until
        generation++
    }

    /** Ends the hold, unless a hold was set after [ticket] was taken. */
    @Synchronized
    fun clear(ticket: Long) {
        if (ticket == generation) heldUntil = null
    }

    @Synchronized
    override fun toString(): String = "RateLimitHold(heldUntil=$heldUntil)"
}

/**
 * The GitHub clients of one `loop run` (m4-48, bl-50): one [GitHubClient] per API URL and token, and one
 * [RateLimitHold] per API origin (scheme, host and port) and token, shared by every client of that origin and token. The
 * run builds one and hands it to the GitHub trackers and to pull request delivery, whose CI wait polls through the same
 * client, so a request one of them spends holds the others, and it keeps them for the life of the process. Every client
 * sends through [transport] and reads the time from [clock]. Clients and holds are keyed by a SHA-256 of the token,
 * and [toString] names the origins only, never a token.
 */
class GitHubClients(
    private val transport: GitHubTransport = JdkGitHubTransport(),
    private val clock: Clock = Clock.System,
    /** op-07: called with each installation token a GitHub App gets, before it is used, so the host can hide it. */
    private val onToken: (String) -> Unit = {},
    /** op-14: called with each installation token a GitHub App no longer uses, so the host can stop hiding it. */
    private val onRetired: (String) -> Unit = {},
    /** op-14: called with one line each time a call a GitHub App's refused token failed is sent again with a new one. */
    private val onRetry: (String) -> Unit = {},
) {
    private val clients = ConcurrentHashMap<Pair<String, String>, GitHubClient>()

    private val holds = ConcurrentHashMap<Pair<String, String>, RateLimitHold>()

    private val apps = ConcurrentHashMap<String, GitHubAppAuth>()

    /** The client of [apiUrl] and [token], built at the first call and the same one afterwards. */
    fun client(
        apiUrl: URI,
        token: String,
    ): GitHubClient = client(apiUrl, GitHubToken(token))

    /**
     * op-07: the client of [apiUrl] that sends the tokens of [credential], keyed like a token when it is a [GitHubToken],
     * by the App and repository when it is a [GitHubAppAuth], whose token changes every hour.
     */
    fun client(
        apiUrl: URI,
        credential: GitHubCredential,
    ): GitHubClient {
        val key =
            when (credential) {
                is GitHubToken -> digest(credential.value)
                is GitHubAppAuth -> appKey(credential.identity)
                else -> "credential:${System.identityHashCode(credential)}"
            }
        return client(apiUrl, key, credential)
    }

    /**
     * op-07: the credential of the github tracker of [settings]: its GitHub App on its repository, the same one for every
     * caller so one installation token serves them all, else its token.
     */
    fun credential(settings: GitHubTrackerSettings): GitHubCredential =
        settings.app?.let { app(settings.apiUrl, it, settings.owner, settings.repo) } ?: GitHubToken(checkNotNull(settings.token))

    /**
     * op-07: the tokens of the GitHub App [app] on [owner]/[repo], built at the first call and the same one afterwards.
     * op-14: its own requests share the rate limit hold of the client of its tokens.
     */
    fun app(
        apiUrl: URI,
        app: GitHubAppSettings,
        owner: String,
        repo: String,
    ): GitHubAppAuth {
        val identity = GitHubAppAuth.identity(apiUrl, app.clientId, app.key, owner, repo)
        return apps.computeIfAbsent(identity) {
            val hold = hold(apiUrl, appKey(identity))
            GitHubAppAuth(app.clientId, app.key, apiUrl, owner, repo, transport, clock, onToken, hold, onRetired, onRetry)
        }
    }

    private fun client(
        apiUrl: URI,
        key: String,
        credential: GitHubCredential,
    ): GitHubClient =
        clients.computeIfAbsent(apiUrl.toString() to key) {
            GitHubClient(apiUrl, credential, transport, clock, hold(apiUrl, key))
        }

    private fun hold(
        apiUrl: URI,
        key: String,
    ): RateLimitHold = holds.computeIfAbsent(origin(apiUrl) to key) { RateLimitHold(clock) }

    private fun appKey(identity: String): String = "app:$identity"

    override fun toString(): String = "GitHubClients(origins=${holds.keys.map { it.first }.distinct().sorted()})"

    companion object {
        /** `scheme://host:port` of [url], lowercased, with the scheme's default port when none is written. */
        internal fun origin(url: URI): String {
            val scheme = url.scheme.orEmpty().lowercase()
            val port =
                when {
                    url.port != -1 -> url.port
                    scheme == "http" -> HTTP_PORT
                    else -> HTTPS_PORT
                }
            return "$scheme://${url.host.orEmpty().lowercase()}:$port"
        }

        private fun digest(token: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(token.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private const val HTTP_PORT = 80
        private const val HTTPS_PORT = 443
    }
}
