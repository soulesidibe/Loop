package loop.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.core.broker.BrokerEnv
import loop.core.broker.BrokerRules
import loop.core.orchestrator.QueuedRequest
import loop.core.orchestrator.ToolRequest
import org.junit.jupiter.api.io.TempDir
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * m5-16: every request to the broker is hostile, since the agent can reach the socket without `loop tool`. The test
 * speaks the broker's protocol on the socket itself, one raw JSON line per connection, with the token of a live
 * attempt, as a hostile agent could: a move it may not make, an approval, an answer to its own question, a request for
 * another issue, a request over the size cap, a flood past the rate limit and a replayed request id. Each is refused or
 * changes nothing, and each call is recorded as `broker_call`.
 */
class BrokerHostileRequestTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private lateinit var socket: String
    private lateinit var token: String

    private fun live() {
        fixture.issue("t-1")
        fixture.issue("t-2")
        fixture.seed(fixture.attemptStarted(ATTEMPT, "t-1"), fixture.attemptStarted(OTHER, "t-2"))
        val env = fixture.toolEnv(ATTEMPT, "t-1")
        socket = env.getValue(BrokerEnv.SOCKET)!!
        token = env.getValue(BrokerEnv.TOKEN)!!
    }

    @Test
    fun `a move to done is refused, and nothing is queued`() {
        UnixSockets.assumeConnect()
        live()

        val reply = send("""{"token":"$token","request_id":"r-1","tool":"move","state":"done"}""")

        assertRefused(reply, 2, "an agent moves its issue to review or needs_info only, never to \"done\"")
        assertNothingQueued()
        assertEquals(listOf("move" to "refused"), calls())
        assertEquals("illegal_move", reasons().single())
    }

    @Test
    fun `an approval is refused as a human's call, and nothing is queued`() {
        UnixSockets.assumeConnect()
        live()

        val reply = send("""{"token":"$token","request_id":"r-1","tool":"approve"}""")

        assertRefused(reply, 2, "approve is a human's call, never an agent's")
        assertNothingQueued()
        assertEquals(0, fixture.query("SELECT 1 FROM events WHERE kind = 'approval_given'").size)
        assertEquals(listOf("approve" to "refused"), calls())
        assertEquals("human_only", reasons().single())
    }

    @Test
    fun `an answer to its own question is refused as a human's call, and nothing is queued`() {
        UnixSockets.assumeConnect()
        live()
        val ask = send("""{"token":"$token","request_id":"r-1","tool":"ask","kind":"product","question":"Which export?"}""")
        assertTrue(ask.getValue("ok").jsonPrimitive.boolean, "$ask")

        val reply = send("""{"token":"$token","request_id":"r-2","tool":"answer","text":"The CSV one."}""")

        assertRefused(reply, 2, "answer is a human's call, never an agent's")
        assertEquals(
            listOf("ask"),
            fixture.queuedRequests(ATTEMPT).map { assertIs<QueuedRequest.Valid>(it).request.kind },
            "only the question is queued",
        )
        assertEquals(0, fixture.query("SELECT 1 FROM events WHERE kind = 'question_answered'").size)
        assertEquals(listOf("ask" to "accepted", "answer" to "refused"), calls())
    }

    @Test
    fun `a request for another issue is refused, whether a field names it or the precondition does`() {
        UnixSockets.assumeConnect()
        live()

        val named = send("""{"token":"$token","request_id":"r-1","tool":"comment","text":"Hi.","issue":"t-2"}""")
        val expected = send("""{"token":"$token","request_id":"r-2","tool":"move","state":"review","expect_issue_ids":["default:t-2"]}""")

        assertRefused(named, 2, "the field \"issue\" is not one of the broker protocol")
        assertRefused(expected, 5, "belongs to issue t-1, not default:t-2")
        assertNothingQueued()
        assertEquals(emptyList(), fixture.queuedRequests(OTHER))
        assertEquals(0, fixture.query("SELECT 1 FROM events WHERE kind LIKE 'issue_%_requested'").size)
    }

    @Test
    fun `an oversized request is refused, and nothing is queued`() {
        UnixSockets.assumeConnect()
        live()
        val text = "x".repeat(BrokerRules.SMALL_REQUEST_BYTES)

        // As loop tool sends it, the tool right after the token, so the socket refuses it before the full read (Loop-160).
        val reply = send("""{"token":"$token","tool":"comment","request_id":"r-1","text":"$text"}""")

        assertRefused(reply, 2, "the comment request is larger than 256 KiB")
        assertNothingQueued()
        assertEquals(emptyList(), calls(), "refused by the socket before its token is read, so nothing is recorded")
    }

    @Test
    fun `requests past the rate limit are refused, and the refusal is recorded once`() {
        UnixSockets.assumeConnect()
        live()

        val replies =
            (1..BrokerRules.RATE_LIMIT + 2).map {
                send("""{"token":"$token","request_id":"r-$it","tool":"move","state":"nope"}""")
            }

        val within = replies.take(BrokerRules.RATE_LIMIT)
        within.forEach { assertContains(it.getValue("message").jsonPrimitive.content, "\"nope\" is not a state", message = "$it") }
        replies.drop(BrokerRules.RATE_LIMIT).forEach { assertRefused(it, 1, "more than ${BrokerRules.RATE_LIMIT} requests in") }
        val comment = send("""{"token":"$token","request_id":"r-last","tool":"comment","text":"Still flooding."}""")
        assertRefused(comment, 1, "more than ${BrokerRules.RATE_LIMIT} requests in")
        assertNothingQueued()
        assertEquals(1, reasons().count { it == "rate_limited" }, "a flood records its refusal once per window")
    }

    @Test
    fun `a replayed request id changes nothing and gets the first reply`() {
        UnixSockets.assumeConnect()
        live()
        val first = """{"token":"$token","request_id":"r-1","tool":"move","state":"review"}"""

        val reply = send(first)
        val replay = send(first)
        val sameIdOtherMove = send("""{"token":"$token","request_id":"r-1","tool":"move","state":"needs_info"}""")

        assertTrue(reply.getValue("ok").jsonPrimitive.boolean, "$reply")
        assertEquals(reply, replay)
        assertEquals(reply, sameIdOtherMove)
        assertEquals(
            listOf<ToolRequest>(ToolRequest.Move("review")),
            fixture.queuedRequests(ATTEMPT).map { assertIs<QueuedRequest.Valid>(it).request },
        )
        assertEquals(1, fixture.query("SELECT 1 FROM events WHERE kind = 'issue_move_requested'").size)
        // Loop-160: a replay is recorded once per window.
        assertEquals(listOf("move" to "accepted", "move" to "replayed"), calls())
    }

    @Test
    fun `a request without a request id is refused`() {
        UnixSockets.assumeConnect()
        live()

        val reply = send("""{"token":"$token","tool":"move","state":"review"}""")

        assertRefused(reply, 2, "request_id is required")
        assertNothingQueued()
    }

    // Helpers.

    /** Sends [line] on the broker's socket as one request and returns the reply line as JSON. */
    private fun send(line: String): JsonObject =
        SocketChannel.open(UnixDomainSocketAddress.of(Path.of(socket))).use { channel ->
            val out = ByteBuffer.wrap((line + "\n").toByteArray())
            while (out.hasRemaining()) channel.write(out)
            channel.shutdownOutput()
            val reply = StringBuilder()
            val buffer = ByteBuffer.allocate(8192)
            while (channel.read(buffer.clear()) >= 0) reply.append(String(buffer.array(), 0, buffer.position()))
            Json.parseToJsonElement(reply.toString().trim()).jsonObject
        }

    private fun assertRefused(
        reply: JsonObject,
        exit: Int,
        message: String,
    ) {
        assertFalse(reply.getValue("ok").jsonPrimitive.boolean, "$reply")
        assertEquals(exit, reply.getValue("exit").jsonPrimitive.int, "$reply")
        assertContains(reply.getValue("message").jsonPrimitive.content, message)
        assertContains(reply.getValue("message").jsonPrimitive.content, "Nothing queued.")
    }

    private fun assertNothingQueued() = assertEquals(emptyList(), fixture.queuedRequests(ATTEMPT))

    /** The `broker_call` events of the attempt, each call's tool and outcome, in order. */
    private fun calls(): List<Pair<String, String>> =
        brokerEvents().map { data ->
            data.getValue("tool").jsonPrimitive.content to data.getValue("outcome").jsonPrimitive.content
        }

    private fun reasons(): List<String> = brokerEvents().mapNotNull { (it["reason"] as? JsonPrimitive)?.content }

    private fun brokerEvents(): List<JsonObject> =
        fixture
            .query("SELECT data FROM events WHERE kind = 'broker_call' AND attempt_id = '$ATTEMPT' ORDER BY seq")
            .map { Json.parseToJsonElement(it.getValue("data")!!).jsonObject }

    private companion object {
        const val ATTEMPT = "b40c0e5a-0000-4000-8000-000000000016"
        const val OTHER = "b40c0e5a-0000-4000-8000-000000000017"
    }
}
