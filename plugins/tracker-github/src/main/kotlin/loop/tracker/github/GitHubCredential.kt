package loop.tracker.github

/**
 * op-07: what Loop sends GitHub as its token on each request: a fixed token ([GitHubToken]), or the current installation
 * token of a GitHub App ([GitHubAppAuth]), which changes every hour. [token] fails with a `TrackerError` when no token
 * can be had.
 */
fun interface GitHubCredential {
    suspend fun token(): String
}

/** A token written in the settings, the same on every request. [toString] never shows it. */
class GitHubToken(
    internal val value: String,
) : GitHubCredential {
    override suspend fun token(): String = value

    override fun toString(): String = "GitHubToken"
}
