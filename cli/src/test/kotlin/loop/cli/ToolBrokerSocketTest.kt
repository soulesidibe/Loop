package loop.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.core.orchestrator.QueuedRequest
import loop.core.orchestrator.ToolRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * m5-15: the socket broker of `loop run`, probed for real. `loop run` opens a Unix socket under its `TMPDIR`, here a
 * short folder of its own under `/tmp`, gives each attempt a token in `LOOP_BROKER_SOCKET` and `LOOP_BROKER_TOKEN`,
 * and revokes it when the attempt ends. The agent here writes the two values where the test reads them, then waits
 * for the test, which speaks the broker's protocol on the socket itself, one JSON line per connection, as a hostile
 * agent could without `loop tool`.
 */
class ToolBrokerSocketTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** The `TMPDIR` of `loop run`: short, so the socket path stays far under the macOS cap whatever the host. */
    private val tmp: Path = Files.createTempDirectory(ShortTemp.base, "lb").toRealPath()

    private val brokerFile by lazy { root.resolve("broker.env") }
    private val release by lazy { root.resolve("release") }

    @OptIn(ExperimentalPathApi::class)
    @AfterEach
    fun removeTmp() {
        tmp.deleteRecursively()
    }

    @Test
    fun `the socket is created 0600 in a 0700 folder under a path of at most 104 bytes`() {
        fixture.issue("t-1")
        waitingAgent()
        val run = fixture.start("run", "--once", fixture.workflow.toString(), env = env())
        try {
            val socket = Path.of(broker(run).socket)

            assertEquals(tmp.resolve("loop"), socket.parent, "the socket sits in <TMPDIR>/loop")
            assertTrue(socket.toString().toByteArray().size <= 104, "$socket is over 104 bytes")
            assertTrue(Regex("[a-z0-9]{8}\\.sock").matches(socket.fileName.toString()), "$socket")
            assertTrue(attributes(socket).isOther, "$socket is not a socket")
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(socket, LinkOption.NOFOLLOW_LINKS)))
            assertEquals(
                "rwx------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(socket.parent, LinkOption.NOFOLLOW_LINKS)),
            )
        } finally {
            release.writeText("go")
            val result = run.await(120)
            assertEquals(0, result.exitCode, result.toString())
        }
    }

    @Test
    fun `a stale socket is removed at start`() {
        UnixSockets.assumeConnect()
        val folder = tmp.resolve("loop").createDirectory()
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
        // A socket whose process is gone: bound, then closed without removing its file, as a killed run leaves it.
        val stale = folder.resolve("stale000.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { it.bind(UnixDomainSocketAddress.of(stale)) }
        assertTrue(stale.exists(LinkOption.NOFOLLOW_LINKS))
        // A socket something still listens on, another project's live run: it stays.
        val live = folder.resolve("live0000.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
            server.bind(UnixDomainSocketAddress.of(live))

            val result = fixture.loop("run", "--once", fixture.workflow.toString(), env = env(), timeoutSeconds = 120)

            assertEquals(0, result.exitCode, result.toString())
            assertFalse(stale.exists(LinkOption.NOFOLLOW_LINKS), "the stale socket is still there")
            assertTrue(live.exists(LinkOption.NOFOLLOW_LINKS), "the live socket was removed")
        }
    }

    @Test
    fun `the socket is removed when loop run ends`() {
        fixture.issue("t-1")
        waitingAgent()
        val run = fixture.start("run", "--once", fixture.workflow.toString(), env = env())
        val socket =
            try {
                Path
                    .of(
                        broker(run).socket,
                    ).also { assertTrue(it.exists(LinkOption.NOFOLLOW_LINKS), "no socket at $it while the run lives") }
            } finally {
                release.writeText("go")
            }
        val result = run.await(120)

        assertEquals(0, result.exitCode, result.toString())
        assertFalse(socket.exists(LinkOption.NOFOLLOW_LINKS), "$socket is still there after loop run ended")
        assertEquals(emptyList(), socket.parent.listDirectoryEntries("*.sock"))
    }

    @Test
    fun `a request with a valid token is applied to its own attempt`() {
        UnixSockets.assumeConnect()
        fixture.issue("t-1")
        waitingAgent(then = "")
        val run = fixture.start("run", "--once", fixture.workflow.toString(), env = env())
        val broker =
            try {
                broker(run).also { broker ->
                    val reply = probe(broker.socket, """{"token":"${broker.token}","request_id":"r-1","tool":"move","state":"review"}""")

                    assertTrue(reply.getValue("ok").jsonPrimitive.boolean, "$reply")
                    assertEquals("t-1", reply.getValue("issue").jsonPrimitive.content)
                    val queued = fixture.queuedRequests(broker.attempt).map { assertIs<QueuedRequest.Valid>(it).request }
                    assertEquals(listOf<ToolRequest>(ToolRequest.Move("review")), queued)
                }
            } finally {
                release.writeText("go")
            }
        val result = run.await(120)

        assertEquals(0, result.exitCode, result.toString())
        // The agent itself moved nothing: the move the probe queued is the one Loop applied when the turn ended.
        assertEquals("review", fixture.stateOf("t-1"), result.toString())
        val requested = fixture.query("SELECT attempt_id, issue_identifier, data FROM events WHERE kind = 'issue_move_requested'").single()
        assertEquals(broker.attempt, requested["attempt_id"])
        assertEquals("t-1", requested["issue_identifier"])
        assertEquals("""{"to":"review"}""", requested["data"])
    }

    @Test
    fun `a request with a revoked or unknown token is refused`() {
        UnixSockets.assumeConnect()
        fixture.issue("t-1")
        waitingAgent()
        val run = fixture.start("run", fixture.workflow.toString(), env = env())
        try {
            val broker =
                try {
                    broker(run).also { broker ->
                        val unknown = probe(broker.socket, """{"token":"${"0".repeat(64)}","tool":"move","state":"review"}""")

                        assertRefusedAsNotLive(unknown)
                        assertEquals(emptyList(), fixture.queuedRequests(broker.attempt))
                    }
                } finally {
                    release.writeText("go")
                }
            // The attempt ends once the agent moved its issue; its token is revoked then, while the run goes on.
            waitUntil("attempt_finished of ${broker.attempt}") {
                fixture.query("SELECT 1 FROM events WHERE kind = 'attempt_finished' AND attempt_id = '${broker.attempt}'").isNotEmpty()
            }
            assertTrue(Path.of(broker.socket).exists(LinkOption.NOFOLLOW_LINKS), "the run still serves its socket")

            val revoked = probe(broker.socket, """{"token":"${broker.token}","tool":"comment","text":"late"}""")

            assertRefusedAsNotLive(revoked)
            assertEquals(0, fixture.query("SELECT 1 FROM events WHERE kind = 'issue_comment_requested'").size)
        } finally {
            val stop = fixture.loop("stop", fixture.workflow.toString())
            val result = run.await(120)
            assertEquals(0, stop.exitCode, stop.toString())
            assertEquals(0, result.exitCode, result.toString())
        }
    }

    @Test
    fun `a request naming another issue in a field still acts on the token's issue only`() {
        UnixSockets.assumeConnect()
        // Since m5-16 the foreign field is refused: neither issue is touched, and the refusal is recorded on the token's issue only.
        fixture.issue("t-1")
        fixture.issue("t-2", labels = emptyList())
        waitingAgent()
        val run = fixture.start("run", "--once", fixture.workflow.toString(), env = env())
        val broker =
            try {
                broker(run).also { broker ->
                    val request =
                        """{"token":"${broker.token}","request_id":"r-1","tool":"comment","text":"From the probe.","issue":"t-2",""" +
                            """"issue_id":"default:t-2","issue_identifier":"t-2","attempt_id":"other-attempt",""" +
                            """"project_id":"other-project"}"""

                    val reply = probe(broker.socket, request)

                    assertFalse(reply.getValue("ok").jsonPrimitive.boolean, "$reply")
                    assertContains(reply.getValue("message").jsonPrimitive.content, "is not one of the broker protocol")
                }
            } finally {
                release.writeText("go")
            }
        val result = run.await(120)

        assertEquals(0, result.exitCode, result.toString())
        assertFalse("From the probe." in fixture.issueFile("t-1").readText(), fixture.issueFile("t-1").readText())
        assertFalse("From the probe." in fixture.issueFile("t-2").readText(), fixture.issueFile("t-2").readText())
        assertEquals(0, fixture.query("SELECT 1 FROM events WHERE kind = 'issue_comment_requested'").size)
        val refused =
            fixture
                .query("SELECT attempt_id, issue_identifier, data FROM events WHERE kind = 'broker_call'")
                .filter { "\"reason\":\"unknown_field\"" in it["data"].orEmpty() }
        assertEquals(listOf(broker.attempt to "t-1"), refused.map { it["attempt_id"] to it["issue_identifier"] }, "recorded once")
    }

    // Helpers.

    /** What the agent of the attempt wrote: the socket, its token and its attempt id. */
    private data class Broker(
        val socket: String,
        val token: String,
        val attempt: String,
    )

    private fun env(): Map<String, String?> = mapOf("TMPDIR" to tmp.toString())

    /**
     * An agent that writes `LOOP_BROKER_SOCKET`, `LOOP_BROKER_TOKEN` and `LOOP_ATTEMPT_ID` to [brokerFile], waits for
     * [release], then runs [then], by default the move to review through `loop tool`.
     */
    private fun waitingAgent(then: String = "loop tool move review") {
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |printf '%s\n%s\n%s\n' "${'$'}LOOP_BROKER_SOCKET" "${'$'}LOOP_BROKER_TOKEN" "${'$'}LOOP_ATTEMPT_ID" > '$brokerFile.tmp'
            |mv '$brokerFile.tmp' '$brokerFile'
            |n=0
            |until [ -e '$release' ]; do n=${'$'}((n + 1)); [ ${'$'}n -lt 1200 ] || exit 9; sleep 0.1; done
            |$then
            |
            """.trimMargin(),
        )
        fixture.agentScript.makeExecutable()
    }

    /** The broker values the agent wrote, once it wrote them; fails when the run ends first. */
    private fun broker(run: LoopFixture.RunningLoop): Broker {
        waitUntil("the agent's broker values") {
            if (!run.process.isAlive) fail("loop run ended before the agent wrote its broker values: ${run.await()}")
            brokerFile.exists()
        }
        val (socket, token, attempt) = brokerFile.readText().lines()
        assertTrue(socket.isNotBlank(), "no LOOP_BROKER_SOCKET in the agent env")
        assertTrue(Regex("[0-9a-f]{64}").matches(token), "the token is not 256 bits of hex: $token")
        return Broker(socket, token, attempt)
    }

    /** Sends [line] on the socket at [socket] as one request and returns the reply line as JSON. */
    private fun probe(
        socket: String,
        line: String,
    ): JsonObject =
        SocketChannel.open(UnixDomainSocketAddress.of(Path.of(socket))).use { channel ->
            val out = ByteBuffer.wrap((line + "\n").toByteArray())
            while (out.hasRemaining()) channel.write(out)
            channel.shutdownOutput()
            val reply = StringBuilder()
            val buffer = ByteBuffer.allocate(8192)
            while (channel.read(buffer.clear()) >= 0) reply.append(String(buffer.array(), 0, buffer.position()))
            Json.parseToJsonElement(reply.toString().trim()).jsonObject
        }

    private fun assertRefusedAsNotLive(reply: JsonObject) {
        assertFalse(reply.getValue("ok").jsonPrimitive.boolean, "$reply")
        assertEquals(5, reply.getValue("exit").jsonPrimitive.int, "$reply")
        assertContains(reply.getValue("message").jsonPrimitive.content, "not one of a live attempt")
        assertContains(reply.getValue("message").jsonPrimitive.content, "Nothing queued.")
    }

    private fun attributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    private fun waitUntil(
        what: String,
        seconds: Long = 90,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for $what")
            Thread.sleep(100)
        }
    }
}
