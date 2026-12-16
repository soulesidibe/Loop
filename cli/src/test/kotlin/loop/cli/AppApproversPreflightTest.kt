package loop.cli

import kotlinx.coroutines.runBlocking
import loop.core.template.TemplateEngine
import loop.core.workflow.Preflight
import loop.core.workflow.PreflightResult
import loop.core.workflow.WorkflowFile
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * op-07: once Loop posts as a GitHub App, `channel.approvers` must be written. Their default, the owner of the tracker
 * token, would be the App's bot, so the preflight of `loop run` and `loop doctor` refuses the workflow with a sentence
 * naming the setting.
 */
class AppApproversPreflightTest {
    @TempDir
    lateinit var root: Path

    private val env by lazy {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pem =
            "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(pair.private.encoded) + "\n-----END PRIVATE KEY-----\n"
        mapOf("APP_KEY" to pem, "GITHUB_TOKEN" to "github_pat_op07ApproversToken0123456789")
    }

    /** A workflow with a github tracker whose provider holds [provider], written to a folder of its own. */
    private fun write(
        provider: String,
        channel: String = "",
        extraTracker: String = "",
    ): Path {
        val file = Files.createDirectories(root.resolve("w${System.nanoTime()}")).resolve("WORKFLOW.md")
        file.writeText(
            "---\n" +
                "tracker:\n" +
                "  kind: github\n" +
                "  provider:\n" +
                "    repo: acme/widgets\n" +
                provider +
                "  required_labels: [ready-for-agent]\n" +
                extraTracker +
                channel +
                "runner:\n" +
                "  kind: command\n" +
                "runners:\n" +
                "  command:\n" +
                "    command: ./agent.sh\n" +
                "---\n" +
                "Prompt\n",
        )
        return file
    }

    private fun load(
        provider: String,
        channel: String = "",
        extraTracker: String = "",
    ): WorkflowFile = workflowLoader(env = env, home = root).load(write(provider, channel, extraTracker)).getOrThrow()

    private val app = "    app_client_id: Iv23liExample\n    app_private_key: \$APP_KEY\n"
    private val token = "    token: \$GITHUB_TOKEN\n"

    @Test
    fun `op-07 a tracker that posts as an App with no approvers fails the preflight, naming the setting`() {
        assertEquals(
            "channel.approvers is required when tracker.provider.app_client_id is set: Loop posts as the GitHub App, so the " +
                "default approver, the token's owner, would be the App itself. List there the GitHub logins whose comments count",
            approversProblem(load(app)),
        )
    }

    @Test
    fun `op-07 written approvers pass with an App`() {
        assertNull(approversProblem(load(app, channel = "channel:\n  kind: terminal\n  approvers: [octocat]\n")))
    }

    @Test
    fun `op-07 a token tracker keeps its default approver, the token's owner`() {
        assertNull(approversProblem(load(token)))
    }

    @Test
    fun `op-07 a second tracker that posts as an App is named by its place`() {
        val second =
            "trackers:\n" +
                "  - id: other\n" +
                "    kind: github\n" +
                "    provider:\n" +
                "      repo: acme/other\n" +
                "      app_client_id: Iv23liExample\n" +
                "      app_private_key: \$APP_KEY\n"
        val problem = approversProblem(load(token, extraTracker = second))
        assertEquals(true, problem?.startsWith("channel.approvers is required when trackers[0].provider.app_client_id is set"), problem)
    }

    @Test
    fun `op-07 the preflight refuses the load with the sentence, as an invalid config`() {
        val path = write(app)
        val result =
            runBlocking {
                Preflight(workflowLoader(env = env, home = root), path, TemplateEngine()) {
                    trackerProblem(it) ?: tokenProblem(it, env) ?: approversProblem(it)
                }.check()
            }

        val failed = assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", failed.code)
        assertContains(failed.message, "channel.approvers is required when tracker.provider.app_client_id is set")
    }
}
