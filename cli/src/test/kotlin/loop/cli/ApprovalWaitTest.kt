package loop.cli

import com.github.ajalt.clikt.core.ProgramResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.Redactor
import loop.core.broker.BrokerClient
import loop.core.broker.BrokerSocket
import loop.core.workflow.HooksConfig
import loop.mcp.ToolReply
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * m5-32: `loop tool` waits for a `request_approval` longer than for the other tools ([ApprovalTool.TIMEOUT]), since a
 * new request can answer late. A reply lost on the way says the request stands and a repeat call with the same action
 * only polls it, never that calling again may apply it twice. The broker is the fixture's, over a real socket; its
 * `ApprovalRequests` has no notice scope, so it tells the human before it answers, and a slow notice makes a late reply.
 */
class ApprovalWaitTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val lines = mutableListOf<String>()

    /** The `loop tool mcp` side of a call, in this JVM, with the env of a live attempt of `t-1`. */
    private fun tool(): Pair<AttemptTool, AttemptTool.Env> {
        fixture.issue("t-1")
        fixture.seed(fixture.attemptStarted(ATTEMPT, "t-1"))
        val env = fixture.toolEnv(ATTEMPT, "t-1").mapNotNull { (name, value) -> value?.let { name to it } }.toMap()
        val host = Host(env, launcherProperty = null, userHome = root.toString())
        val tool = AttemptTool("mcp", host, RedactorScope(Redactor.NONE)) { line -> lines += line }
        return tool to tool.env()
    }

    private fun requests() = fixture.query("SELECT data FROM events WHERE kind = 'approval_requested_mid_run'").map { it["data"].orEmpty() }

    private fun ToolReply.field(key: String): String? =
        Json
            .parseToJsonElement(text)
            .jsonObject[key]
            ?.jsonPrimitive
            ?.content

    @Test
    fun `m5-32 a new request whose notice is slow answers pending once the notice ended, within the wait`() {
        UnixSockets.assumeConnect()
        fixture.approvalNotice = { delay(2.seconds) }
        val (tool, env) = tool()

        val reply = runBlocking { tool.requestApproval(env, ACTION, REASON, timeout = 20.seconds) }

        assertFalse(reply.isError, reply.text)
        assertEquals("pending", reply.field("status"), reply.text)
        assertEquals(1, requests().size)
    }

    @Test
    fun `m5-32 a reply lost to a slow notice says the request stands, and a repeat call with the same action only polls it`() {
        UnixSockets.assumeConnect()
        fixture.approvalNotice = { delay(3.seconds) }
        val (tool, env) = tool()

        val lost = assertFailsWith<ProgramResult> { runBlocking { tool.requestApproval(env, ACTION, REASON, timeout = 500.milliseconds) } }

        assertEquals(AttemptTool.EXIT_FAILURE, lost.statusCode)
        val line = lines.single()
        assertContains(
            line,
            "A request loop run recorded stands, and calling request_approval again with the same action only polls it, " +
                "so it never asks twice.",
        )
        assertFalse("apply it twice" in line, line)
        assertFalse(AttemptTool.NOTHING_QUEUED in line, line)
        assertEquals(1, requests().size, "the request was recorded before the notice")

        fixture.approvalNotice = {}
        val polled = runBlocking { tool.requestApproval(env, ACTION, REASON) }

        assertFalse(polled.isError, polled.text)
        assertEquals("pending", polled.field("status"), polled.text)
        val id = polled.field("request") ?: error("no request id: ${polled.text}")
        assertContains(requests().single(), id)
    }

    @Test
    fun `m5-32 the approval wait covers the broker's wait and the default on_human_needed hook, under the serve limit`() {
        assertTrue(ApprovalTool.TIMEOUT >= BrokerClient.TIMEOUT + HooksConfig().timeoutMs.milliseconds, "${ApprovalTool.TIMEOUT}")
        assertTrue(ApprovalTool.TIMEOUT < BrokerSocket.SERVE_TIMEOUT, "${ApprovalTool.TIMEOUT}")
    }

    private companion object {
        const val ATTEMPT = "a-approval-wait"
        const val ACTION = "registry.npmjs.org"
        const val REASON = "npm install needs the registry"
    }
}
