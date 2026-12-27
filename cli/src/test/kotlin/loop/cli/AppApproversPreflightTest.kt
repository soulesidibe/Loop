package loop.cli

import loop.core.secrets.KeychainSecrets
import loop.core.template.TemplateEngine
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
import kotlin.test.assertTrue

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
    fun `op-07 the startup checks of loop run and loop doctor refuse the workflow with the sentence, written approvers pass it`() {
        val loopHome = root.resolve("loop-home")
        val processEnv = env + ("LOOP_HOME" to loopHome.toString())

        fun startup(path: Path): Result<WorkflowFile> {
            val host =
                Host(
                    env = processEnv,
                    launcherProperty = null,
                    userHome = root.toString(),
                    loopVersion = "0.5.0",
                    workingDir = path.parent,
                    keychain = KeychainSecrets(env = processEnv, file = root.resolve("loop.keychain-db")),
                    osName = "Linux",
                )
            return StartupChecks(host, TemplateEngine()).load(host.workflowLoader(), path)
        }

        val refused = startup(write(app)).exceptionOrNull()
        val passed = startup(write(app, channel = "channel:\n  kind: terminal\n  approvers: [octocat]\n"))

        assertIs<StartupFailure>(refused, refused.toString())
        assertContains(refused.sentence, "channel.approvers is required when tracker.provider.app_client_id is set")
        // The other startup checks need a whole project; what matters is that the approvers no longer stop the load.
        val later = (passed.exceptionOrNull() as? StartupFailure)?.sentence.orEmpty()
        assertTrue("channel.approvers" !in later, later)
    }

    @Test
    fun `Loop-640 a reload that changes the approvers of an App warns that author trust waits for a restart`() {
        fun channel(logins: String) = "channel:\n  kind: terminal\n  approvers: [$logins]\n"
        val previous = load(app, channel("octocat"))

        assertEquals(
            listOf(
                "channel.approvers changed, Loop mentions and obeys the new approvers now, but it keeps trusting the issues and " +
                    "comments of the approvers it started with until loop run is restarted",
            ),
            reloadWarnings(previous, load(app, channel("octocat, hubot")), env),
        )
        assertEquals(emptyList(), reloadWarnings(previous, load(app, channel("Octocat")), env), "the same login in another case")
        assertEquals(emptyList(), reloadWarnings(load(token, channel("octocat")), load(token, channel("hubot")), env), "a token")
    }
}
