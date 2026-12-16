package loop.tracker.github

/**
 * op-07: what Loop sends GitHub as its token on each request: a fixed token ([GitHubToken]), or the current installation
 * token of a GitHub App ([GitHubAppAuth]), which changes every hour. [token] fails with a `TrackerError` when no token
 * can be had.
 */
fun interface GitHubCredential {
    suspend fun token(): String

    /**
     * Says GitHub refused [token], a 401 or a push it would not take: a GitHub App drops it when it is the one it holds,
     * so the next [token] gets a new one, after a reinstall or a new permission. A fixed token has nothing to drop.
     */
    suspend fun refused(token: String) {}

    /**
     * op-14: true when [token] can give a new token once [refused] dropped the held one, as a GitHub App does, so a
     * request GitHub refused with its token is worth sending once more. A fixed token gives the same token again.
     */
    val refreshable: Boolean get() = false

    /**
     * op-14: says [what], a request or a git run GitHub refused with a token [refused] dropped, is sent once more with
     * a new token, so a GitHub App logs it and a token revoked again and again shows in the run's log. Never a secret.
     */
    fun retried(what: String) {}
}

/** A token written in the settings, the same on every request. [toString] never shows it. */
class GitHubToken(
    internal val value: String,
) : GitHubCredential {
    override suspend fun token(): String = value

    override fun toString(): String = "GitHubToken"
}
