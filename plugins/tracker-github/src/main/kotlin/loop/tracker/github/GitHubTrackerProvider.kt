package loop.tracker.github

import loop.api.IssueTextTrust
import loop.api.PluginProfile
import loop.api.ProfileKey
import loop.api.ProfileType
import loop.api.TrackerAdapter
import loop.api.TrackerConfigException
import loop.api.TrackerContext
import loop.api.TrackerProvider

/**
 * The `github` tracker plugin (m3-05), registered in `META-INF/services/loop.api.TrackerProvider`. Its section,
 * `tracker.provider`, is read by [GitHubTrackerSettings.parse], whose errors keep their spec 11.4 category; the
 * tracker uses the JDK transport. The host builds it with the run's [GitHubClients] (m4-48). See
 * `docs/plugins/tracker-github.md`.
 */
class GitHubTrackerProvider : TrackerProvider {
    override val kind: String = "github"

    override val profile: PluginProfile =
        PluginProfile(
            keys =
                listOf(
                    ProfileKey("repo", ProfileType.STRING, required = true),
                    // op-07: a token, or the two App keys, see GitHubTrackerSettings.
                    ProfileKey("token", ProfileType.STRING),
                    ProfileKey(GitHubTrackerSettings.APP_CLIENT_ID, ProfileType.STRING),
                    ProfileKey(GitHubTrackerSettings.APP_PRIVATE_KEY, ProfileType.STRING),
                    ProfileKey("api_url", ProfileType.STRING, default = GitHubTrackerSettings.DEFAULT_API_URL.toString()),
                    ProfileKey("labels", ProfileType.LIST, default = "empty"),
                    ProfileKey(
                        "handoff_labels",
                        ProfileType.MAP,
                        default = GitHubTrackerSettings.DEFAULT_HANDOFF_LABELS.entries.joinToString(", ") { "${it.key}: ${it.value}" },
                    ),
                    ProfileKey(
                        "trusted_associations",
                        ProfileType.LIST,
                        default = GitHubTrackerSettings.DEFAULT_TRUSTED_ASSOCIATIONS.joinToString(", "),
                    ),
                    // m5-14: lets the preflight accept a token that is neither fine grained nor an installation token.
                    ProfileKey(GitHubTokenShape.ALLOW_KEY, ProfileType.BOOLEAN, default = "false"),
                ),
            secrets = setOf("token", GitHubTrackerSettings.APP_PRIVATE_KEY),
        )

    override val defaultActiveStates: List<String> = listOf("open")

    override val defaultTerminalStates: List<String> = listOf("closed")

    override val definedStates: List<String> = GitHubTracker.DEFINED_STATES

    override fun parse(
        provider: Map<String, Any?>,
        env: Map<String, String>,
    ): Any? =
        GitHubTrackerSettings.parse(provider, env).getOrElse { error ->
            throw if (error is GitHubConfigError) TrackerConfigException(error.category, error.message.orEmpty()) else error
        }

    /**
     * m5-00: trusted only when `trusted_associations` holds nothing broader than `OWNER`, `MEMBER` and `COLLABORATOR`.
     * An issue by another author is never dispatched (bl-157), and only its author or someone with triage access can
     * edit its title and body, so every human who can edit a dispatched issue holds triage access or more. The limits of
     * that rule are in `docs/plugins/tracker-github.md`, "Acceptance commands". Loop-640: a tracker that posts as a GitHub
     * App also dispatches the issues of `channel.approvers`, whom the operator names one by one, so they stay trusted.
     * Untrusted without settings.
     */
    override fun issueTextTrust(settings: Any?): IssueTextTrust {
        if (settings !is GitHubTrackerSettings) return IssueTextTrust.UNDECLARED
        val broader = settings.trustedAssociations.filter { it !in EDITOR_ASSOCIATIONS }
        if (broader.isEmpty()) return IssueTextTrust.Trusted
        val names = if (broader.size == 1) broader.single() else broader.dropLast(1).joinToString(", ") + " and " + broader.last()
        return IssueTextTrust.Untrusted("trusts $names")
    }

    /** The tracker of [settings], over its own GitHub clients, so its rate limit hold is its own. */
    override fun create(
        settings: Any?,
        context: TrackerContext,
    ): TrackerAdapter = create(settings, context, GitHubClients())

    /**
     * The tracker of [settings], sending through the client of [clients] for its API URL and token (m4-48): `loop run`
     * passes the clients it shares with pull request delivery, so one rate limit hold covers both (bl-50).
     */
    fun create(
        settings: Any?,
        context: TrackerContext,
        clients: GitHubClients,
    ): TrackerAdapter {
        require(settings is GitHubTrackerSettings) { "the github tracker is built from the settings its parse read" }
        return GitHubTracker(
            settings,
            onMalformed = context.onMalformed,
            requiredLabels = context.requiredLabels,
            clients = clients,
            onWarning = context.onWarning,
            approvers = context.approvers,
        )
    }

    private companion object {
        /**
         * The author associations a dispatched issue's author may hold for its text to be trusted (m5-00); anyone else
         * who can edit the issue holds triage access or more.
         */
        val EDITOR_ASSOCIATIONS = setOf("OWNER", "MEMBER", "COLLABORATOR")
    }
}
