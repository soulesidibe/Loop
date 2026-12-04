package loop.core.workflow

import loop.api.PluginProfile
import loop.api.ProfileKey
import loop.api.ProfileType
import loop.core.secrets.KeychainSecrets
import java.nio.file.Path
import kotlin.io.path.createFile
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * m5-13: a secret of `tracker.provider`, of a `trackers:` entry's `provider` or `kinds.code.delivery.pull_request.token`
 * may be `keychain:<service>` beside `$NAME`. The loader reads it through the host's [KeychainSecrets], here over a fake
 * `security` that knows `loop-tracker` and `loop-pr`, and keeps the values in [WorkflowFile.keychainValues] only.
 */
class KeychainReferenceConfigTest {
    private val folder: Path = createTempDirectory("loop-keychain-reference").toRealPath()

    /** #196: Loop's own keychain file, empty: the fake `security` answers for it. */
    private val file: Path = folder.resolve("loop.keychain-db").createFile()

    private val trackerValue = "github_pat_m513TrackerValue0123456789"
    private val pullRequestValue = "github_pat_m513PullRequestValue0123456"

    private val calls: Path = folder.resolve("security-calls.log")

    private val security: Path =
        folder.resolve("security").also { script ->
            script.writeText(
                """
                |#!/bin/sh
                |# Loop-207: Loop unlocks its keychain file with the empty password before each read.
                |[ "${'$'}1" = unlock-keychain ] && exit 0
                |echo "${'$'}3" >> "$calls"
                |case "${'$'}3" in
                |  loop-tracker) printf '%s\n' "$trackerValue" ;;
                |  loop-pr) printf '%s\n' "$pullRequestValue" ;;
                |  *) echo "security: The specified item could not be found in the keychain." >&2; exit 44 ;;
                |esac
                |
                """.trimMargin(),
            )
            script.setPosixFilePermissions(permissions("rwx------"))
        }

    private val tracker =
        FakeTrackerProvider(
            profile =
                PluginProfile(
                    keys =
                        listOf(
                            ProfileKey("repo", ProfileType.STRING, required = true),
                            ProfileKey("token", ProfileType.STRING, required = true),
                        ),
                    secrets = setOf("token"),
                ),
        ) { provider, _ -> "settings with ${provider["token"]}" }

    private fun loader(deferSecrets: Boolean = false) =
        WorkflowLoader(
            env = emptyMap(),
            trackerCheck = TrackerCheck.of(listOf(tracker, FakeTrackerProvider(kind = "files"))),
            deferSecrets = deferSecrets,
            keychain = KeychainSecrets(security = security, env = emptyMap(), file = file),
        )

    private fun write(
        token: String,
        pullRequestToken: String? = null,
        repo: String = "o/r",
    ): Path =
        folder.resolve("WORKFLOW.md").also {
            val delivery =
                pullRequestToken
                    ?.let { "kinds:\n  code:\n    delivery:\n      pull_request:\n        token: $it\n    verify:\n      checks: []\n" }
                    .orEmpty()
            it.writeText(
                "---\ntracker:\n  kind: fake\n  provider:\n    repo: $repo\n    token: $token\n" +
                    "runner:\n  kind: command\nrunners:\n  command:\n    command: ./agent.sh\n" + delivery +
                    "---\nWork on {{ issue.identifier }}\n",
            )
        }

    @Test
    fun `a tracker token reference reaches the plugin as its value and the workflow keeps the reference as written`() {
        val workflow = loader().load(write("keychain:loop-tracker")).getOrThrow()

        assertEquals("settings with $trackerValue", workflow.trackerSettings)
        assertEquals(trackerValue, workflow.keychainValues["loop-tracker"])
        assertEquals(ConfigValue.Str("keychain:loop-tracker"), workflow.config.trackerProvider["token"])
        // The fake plugin's settings hold the value on purpose; the rest of the workflow never shows it.
        assertFalse(trackerValue in workflow.copy(trackerSettings = null).toString(), "the workflow's text shows the value")
    }

    @Test
    fun `a reference in a key the tracker does not declare a secret is never read, the plugin sees it as written`() {
        val workflow = loader().load(write("keychain:loop-tracker", repo = "keychain:loop-pr")).getOrThrow()

        assertEquals("keychain:loop-pr", tracker.seen?.get("repo"))
        assertEquals(listOf("loop-tracker"), calls.readText().lines().filter { it.isNotBlank() })
        assertNull(workflow.keychainValues["loop-pr"])
    }

    @Test
    fun `a value a load read before it failed stays in the host's reader, for the redactor`() {
        val keychain = KeychainSecrets(security = security, env = emptyMap(), file = file)
        val loader = WorkflowLoader(env = emptyMap(), trackerCheck = TrackerCheck.of(listOf(tracker)), keychain = keychain)

        val error = loader.load(write("keychain:loop-tracker", pullRequestToken = "keychain:loop-absent")).exceptionOrNull()

        assertIs<WorkflowError.KeychainSecret>(error)
        assertEquals(trackerValue, keychain.values()["loop-tracker"])
    }

    @Test
    fun `a pull request token reference is read and named by its service`() {
        val workflow = loader().load(write("keychain:loop-tracker", pullRequestToken = "keychain:loop-pr")).getOrThrow()
        val pullRequest =
            workflow.config.kinds
                ?.code
                ?.delivery
                ?.pullRequest

        assertEquals("loop-pr", pullRequest?.tokenKeychainService)
        assertNull(pullRequest?.tokenEnvName)
        assertEquals(pullRequestValue, workflow.keychainValues["loop-pr"])
    }

    @Test
    fun `a missing item fails the load naming the key and the service, never a value`() {
        val error = loader().load(write("keychain:loop-absent")).exceptionOrNull()

        assertIs<WorkflowError.KeychainSecret>(error)
        assertEquals("tracker.provider.token: the Keychain item loop-absent is not in Loop's keychain file $file", error.message)
    }

    @Test
    fun `a missing pull request item fails the load naming its key`() {
        val error = loader().load(write("keychain:loop-tracker", pullRequestToken = "keychain:loop-absent")).exceptionOrNull()

        assertIs<WorkflowError.KeychainSecret>(error)
        assertEquals(
            "kinds.code.delivery.pull_request.token: the Keychain item loop-absent is not in Loop's keychain file $file",
            error.message,
        )
    }

    @Test
    fun `a load with deferred secrets never runs security and names the reference instead`() {
        val workflow = loader(deferSecrets = true).load(write("keychain:loop-tracker", pullRequestToken = "keychain:loop-pr")).getOrThrow()

        assertFalse(calls.exists(), if (calls.exists()) calls.readText() else "")
        assertNull(workflow.trackerSettings)
        assertEquals(
            listOf(
                "tracker.provider.token reads the Keychain item loop-tracker, which a command that only reads does not read",
                "kinds.code.delivery.pull_request.token reads the Keychain item loop-pr, which a command that only reads does not read",
            ),
            workflow.deferredSecrets.map { it.sentence },
        )
    }
}
