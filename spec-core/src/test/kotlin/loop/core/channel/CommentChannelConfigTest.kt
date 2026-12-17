package loop.core.channel

import kotlinx.coroutines.runBlocking
import loop.core.sandbox.SandboxCheck
import loop.core.template.TemplateEngine
import loop.core.workflow.ChannelConfig
import loop.core.workflow.Preflight
import loop.core.workflow.PreflightResult
import loop.core.workflow.SandboxPreflight
import loop.core.workflow.WorkflowLoader
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * op-01: `channel.comments` turns the comment channel on, `channel.approvers` lists the GitHub logins whose comments
 * count, the token's owner when absent; a bad value fails the load naming the setting, and preflight refuses the
 * channel under `sandbox: { kind: none }`.
 */
class CommentChannelConfigTest {
    private val folder: Path = createTempDirectory("loop-comment-channel").toRealPath()

    private fun check(
        channel: String,
        sandbox: String = "none",
    ): PreflightResult {
        val path =
            folder.resolve("WORKFLOW.md").also {
                it.writeText(
                    """
                    |---
                    |tracker:
                    |  kind: files
                    |sandbox:
                    |  kind: $sandbox
                    |workspace:
                    |  git: clone
                    |runner:
                    |  kind: command
                    |runners:
                    |  command:
                    |    command: ./agent.sh
                    |$channel
                    |---
                    |Work on {{ issue.identifier }}
                    """.trimMargin(),
                )
            }
        val preflight =
            Preflight(
                WorkflowLoader(
                    env = emptyMap(),
                    sandboxCheck =
                        SandboxCheck { kind ->
                            Result.success(kind == "seatbelt")
                        },
                ),
                path,
                TemplateEngine(),
                { null },
                SandboxPreflight("Mac OS X") { true },
            ) { null }
        return runBlocking { preflight.check() }
    }

    @Test
    fun `the comment channel is off by default, and approvers default to the token's owner`() {
        val result = check("channel: { kind: terminal }")

        assertIs<PreflightResult.Ok>(result, result.toString())
        assertFalse(result.workflow.config.channel.comments)
        assertNull(result.workflow.config.channel.approvers)
    }

    @Test
    fun `channel comments and approvers are read, logins kept once whatever their case`() {
        val result = check("channel: { kind: terminal, comments: true, approvers: [alice, Bob-2, ALICE] }", sandbox = "seatbelt")

        assertIs<PreflightResult.Ok>(result, result.toString())
        assertTrue(result.workflow.config.channel.comments)
        assertEquals(listOf("alice", "Bob-2"), result.workflow.config.channel.approvers)
    }

    @Test
    fun `op-03 channel reader names the reader's model, a small model by default`() {
        val absent = check("channel: { kind: terminal, comments: true }", sandbox = "seatbelt")
        val named = check("channel: { kind: terminal, comments: true, reader: \" gpt-5.4-mini \" }", sandbox = "seatbelt")

        assertIs<PreflightResult.Ok>(absent, absent.toString())
        assertEquals(ChannelConfig.DEFAULT_READER, absent.workflow.config.channel.reader)
        assertIs<PreflightResult.Ok>(named, named.toString())
        assertEquals("gpt-5.4-mini", named.workflow.config.channel.reader)
    }

    @Test
    fun `op-03 a reader that is not one word fails the load naming the setting`() {
        for (value in listOf("reader: \"\"", "reader: \"claude haiku\"")) {
            val result = check("channel: { kind: terminal, $value }", sandbox = "seatbelt")

            assertIs<PreflightResult.Failed>(result, value)
            assertEquals("invalid_config", result.code, value)
            assertTrue(result.message.startsWith("channel.reader must name the reader's model in one word"), result.message)
        }
    }

    @Test
    fun `a bad approvers value fails the load with a sentence naming the setting`() {
        val cases =
            mapOf(
                "approvers: alice" to "channel.approvers must be a list of GitHub logins",
                "approvers: []" to "channel.approvers is empty, list at least one GitHub login, or leave it out for the token's owner",
                "approvers: [\"not a login\"]" to "channel.approvers holds \"not a login\", which is not a GitHub login",
                "approvers: [alice--bob]" to "channel.approvers holds \"alice--bob\", which is not a GitHub login",
                "approvers: [{ name: alice }]" to "channel.approvers must be a list of GitHub logins",
            )
        for ((value, message) in cases) {
            val result = check("channel: { kind: terminal, $value }", sandbox = "seatbelt")

            assertIs<PreflightResult.Failed>(result, value)
            assertEquals("invalid_config", result.code, value)
            assertEquals(message, result.message, value)
        }
    }

    @Test
    fun `preflight refuses the comment channel under sandbox kind none, with invalid_config naming the reason`() {
        val result = check("channel: { kind: terminal, comments: true }")

        assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", result.code)
        assertEquals(
            "channel.comments is on and sandbox.kind is none: an agent outside a sandbox holds the operator's credentials and " +
                "could post a comment as them, so the comment channel needs sandbox: { kind: seatbelt }",
            result.message,
        )
        // Off, the same workflow is accepted unsandboxed.
        assertIs<PreflightResult.Ok>(check("channel: { kind: terminal, comments: false }"))
    }

    @Test
    fun `op-11 channel kind defaults to terminal when left out`() {
        val result = check("channel: { comments: true, approvers: [alice] }", sandbox = "seatbelt")

        assertIs<PreflightResult.Ok>(result, result.toString())
        assertEquals(ChannelConfig.TERMINAL, result.workflow.config.channel.kind)
        assertTrue(result.workflow.config.channel.comments)
        assertEquals(listOf("alice"), result.workflow.config.channel.approvers)
    }

    @Test
    fun `op-11 an unknown key under channel fails the load with invalid_config naming it`() {
        val result = check("channel: { kind: terminal, comments: true, approver: [alice] }", sandbox = "seatbelt")

        assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", result.code)
        assertEquals("channel.approver is not a setting of channel, use one of kind, comments, approvers, reader", result.message)
    }
}
