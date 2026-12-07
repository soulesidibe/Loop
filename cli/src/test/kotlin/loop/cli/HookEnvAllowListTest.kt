package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * m5-12, story 146: `loop run` gives its hooks, the workspace hooks and `on_human_needed`, an allow listed environment.
 * Of the host they keep the basic names and `hooks.env_allow`, never a name the workflow references, beside the `LOOP_*`
 * variables Loop sets, and git in a hook runs with Loop's pins.
 */
class HookEnvAllowListTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** Host secrets: an SSH agent, a Google key and tokens, one of them referenced by the workflow. */
    private val secrets =
        mapOf(
            "SSH_AUTH_SOCK" to "/tmp/ssh-agent.sock",
            "GEMINI_API_KEY" to "AIzaHostSecretKey",
            "WIDGETS_PR_TOKEN" to "github_pat_host_secret_token",
            "GH_TOKEN" to "gho_host_secret_token",
        )

    /** The lines of an `env` dump that name one of [secrets] or hold one of their values, empty when none does. */
    private fun leaks(dump: List<String>): List<String> =
        dump.filter { line -> secrets.any { (name, value) -> line.startsWith("$name=") || value in line } }

    @Test
    fun `the workspace hooks and the notice hook keep only the basic names, hooks env_allow and the LOOP variables`() {
        UnixSockets.assumeConnect()
        val createDump = root.resolve("after-create-env.txt")
        val noticeDump = root.resolve("notice-env.txt")
        fixture.writeWorkflow(
            extra =
                """
                |agent:
                |  max_turns: 1
                |kinds:
                |  code:
                |    delivery: { policy: human }
                |    verify:
                |      checks:
                |        - { type: command, run: "test -f hello.txt" }
                |hooks:
                |  after_create: "env > '$createDump'"
                |  on_human_needed: "env > '$noticeDump'"
                |  env_allow: [ALLOWED_HOOK_VALUE, WIDGETS_PR_TOKEN]
                """.trimMargin(),
        )
        // A token the workflow references stays out even when hooks.env_allow lists it.
        fixture.workflow.writeText(
            fixture.workflow.readText().replace("  kind: files\n", "  kind: files\n  provider:\n    token: ${'$'}WIDGETS_PR_TOKEN\n"),
        )
        fixture.issue("t-1")

        val result =
            fixture.loop(
                "run",
                fixture.workflow.toString(),
                "--once",
                env = secrets + mapOf("ALLOWED_HOOK_VALUE" to "allowed", "UNLISTED_HOOK_VALUE" to "unlisted"),
            )

        assertEquals(0, result.exitCode, result.toString())
        listOf(createDump, noticeDump).forEach { file ->
            val dump = file.readLines()
            assertEquals(emptyList(), leaks(dump), "$file")
            assertTrue(dump.none { it.startsWith("UNLISTED_HOOK_VALUE=") }, "an unlisted host name reaches $file")
            assertTrue("ALLOWED_HOOK_VALUE=allowed" in dump, "a hooks.env_allow name reaches $file")
            assertTrue("HOME=${fixture.homeDir}" in dump, "a basic name reaches $file")
            assertTrue(dump.any { it.startsWith("LOOP_WORKFLOW=") && it.endsWith("/WORKFLOW.md") }, "LOOP_WORKFLOW reaches $file")
            assertTrue("GIT_CONFIG_KEY_0=core.hooksPath" in dump && "GIT_NO_LAZY_FETCH=1" in dump, "the git pins reach $file")
        }
        assertTrue("LOOP_WORKSPACE_KEY=t-1" in createDump.readLines(), "the workspace hook gets its LOOP_ variables")
        assertTrue("LOOP_NOTICE_EVENT=approval_waiting" in noticeDump.readLines(), "the notice hook gets its LOOP_NOTICE_ variables")
    }
}
