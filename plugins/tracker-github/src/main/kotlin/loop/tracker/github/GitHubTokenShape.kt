package loop.tracker.github

/**
 * m5-14, story 157: the shape a GitHub token Loop writes with must have. A pull request or tracker token is fine grained
 * (`github_pat_`) or a GitHub App installation token (`ghs_`), both scoped to the repositories they were given; a classic
 * token (`ghp_`), the gh CLI's own OAuth token (`gho_`) and any other reach every repository of their owner and may lift
 * a protection or edit CI, so they pass only with `allow_classic_token: true` beside them. Loop cannot read a fine grained
 * token's permissions: the narrow scope stays a human step (m5-02). See `docs/plugins/tracker-github.md`.
 */
object GitHubTokenShape {
    /** The prefixes that pass without `allow_classic_token`. */
    val ALLOWED_PREFIXES: List<String> = listOf("github_pat_", "ghs_")

    /** The other prefixes GitHub gives its tokens, the only part of a refused token a message may name. */
    val OTHER_PREFIXES: List<String> = listOf("ghp_", "gho_", "ghu_", "ghr_")

    /** The key beside a token that lets any shape pass. */
    const val ALLOW_KEY: String = "allow_classic_token"

    /**
     * Why the token [token] of the setting [setting] must not be used, or null when it is fine grained, an installation
     * token, or [allowed]. [allowKey] is the full key of the `allow_classic_token` beside it, named in the message. The
     * message names the setting and the prefix found, never any other part of the value.
     */
    fun problem(
        setting: String,
        token: String,
        allowed: Boolean,
        allowKey: String,
    ): String? {
        if (allowed || ALLOWED_PREFIXES.any { token.startsWith(it) }) return null
        val found = OTHER_PREFIXES.firstOrNull { token.startsWith(it) }
        val shape = found?.let { "a token with the prefix $it" } ?: "a token with no GitHub prefix"
        return "$setting is $shape, which is neither fine grained (github_pat_) nor a GitHub App installation token (ghs_), " +
            "so a leaked copy could reach every repository of its owner. Give a fine grained token, or set $allowKey: true"
    }
}
