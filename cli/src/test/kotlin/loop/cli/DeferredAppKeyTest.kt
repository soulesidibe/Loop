package loop.cli

import loop.core.secrets.KeychainSecrets
import loop.core.workflow.DeferredSecret
import loop.core.workflow.WorkflowError
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Loop-493: a workflow whose tracker posts as a GitHub App loads with deferred secrets, the load of `loop status`,
 * `loop trace`, `loop operator mcp` and `loop doctor`, when the App's key is a `keychain:` reference or an unset
 * `$NAME`. That load reads no Keychain item, names the key as deferred and builds no tracker settings. A load that
 * reads secrets still refuses a key that is not an RSA private key.
 */
class DeferredAppKeyTest {
    @TempDir
    lateinit var root: Path

    /** A keychain whose `security` does not exist, so any read fails the load. */
    private val keychain by lazy {
        KeychainSecrets(security = root.resolve("no-security"), env = emptyMap(), file = root.resolve("loop.keychain-db"))
    }

    private fun write(key: String): Path {
        val file = Files.createDirectories(root.resolve("w${System.nanoTime()}")).resolve("WORKFLOW.md")
        file.writeText(
            "---\n" +
                "tracker:\n" +
                "  kind: github\n" +
                "  provider:\n" +
                "    repo: owner/loop-playground\n" +
                "    app_client_id: Iv23liExample\n" +
                "    app_private_key: $key\n" +
                "  required_labels: [ready-for-agent]\n" +
                "channel:\n" +
                "  kind: terminal\n" +
                "  approvers: [octocat]\n" +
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

    private fun loader(
        env: Map<String, String> = emptyMap(),
        deferSecrets: Boolean = true,
    ) = workflowLoader(env = env, home = root, deferSecrets = deferSecrets, keychain = keychain)

    @Test
    fun `a keychain App key loads with deferred secrets without reading the Keychain`() {
        val workflow = loader().load(write("keychain:github-app-loop-owner")).getOrThrow()

        assertNull(workflow.trackerSettings)
        assertEquals(
            listOf(
                DeferredSecret(
                    "tracker.provider.app_private_key",
                    "keychain:github-app-loop-owner",
                    empty = false,
                    keychainService = "github-app-loop-owner",
                ),
            ),
            workflow.deferredSecrets,
        )
    }

    @Test
    fun `an App key from an unset variable loads with deferred secrets`() {
        val workflow = loader().load(write("\$LOOP_GITHUB_APP_KEY")).getOrThrow()

        assertNull(workflow.trackerSettings)
        assertEquals(
            listOf(DeferredSecret("tracker.provider.app_private_key", "LOOP_GITHUB_APP_KEY", empty = false)),
            workflow.deferredSecrets,
        )
    }

    @Test
    fun `the deferred load of loop doctor gives its draft for an App key in the Keychain`() {
        val path = write("keychain:github-app-loop-owner")
        val host =
            Host(
                env = mapOf("LOOP_HOME" to root.resolve("loop-home").toString()),
                launcherProperty = null,
                userHome = root.toString(),
                loopVersion = "0.5.0",
                workingDir = path.parent,
                keychain = keychain,
                osName = "Darwin",
            )

        val draft = host.workflowLoader(deferSecrets = true).load(path).getOrThrow()

        assertEquals(listOf("github"), draft.trackers.all.map { it.kind })
    }

    @Test
    fun `a load that reads secrets still refuses a key that is not an RSA private key`() {
        val error = loader(env = mapOf("APP_KEY" to "not a key"), deferSecrets = false).load(write("\$APP_KEY")).exceptionOrNull()

        assertIs<WorkflowError.TrackerConfig>(error)
        assertEquals(
            "tracker.provider.app_private_key uses \$APP_KEY, which holds no RSA private key, give the key GitHub made for the App",
            error.message,
        )
    }

    @Test
    fun `a deferred load still refuses a set variable that holds no RSA private key`() {
        val error = loader(env = mapOf("APP_KEY" to "not a key")).load(write("\$APP_KEY")).exceptionOrNull()

        assertIs<WorkflowError.TrackerConfig>(error)
        assertEquals(
            "tracker.provider.app_private_key uses \$APP_KEY, which holds no RSA private key, give the key GitHub made for the App",
            error.message,
        )
    }
}
