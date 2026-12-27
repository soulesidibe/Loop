package loop.cli

import loop.core.secrets.KeychainReference
import loop.core.workflow.ChannelConfig
import loop.core.workflow.KeychainKeys
import loop.core.workflow.WorkflowError
import loop.tracker.github.GitHubTrackerSettings
import java.net.URI

/** Loop-641: the GitHub App that an existing `WORKFLOW.md` posts as, for `loop init --force`, which replaces the file. */
internal class WorkflowGitHubApp(
    val clientId: String,
    /** `owner/name` of its tracker, null when the file names none. */
    val repo: String?,
    /** `app_private_key` when it is a reference, null when the file holds the key itself or none. */
    val reference: String?,
    /** Whether the file holds the key itself. */
    val literalKey: Boolean,
    /** `channel.approvers`, empty when the file has none that Loop takes. */
    val approvers: List<String>,
    /** Whether its tracker is on a GitHub Enterprise server. */
    val enterprise: Boolean,
)

/** What a `WORKFLOW.md` says of its GitHub trackers, read as plain YAML, so another problem of the file hides nothing. */
internal object WorkflowGitHubApps {
    const val PROVIDER = "tracker.provider"

    /**
     * The `provider` key paths of the workflow's GitHub trackers, as [scalars] names them: `tracker.provider` unless the
     * workflow's one tracker is of another kind, and each `trackers[<i>].provider` of kind github.
     */
    fun providers(scalars: Map<String, String>): List<String> {
        val single = PROVIDER.takeIf { scalars["tracker.kind"].let { it == null || it.trim() == GITHUB } }
        val listed =
            scalars.keys
                .mapNotNull { TRACKERS_KIND.matchEntire(it)?.groupValues?.get(1) }
                .filter { scalars["trackers[$it].kind"]?.trim() == GITHUB }
                .map { "trackers[$it].provider" }
        return listOfNotNull(single) + listed
    }

    /**
     * The GitHub Apps that the workflow [text] names, the one of its first tracker first, or a failure saying why its
     * front matter could not be read.
     */
    fun of(text: String): Result<List<WorkflowGitHubApp>> =
        KeychainKeys.scalars(text).map { scalars ->
            val approvers = scalars.filterKeys { APPROVER.matches(it) }.values.toList()
            providers(scalars).mapNotNull { provider ->
                val clientId = scalars["$provider.${GitHubTrackerSettings.APP_CLIENT_ID}"]?.trim() ?: return@mapNotNull null
                val key = scalars["$provider.${GitHubTrackerSettings.APP_PRIVATE_KEY}"]?.trim()?.takeIf { it.isNotEmpty() }
                val reference = key?.takeIf { KeychainReference.serviceOf(it) != null || VARIABLE.matches(it) }
                WorkflowGitHubApp(
                    clientId = clientId,
                    repo = scalars["$provider.repo"]?.trim(),
                    reference = reference,
                    literalKey = key != null && reference == null,
                    approvers = logins(approvers),
                    enterprise = scalars["$provider.api_url"]?.let(::enterprise) ?: false,
                ).takeIf { GitHubTrackerSettings.CLIENT_ID.matches(clientId) }
            }
        }

    /** [written] as `channel.approvers` takes them, empty when it refuses one. */
    fun logins(written: List<String>): List<String> =
        try {
            if (written.isEmpty()) emptyList() else ChannelConfig.approvers(written).orEmpty()
        } catch (e: WorkflowError) {
            emptyList()
        }

    /** Whether [apiUrl] is not the one of github.com. */
    fun enterprise(apiUrl: String): Boolean =
        runCatching { URI(apiUrl.trim().trimEnd('/')) }.getOrNull() != GitHubTrackerSettings.DEFAULT_API_URL

    private const val GITHUB = "github"
    private val TRACKERS_KIND = Regex("""trackers\[(\d+)]\.kind""")
    private val APPROVER = Regex("""channel\.${ChannelConfig.APPROVERS}\[\d+]""")
    private val VARIABLE = Regex("""\$[A-Za-z_][A-Za-z0-9_]*""")
}
