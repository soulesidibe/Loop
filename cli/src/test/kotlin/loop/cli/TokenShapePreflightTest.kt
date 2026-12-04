package loop.cli

import kotlinx.coroutines.runBlocking
import loop.core.secrets.KeychainSecrets
import loop.core.template.TemplateEngine
import loop.core.workflow.Preflight
import loop.core.workflow.PreflightResult
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * m5-14, story 157: the preflight refuses a tracker or pull request token that is neither fine grained (`github_pat_`)
 * nor a GitHub App installation token (`ghs_`), unless `allow_classic_token: true` sits beside it. It checks the value as
 * resolved, from `$NAME` or `keychain:`, and its message names the setting and the prefix found, never the value.
 */
class TokenShapePreflightTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** The part of every fake token after its prefix, which no message may show. */
    private val secret = "m514Secret0123456789abcdefghijklmnop"

    private val fineGrained = "github_pat_$secret"
    private val installation = "ghs_$secret"
    private val cliToken = "gho_$secret"
    private val classic = "ghp_$secret"

    /** A github tracker whose token is `$GITHUB_TOKEN`, with [allow] beside it when set. */
    private fun trackerWorkflow(allow: String? = null): Path =
        root.resolve("WORKFLOW.md").also {
            it.writeText(
                "---\n" +
                    "tracker:\n" +
                    "  kind: github\n" +
                    "  provider:\n" +
                    "    repo: owner/loop-playground\n" +
                    "    token: \$GITHUB_TOKEN\n" +
                    (allow?.let { value -> "    allow_classic_token: $value\n" } ?: "") +
                    "  required_labels: [ready-for-agent]\n" +
                    "sandbox:\n" +
                    "  kind: none\n" +
                    "runner:\n" +
                    "  kind: command\n" +
                    "runners:\n" +
                    "  command:\n" +
                    "    command: agent.sh\n" +
                    "---\n" +
                    "Work on {{ issue.identifier }}\n",
            )
        }

    /** The files tracker with pull request delivery whose token is [token], with [allow] beside it when set. */
    private fun pullRequestWorkflow(
        token: String = "\$LOOP_PR_TOKEN",
        allow: String? = null,
    ): Path {
        val allowLine = allow?.let { "        allow_classic_token: $it\n" } ?: ""
        fixture.writeWorkflow(
            extra =
                "kinds:\n" +
                    "  code:\n" +
                    "    delivery:\n" +
                    "      pull_request:\n" +
                    "        repo: acme/widgets\n" +
                    "        token: $token\n" +
                    allowLine +
                    "    verify:\n" +
                    "      checks:\n" +
                    "        - { type: command, run: \"true\" }\n",
        )
        return fixture.workflow
    }

    /** The preflight of `loop run` up to the token check, the tracker check then the token check; the failure without its source. */
    private fun preflight(
        path: Path,
        env: Map<String, String>,
        keychain: KeychainSecrets = KeychainSecrets(env = env),
    ): PreflightResult =
        runBlocking {
            Preflight(workflowLoader(env, root, keychain = keychain), path, TemplateEngine()) {
                trackerProblem(it) ?: tokenProblem(it, env)
            }.check()
        }.let { if (it is PreflightResult.Failed) it.copy(source = null) else it }

    private fun assertRefused(
        result: PreflightResult,
        setting: String,
        prefix: String,
    ) {
        val failed = assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", failed.code, failed.toString())
        assertContains(failed.message, setting)
        assertContains(failed.message, prefix)
        assertContains(failed.message, "allow_classic_token")
        assertFalse(secret in failed.message, "the message shows the token: ${failed.message}")
    }

    @Test
    fun `a tracker token passes fine grained or as an installation token, and fails as a gh CLI or a classic token`() {
        val path = trackerWorkflow()

        assertIs<PreflightResult.Ok>(preflight(path, mapOf("GITHUB_TOKEN" to fineGrained)))
        assertIs<PreflightResult.Ok>(preflight(path, mapOf("GITHUB_TOKEN" to installation)))
        assertRefused(preflight(path, mapOf("GITHUB_TOKEN" to cliToken)), "tracker.provider.token", "gho_")
        assertRefused(preflight(path, mapOf("GITHUB_TOKEN" to classic)), "tracker.provider.token", "ghp_")
    }

    @Test
    fun `allow_classic_token true beside the tracker token lets a classic token pass`() {
        assertIs<PreflightResult.Ok>(preflight(trackerWorkflow(allow = "true"), mapOf("GITHUB_TOKEN" to classic)))
        assertRefused(preflight(trackerWorkflow(allow = "false"), mapOf("GITHUB_TOKEN" to classic)), "tracker.provider.token", "ghp_")
    }

    @Test
    fun `a pull request token passes fine grained or as an installation token, and fails as a gh CLI or a classic token`() {
        val path = pullRequestWorkflow()
        val setting = "kinds.code.delivery.pull_request.token"

        assertIs<PreflightResult.Ok>(preflight(path, mapOf("LOOP_PR_TOKEN" to fineGrained)))
        assertIs<PreflightResult.Ok>(preflight(path, mapOf("LOOP_PR_TOKEN" to installation)))
        assertRefused(preflight(path, mapOf("LOOP_PR_TOKEN" to cliToken)), setting, "gho_")
        assertRefused(preflight(path, mapOf("LOOP_PR_TOKEN" to classic)), setting, "ghp_")
    }

    @Test
    fun `allow_classic_token true beside the pull request token lets a classic token pass`() {
        assertIs<PreflightResult.Ok>(preflight(pullRequestWorkflow(allow = "true"), mapOf("LOOP_PR_TOKEN" to classic)))
    }

    @Test
    fun `a token with no GitHub prefix fails without showing any of it`() {
        val result = preflight(trackerWorkflow(), mapOf("GITHUB_TOKEN" to secret))

        val failed = assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", failed.code)
        assertContains(failed.message, "tracker.provider.token")
        assertContains(failed.message, "no GitHub prefix")
        assertFalse(secret.take(8) in failed.message, failed.message)
    }

    @Test
    fun `a pull request token read from the Keychain is checked as resolved`() {
        val security =
            root.resolve("fake-security").also { script ->
                // Loop-207: Loop unlocks its keychain file with the empty password before each read.
                script.writeText(
                    "#!/bin/sh\n[ \"\$1\" = unlock-keychain ] && exit 0\nif [ \"\$3\" = loop-m514-pr ]; then printf '%s\\n' '$cliToken'; exit 0; fi\nexit 44\n",
                )
                script.setPosixFilePermissions(permissions("rwx------"))
            }

        val keychain = KeychainSecrets(security = security, env = emptyMap(), file = fixture.keychainFile)

        val result = preflight(pullRequestWorkflow(token = "keychain:loop-m514-pr"), emptyMap(), keychain)

        assertRefused(result, "kinds.code.delivery.pull_request.token", "gho_")
    }

    @Test
    fun `an extra github tracker's token is checked under its own setting`() {
        val path =
            root.resolve("WORKFLOW.md").also {
                it.writeText(
                    "---\n" +
                        "tracker:\n" +
                        "  kind: files\n" +
                        "  required_labels: [ready-for-agent]\n" +
                        "trackers:\n" +
                        "  - id: gh\n" +
                        "    kind: github\n" +
                        "    provider:\n" +
                        "      repo: owner/loop-playground\n" +
                        "      token: \$GITHUB_TOKEN\n" +
                        "    required_labels: [ready-for-agent]\n" +
                        "sandbox:\n" +
                        "  kind: none\n" +
                        "runner:\n" +
                        "  kind: command\n" +
                        "runners:\n" +
                        "  command:\n" +
                        "    command: agent.sh\n" +
                        "---\n" +
                        "Work on {{ issue.identifier }}\n",
                )
            }

        assertRefused(preflight(path, mapOf("GITHUB_TOKEN" to classic)), "trackers[0].provider.token", "ghp_")
        assertIs<PreflightResult.Ok>(preflight(path, mapOf("GITHUB_TOKEN" to fineGrained)))
    }

    @Test
    fun `loop run refuses a classic pull request token at startup, naming the setting and never the value`() {
        fixture.issue("t-1")
        pullRequestWorkflow()

        val result = fixture.loop("run", fixture.workflow.toString(), "--once", env = mapOf("LOOP_PR_TOKEN" to classic))

        assertNotEquals(0, result.exitCode, result.toString())
        assertContains(result.stderr, "kinds.code.delivery.pull_request.token")
        assertContains(result.stderr, "ghp_")
        assertFalse(secret in result.stdout + result.stderr, result.toString())
        assertEquals("todo", fixture.stateOf("t-1"))
    }
}
