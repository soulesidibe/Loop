package loop.tracker.github

import loop.api.PluginProfile
import loop.api.ProfileType
import java.net.URI
import java.net.URISyntaxException

/**
 * The `tracker.provider` settings of the `github` tracker, see `docs/plugins/tracker-github.md`.
 * [token] is the resolved secret; [tokenEnvName] is the variable it came from, null for a literal. op-07: with [app]
 * Loop posts as a GitHub App instead, and [token] is null; exactly one of them is set.
 * [toString] never shows the token or the App's key.
 */
data class GitHubTrackerSettings(
    val owner: String,
    val repo: String,
    val token: String?,
    val apiUrl: URI = DEFAULT_API_URL,
    /** Labels every issue in scope carries, as written; GitHub compares them case insensitively. */
    val scopeLabels: List<String> = emptyList(),
    val tokenEnvName: String? = null,
    /** The label of each handoff state, `review` and `needs_info` (m2-23). */
    val handoffLabels: Map<String, String> = DEFAULT_HANDOFF_LABELS,
    /**
     * The `author_association` values whose issues and comments reach the agent (bl-157), upper case. An issue by
     * another author is blocked, a comment by one is left out of [GitHubTracker.completeIssue].
     */
    val trustedAssociations: List<String> = DEFAULT_TRUSTED_ASSOCIATIONS,
    /**
     * `allow_classic_token` (m5-14): true lets the preflight accept a [token] that is neither fine grained nor a GitHub
     * App installation token, see [GitHubTokenShape]. False by default.
     */
    val allowClassicToken: Boolean = false,
    /** op-07: `app_client_id` and `app_private_key`, the GitHub App Loop posts as, null when it posts with [token]. */
    val app: GitHubAppSettings? = null,
) {
    init {
        require((token == null) != (app == null)) { "the github tracker posts either with a token or as a GitHub App" }
    }

    override fun toString(): String =
        "GitHubTrackerSettings(repo=$owner/$repo, apiUrl=$apiUrl, scopeLabels=$scopeLabels, handoffLabels=$handoffLabels, " +
            "trustedAssociations=$trustedAssociations, allowClassicToken=$allowClassicToken, " +
            (app?.let { "app=$it)" } ?: "token=${tokenEnvName?.let { "\$$it" } ?: "literal"})")

    companion object {
        val DEFAULT_API_URL: URI = URI("https://api.github.com")

        /**
         * True when the host of [uri] is a loopback host (m2-25): `localhost`, an address of `127.0.0.0/8` or `::1`.
         * Only a fake server of a test listens there, so only there may Loop talk plain http.
         */
        fun isLoopback(uri: URI): Boolean = LOOPBACK.matches(uri.host.orEmpty().lowercase())

        private val LOOPBACK = Regex("localhost|127\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}|\\[::1]")

        /** The labels m2-11 and the playground use for the two handoff states. */
        val DEFAULT_HANDOFF_LABELS: Map<String, String> = mapOf("review" to "needs-review", "needs_info" to "needs-info")

        /** The repository's owner, the members of its organization and its collaborators. */
        val DEFAULT_TRUSTED_ASSOCIATIONS: List<String> = listOf("OWNER", "MEMBER", "COLLABORATOR")

        /**
         * Reads the `tracker.provider` map, whose values are strings, lists, maps or null, as the
         * front matter holds them. Only `token` reads a whole `$NAME` value from [env] (spec 5.3.1);
         * unknown keys are ignored. Fails with a [GitHubConfigError] that names keys and variables,
         * never a secret value.
         */
        fun parse(
            provider: Map<String, Any?>,
            env: Map<String, String>,
        ): Result<GitHubTrackerSettings> =
            try {
                Result.success(read(provider, env))
            } catch (e: GitHubConfigError) {
                Result.failure(e)
            }

        private fun read(
            provider: Map<String, Any?>,
            env: Map<String, String>,
        ): GitHubTrackerSettings {
            val repoValue = provider["repo"] as? String ?: throw GitHubConfigError.Invalid("tracker.provider.repo is required")
            val repoMatch =
                REPO.matchEntire(repoValue.trim())
                    ?: throw GitHubConfigError.Invalid("tracker.provider.repo must be owner/name, got \"$repoValue\"")
            val app = app(provider, env)
            val (token, tokenEnvName) = if (app == null) token(provider["token"], env) else null to null
            return GitHubTrackerSettings(
                owner = repoMatch.groupValues[1],
                repo = repoMatch.groupValues[2],
                token = token,
                app = app,
                apiUrl = apiUrl(provider["api_url"]),
                scopeLabels = labels(provider["labels"]),
                tokenEnvName = tokenEnvName,
                handoffLabels = handoffLabels(provider["handoff_labels"]),
                trustedAssociations = trustedAssociations(provider["trusted_associations"]),
                allowClassicToken = allowClassicToken(provider[GitHubTokenShape.ALLOW_KEY]),
            )
        }

        /**
         * op-07: the GitHub App of `app_client_id` and `app_private_key`, null when neither is written. Both are needed,
         * and `token` is refused beside them, so it is clear which identity Loop posts as. The key is a literal or a
         * whole `$NAME`, like `token`, and must hold an RSA private key, see [GitHubAppKey.parse].
         * Loop-493: a key a load with deferred secrets left unread reads as [GitHubAppKey.DEFERRED].
         */
        private fun app(
            provider: Map<String, Any?>,
            env: Map<String, String>,
        ): GitHubAppSettings? {
            val clientValue = provider[APP_CLIENT_ID]
            val keyValue = provider[APP_PRIVATE_KEY]
            if (clientValue == null && keyValue == null) return null
            if (provider["token"] != null) {
                throw GitHubConfigError.Invalid(
                    "tracker.provider.token and tracker.provider.$APP_CLIENT_ID are both set, keep the token to post with it or " +
                        "the App keys to post as a GitHub App",
                )
            }
            val clientId =
                (clientValue as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw GitHubConfigError.Invalid(
                        "tracker.provider.$APP_CLIENT_ID is required beside $APP_PRIVATE_KEY, give the client id of the GitHub App",
                    )
            if (!CLIENT_ID.matches(clientId)) {
                throw GitHubConfigError.Invalid("tracker.provider.$APP_CLIENT_ID must hold only letters and digits, got \"$clientId\"")
            }
            val written =
                (keyValue as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw GitHubConfigError.MissingSecret(
                        "tracker.provider.$APP_PRIVATE_KEY is required beside $APP_CLIENT_ID, give the private key of the GitHub App",
                    )
            val name = ENV_REF.matchEntire(written)?.groupValues?.get(1)
            val text =
                if (name == null) {
                    written
                } else {
                    val resolved =
                        env[name]
                            ?: throw GitHubConfigError.MissingSecret("tracker.provider.$APP_PRIVATE_KEY uses \$$name, which is not set")
                    if (resolved.isBlank()) {
                        throw GitHubConfigError.MissingSecret("tracker.provider.$APP_PRIVATE_KEY uses \$$name, which is empty")
                    }
                    resolved
                }
            // Loop-493: a key a load with deferred secrets left unread comes as the stand in, which is no RSA key.
            val key =
                (if (text == PluginProfile.DEFERRED_SECRET) GitHubAppKey.DEFERRED else GitHubAppKey.parse(text))
                    ?: throw GitHubConfigError.Invalid(
                        "tracker.provider.$APP_PRIVATE_KEY " + (name?.let { "uses \$$it, which " } ?: "") +
                            "holds no RSA private key, give the key GitHub made for the App",
                    )
            return GitHubAppSettings(clientId, key, name)
        }

        private fun token(
            value: Any?,
            env: Map<String, String>,
        ): Pair<String, String?> {
            val written =
                (value as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw GitHubConfigError.MissingSecret(
                        "tracker.provider.token is required, or $APP_CLIENT_ID and $APP_PRIVATE_KEY to post as a GitHub App",
                    )
            val name = ENV_REF.matchEntire(written)?.groupValues?.get(1)
            if (name == null) {
                if (!usable(written)) {
                    throw GitHubConfigError.Invalid("tracker.provider.token must not hold whitespace or a control character")
                }
                return written to null
            }
            val resolved = env[name] ?: throw GitHubConfigError.MissingSecret("tracker.provider.token uses \$$name, which is not set")
            if (resolved.isBlank()) throw GitHubConfigError.MissingSecret("tracker.provider.token uses \$$name, which is empty")
            val token = resolved.trim()
            if (!usable(token)) {
                throw GitHubConfigError.Invalid("tracker.provider.token uses \$$name, whose value holds whitespace or a control character")
            }
            return token to name
        }

        /**
         * A trimmed token with no whitespace or control character inside (bl-22): such a token can
         * never be valid, and an HTTP client that refuses the header could quote it in its error.
         */
        private fun usable(token: String): Boolean = token.none { it.isWhitespace() || it.isISOControl() }

        private fun apiUrl(value: Any?): URI {
            if (value == null) return DEFAULT_API_URL
            val invalid = GitHubConfigError.Invalid("tracker.provider.api_url must be an http or https address, got \"$value\"")
            val text = (value as? String)?.trim()?.trimEnd('/') ?: throw invalid
            val uri =
                try {
                    URI(text)
                } catch (e: URISyntaxException) {
                    throw invalid
                }
            if (uri.scheme !in setOf("http", "https") ||
                uri.host.isNullOrEmpty() ||
                uri.rawQuery != null ||
                uri.rawFragment != null
            ) {
                throw invalid
            }
            // m2-25: the token goes to this address, so http only for a fake server on this machine.
            if (uri.scheme == "http" && !isLoopback(uri)) {
                throw GitHubConfigError.Invalid(
                    "tracker.provider.api_url must be an https address, http is allowed only for a loopback host, got \"$value\"",
                )
            }
            return uri
        }

        /** `allow_classic_token` (m5-14): `true` or `false` in any case, bare or quoted, false when absent. */
        private fun allowClassicToken(value: Any?): Boolean {
            if (value == null) return false
            return ProfileType.booleanOf(value)
                ?: throw GitHubConfigError.Invalid("tracker.provider.allow_classic_token must be true or false, got \"$value\"")
        }

        private fun labels(value: Any?): List<String> {
            if (value == null) return emptyList()
            val items = value as? List<*> ?: throw GitHubConfigError.Invalid("tracker.provider.labels must be a list of labels")
            return items
                .map { it as? String ?: throw GitHubConfigError.Invalid("tracker.provider.labels must be a list of labels") }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }

        /**
         * `handoff_labels` (m2-23): a map of `review` and `needs_info` to the label a move to that state adds. A
         * state left out keeps its label from [DEFAULT_HANDOFF_LABELS]; any other key is refused, as a typo would
         * otherwise leave the default in place unseen.
         */
        private fun handoffLabels(value: Any?): Map<String, String> {
            if (value == null) return DEFAULT_HANDOFF_LABELS
            val map =
                value as? Map<*, *>
                    ?: throw GitHubConfigError.Invalid("tracker.provider.handoff_labels must map review and needs_info to a label")
            val written =
                map.entries.associate { (key, label) ->
                    val state = key as? String
                    if (state !in DEFAULT_HANDOFF_LABELS) {
                        throw GitHubConfigError.Invalid(
                            "tracker.provider.handoff_labels has \"$key\", only review and needs_info have a handoff label",
                        )
                    }
                    val name =
                        (label as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            ?: throw GitHubConfigError.Invalid("tracker.provider.handoff_labels.$state must be a label")
                    checkNotNull(state) to name
                }
            return DEFAULT_HANDOFF_LABELS + written
        }

        /**
         * `trusted_associations` (bl-157): a non empty list of GitHub author associations, trimmed, compared case
         * insensitively and kept upper case, each once. An unknown name is refused, as a typo would otherwise trust
         * nobody it was meant to, or hide that a name was never trusted.
         */
        private fun trustedAssociations(value: Any?): List<String> {
            if (value == null) return DEFAULT_TRUSTED_ASSOCIATIONS
            val items = value as? List<*>
            if (items == null || items.any { it !is String }) {
                throw GitHubConfigError.Invalid(
                    "tracker.provider.trusted_associations must be a list of author associations, got \"$value\"",
                )
            }
            if (items.isEmpty()) {
                throw GitHubConfigError.Invalid(
                    "tracker.provider.trusted_associations must not be empty, list the author associations to trust",
                )
            }
            return items
                .map { item ->
                    val name = (item as String).trim().uppercase()
                    if (name !in AUTHOR_ASSOCIATIONS) {
                        throw GitHubConfigError.Invalid(
                            "tracker.provider.trusted_associations has \"$item\", which is not a GitHub author association, use " +
                                AUTHOR_ASSOCIATIONS.dropLast(1).joinToString(", ") + " or " + AUTHOR_ASSOCIATIONS.last(),
                        )
                    }
                    name
                }.distinct()
        }

        /** Every `author_association` GitHub gives an issue or a comment. */
        val AUTHOR_ASSOCIATIONS: List<String> =
            listOf("OWNER", "MEMBER", "COLLABORATOR", "CONTRIBUTOR", "FIRST_TIME_CONTRIBUTOR", "FIRST_TIMER", "MANNEQUIN", "NONE")

        /** op-07: the keys of the GitHub App Loop posts as. */
        const val APP_CLIENT_ID: String = "app_client_id"
        const val APP_PRIVATE_KEY: String = "app_private_key"

        /** A GitHub App's client id, such as `Iv23li...`, or its numeric App id. */
        internal val CLIENT_ID = Regex("[A-Za-z0-9]+")

        /** GitHub owner and repository names: letters, digits, `-`, `_` and `.`. */
        private val REPO = Regex("([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)")

        /** A whole value `$NAME`, the same rule as the core `$VAR` paths (plan D3). */
        private val ENV_REF = Regex("\\$([A-Za-z_][A-Za-z0-9_]*)")
    }
}

/**
 * op-07: the GitHub App the tracker posts as: its [clientId] and private [key]. [keyEnvName] is the variable the key came
 * from, null for a literal or a keychain item. [toString] never shows the key.
 */
data class GitHubAppSettings(
    val clientId: String,
    val key: GitHubAppKey,
    val keyEnvName: String? = null,
) {
    override fun toString(): String = "GitHubAppSettings(clientId=$clientId, key=${keyEnvName?.let { "\$$it" } ?: "set"})"
}

/** A `tracker.provider` setting the `github` tracker cannot use, with its spec 11.4 [category]. */
sealed class GitHubConfigError(
    val category: String,
    message: String,
) : Exception(message) {
    /** `invalid_tracker_config`: a key is missing or has a value the tracker cannot use, a token with whitespace inside included. */
    class Invalid(
        message: String,
    ) : GitHubConfigError("invalid_tracker_config", message)

    /** `missing_tracker_secret`: the token is absent, or its `$NAME` is unset or empty. */
    class MissingSecret(
        message: String,
    ) : GitHubConfigError("missing_tracker_secret", message)
}
