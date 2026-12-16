package loop.tracker.github

import loop.api.IssueTextTrust
import loop.api.ProfileKey
import loop.api.ProfileType
import loop.api.TrackerConfigException
import loop.api.TrackerContext
import loop.api.TrackerProvider
import java.util.ServiceLoader
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** m3-05: the `github` tracker plugin, registered in `META-INF/services/loop.api.TrackerProvider`. */
class GitHubTrackerProviderTest {
    private val provider = GitHubTrackerProvider()

    @Test
    fun `it is found with ServiceLoader under the github kind`() {
        val kinds = ServiceLoader.load(TrackerProvider::class.java).map { it.kind }

        assertEquals(listOf("github"), kinds)
    }

    @Test
    fun `its profile declares every provider key, the token as its secret`() {
        assertEquals(
            listOf(
                ProfileKey("repo", ProfileType.STRING, required = true),
                ProfileKey("token", ProfileType.STRING),
                ProfileKey("app_client_id", ProfileType.STRING),
                ProfileKey("app_private_key", ProfileType.STRING),
                ProfileKey("api_url", ProfileType.STRING, default = "https://api.github.com"),
                ProfileKey("labels", ProfileType.LIST, default = "empty"),
                ProfileKey("handoff_labels", ProfileType.MAP, default = "review: needs-review, needs_info: needs-info"),
                ProfileKey("trusted_associations", ProfileType.LIST, default = "OWNER, MEMBER, COLLABORATOR"),
                ProfileKey("allow_classic_token", ProfileType.BOOLEAN, default = "false"),
            ),
            provider.profile.keys,
        )
        assertEquals(setOf("token", "app_private_key"), provider.profile.secrets)
        assertEquals(emptyMap(), provider.profile.limits)
    }

    @Test
    fun `its default states are open and closed, its defined states add the handoff states`() {
        assertEquals(listOf("open"), provider.defaultActiveStates)
        assertEquals(listOf("closed"), provider.defaultTerminalStates)
        assertEquals(GitHubTracker.DEFINED_STATES, provider.definedStates)
    }

    @Test
    fun `its settings reader keeps the spec 11_4 categories`() {
        val missing = assertFailsWith<TrackerConfigException> { provider.parse(mapOf("repo" to "o/r"), emptyMap()) }
        assertEquals("missing_tracker_secret", missing.category)
        assertEquals("tracker.provider.token is required, or app_client_id and app_private_key to post as a GitHub App", missing.message)

        val invalid = assertFailsWith<TrackerConfigException> { provider.parse(mapOf("repo" to "nope", "token" to "t"), emptyMap()) }
        assertEquals("invalid_tracker_config", invalid.category)
    }

    @Test
    fun `it builds a github tracker from its settings and the required labels of the context`() {
        val settings = provider.parse(mapOf("repo" to "o/r", "token" to "\$TOKEN"), mapOf("TOKEN" to "ghp_provider0123456789"))

        val dir = createTempDirectory("loop-github-provider")
        assertIs<GitHubTracker>(provider.create(settings, TrackerContext(dir, dir, requiredLabels = { listOf("ready") })))
        assertFailsWith<IllegalArgumentException> { provider.create(null, TrackerContext(dir, dir)) }
    }

    /** The settings of a provider whose `trusted_associations` is [associations], the default when null. */
    private fun settings(associations: List<String>?): Any? =
        provider.parse(
            mapOf("repo" to "o/r", "token" to "\$TOKEN") + (associations?.let { mapOf("trusted_associations" to it) } ?: emptyMap()),
            mapOf("TOKEN" to "ghp_provider0123456789"),
        )

    @Test
    fun `m5-00 the default trusted_associations declare the issue text trusted`() {
        assertEquals(IssueTextTrust.Trusted, provider.issueTextTrust(settings(null)))
    }

    @Test
    fun `m5-00 trusted_associations of OWNER alone declare the issue text trusted`() {
        assertEquals(IssueTextTrust.Trusted, provider.issueTextTrust(settings(listOf("OWNER"))))
    }

    @Test
    fun `m5-00 trusted_associations with CONTRIBUTOR declare the issue text untrusted, naming it`() {
        assertEquals(
            IssueTextTrust.Untrusted("trusts CONTRIBUTOR"),
            provider.issueTextTrust(settings(listOf("OWNER", "MEMBER", "COLLABORATOR", "contributor"))),
        )
    }

    @Test
    fun `m5-00 trusted_associations with NONE declare the issue text untrusted, naming it`() {
        assertEquals(
            IssueTextTrust.Untrusted("trusts FIRST_TIMER and NONE"),
            provider.issueTextTrust(settings(listOf("OWNER", "FIRST_TIMER", "NONE"))),
        )
        assertEquals(IssueTextTrust.UNDECLARED, provider.issueTextTrust(null), "no settings, nothing to trust")
    }
}
