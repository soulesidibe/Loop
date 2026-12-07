package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.RiskReviewRequest
import loop.core.verify.Holdouts
import loop.core.workflow.WorkflowFile
import loop.core.workflow.WorkflowLoader
import loop.runner.claudecode.ClaudeCodeRiskReviewer
import loop.runner.codex.CodexRiskReviewer
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * m5-11, story 145: agents, checks and the merge risk reviewers get an allow listed environment only. Of the host they
 * keep the basic names and `agent.env_allow`, so `SSH_AUTH_SOCK`, `GEMINI_API_KEY` and a token nobody named never reach
 * them, and a holdout check still gets `LOOP_HOLDOUT` from Loop.
 */
class AgentEnvAllowListTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** The host secrets of the m4-43 wave: an SSH agent, a Google key and tokens, one of them referenced by the workflow. */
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

    private fun executable(
        path: Path,
        text: String,
        mode: String = "rwxr-xr-x",
    ): Path =
        path.also {
            it.parent.createDirectories()
            it.writeText(text)
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString(mode))
        }

    @Test
    fun `no unnamed host secret reaches the agent, a visible check or a holdout check, and LOOP_HOLDOUT reaches the holdout`() {
        UnixSockets.assumeConnect()
        val agentDump = root.resolve("agent-env.txt")
        val checkDump = root.resolve("check-env.txt")
        val holdoutDump = root.resolve("holdout-env.txt")
        fixture.agentScript.writeText("#!/bin/sh\nset -e\nenv > '$agentDump'\nloop tool move review\n")
        executable(fixture.loopHome.resolve("holdout/acceptance.sh"), "#!/bin/sh\nenv > '$holdoutDump'\n", mode = "rwx------")
        fixture.writeWorkflow(
            extra =
                """
                |agent:
                |  env_allow: [ALLOWED_TEST_VALUE, WIDGETS_PR_TOKEN]
                |kinds:
                |  code:
                |    delivery: { policy: auto, auto_merge: { enabled: true } }
                |    verify:
                |      checks:
                |        - { type: command, run: "env > '$checkDump'" }
                |      holdout:
                |        - { type: command, run: "${'$'}LOOP_HOLDOUT/acceptance.sh" }
                """.trimMargin(),
        )
        // A token the workflow references stays out even when agent.env_allow lists it.
        fixture.workflow.writeText(
            fixture.workflow.readText().replace("  kind: files\n", "  kind: files\n  provider:\n    token: ${'$'}WIDGETS_PR_TOKEN\n"),
        )
        fixture.issue("t-1")

        val result =
            fixture.loop(
                "run",
                fixture.workflow.toString(),
                "--once",
                env = secrets + mapOf("ALLOWED_TEST_VALUE" to "allowed", "LOOP_HOLDOUT" to "/host/export/of/the/holdouts"),
            )

        assertEquals(0, result.exitCode, result.toString())
        val holdoutDir = Holdouts.dir(fixture.loopHome).toString()
        listOf(agentDump, checkDump, holdoutDump).forEach { file ->
            val dump = file.readLines()
            assertEquals(emptyList(), leaks(dump), "$file")
            assertTrue("ALLOWED_TEST_VALUE=allowed" in dump, "an agent.env_allow name reaches $file")
            assertTrue("HOME=${fixture.homeDir}" in dump, "a basic name reaches $file")
        }
        listOf(agentDump, checkDump).forEach { file ->
            assertTrue(file.readLines().none { it.startsWith("${Holdouts.ENV}=") }, "LOOP_HOLDOUT reached $file")
        }
        assertTrue("${Holdouts.ENV}=$holdoutDir" in holdoutDump.readLines(), "the holdout check gets Loop's LOOP_HOLDOUT")
    }

    /** A workflow whose merge risk reviewer is [reviewer], `agent.env_allow` naming one harmless name and a referenced token. */
    private fun reviewedWorkflow(
        reviewer: String,
        host: Map<String, String>,
    ): WorkflowFile {
        val file = root.resolve("reviewed/WORKFLOW.md").also { it.parent.createDirectories() }
        file.writeText(
            """
            |---
            |tracker:
            |  kind: files
            |sandbox:
            |  kind: none
            |runner:
            |  kind: command
            |runners:
            |  command:
            |    command: ./agent.sh
            |agent:
            |  env_allow: [ALLOWED_TEST_VALUE, WIDGETS_PR_TOKEN]
            |kinds:
            |  code:
            |    delivery:
            |      policy: auto
            |      auto_merge: { enabled: true }
            |      risk: { reviewer: $reviewer }
            |      pull_request:
            |        repo: acme/widgets
            |        token: ${'$'}WIDGETS_PR_TOKEN
            |        base: main
            |        merge: { method: merge, ci: none }
            |      on_delivered: { move_to: done }
            |    verify:
            |      checks: []
            |---
            |Prompt
            """.trimMargin(),
        )
        return WorkflowLoader(env = host, home = root).load(file).getOrThrow()
    }

    @Test
    fun `no unnamed host secret reaches the Claude Code or the Codex merge risk reviewer`() =
        runBlocking {
            val bin = root.resolve("bin-reviewers")
            val claudeDump = root.resolve("claude-env.txt")
            val codexDump = root.resolve("codex-env.txt")
            executable(
                bin.resolve("claude"),
                "#!/bin/sh\nenv > '$claudeDump'\ncat > /dev/null\necho '{\"type\":\"result\",\"is_error\":false,\"result\":\"{}\"}'\n",
            )
            executable(bin.resolve("codex"), "#!/bin/sh\nenv > '$codexDump'\nexit 1\n")
            val host = secrets + mapOf("PATH" to "$bin:/usr/bin:/bin", "HOME" to root.toString(), "ALLOWED_TEST_VALUE" to "allowed")
            val workspace = root.resolve("workspaces/t-1").createDirectories().toRealPath()

            val claudeWorkflow = reviewedWorkflow("claude-sonnet-5-5", host)
            val claude = assertIs<ClaudeCodeRiskReviewer>(riskReviewerFor(claudeWorkflow, host, agentEnvAllowedNames(claudeWorkflow)))
            claude.review(RiskReviewRequest(workspace, "claude-sonnet-5-5", "Review this.", 10_000)).getOrThrow()
            val codexWorkflow = reviewedWorkflow("gpt-6.1-sol", host)
            val codex = assertIs<CodexRiskReviewer>(riskReviewerFor(codexWorkflow, host, agentEnvAllowedNames(codexWorkflow)))
            codex.review(RiskReviewRequest(workspace, "gpt-6.1-sol", "Review this.", 10_000))

            listOf(claudeDump, codexDump).forEach { file ->
                val dump = file.readLines()
                assertEquals(emptyList(), leaks(dump), "$file")
                assertTrue("ALLOWED_TEST_VALUE=allowed" in dump, "an agent.env_allow name reaches $file")
                assertTrue("HOME=$root" in dump, "a basic name reaches $file")
            }
        }
}
