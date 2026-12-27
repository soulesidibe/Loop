package loop.core.broker

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.AttemptId
import loop.api.DenyClass
import loop.api.DenyEntry
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import loop.api.SessionId
import loop.api.TurnId
import loop.core.approvals.ApprovalRequests
import loop.core.approvals.DeniedAction
import loop.core.orchestrator.QueuedRequest
import loop.core.orchestrator.REQUESTS_DIR
import loop.core.orchestrator.TOOL_OUTPUTS_DIR
import loop.core.orchestrator.ToolRequest
import loop.core.orchestrator.ToolRequestQueue
import org.junit.jupiter.api.io.TempDir
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * m5-15: the server side of the queued tools, without a socket. A request is checked again here, since an agent can
 * reach the socket without `loop tool`, and only the token says which attempt and issue it acts on.
 */
class ToolBrokerTest {
    @TempDir
    lateinit var dir: Path

    private val all = mutableListOf<RecordedEvent>()

    /** The events of the tools, without the `broker_call` of each call (m5-16). */
    private val recorded: List<RecordedEvent> get() = all.filter { it.kind != "broker_call" }

    private val sink =
        object : EventSink {
            override suspend fun record(event: RecordedEvent): Result<Unit> {
                all += event
                return Result.success(Unit)
            }
        }

    private val clock =
        object : Clock {
            override fun now(): Instant = Instant.parse("2026-12-01T10:00:00Z")
        }

    private val tokens = AttemptTokens()

    /** The turn `loop run` runs now, as the grant reads it; null before the attempt's first turn started. */
    private var activeTurn: TurnIds? = null

    private fun grant(): String {
        val attemptDir = dir.resolve("attempt").also { it.resolve(REQUESTS_DIR).createDirectories() }
        return tokens.grant(
            AttemptGrant(
                projectId = ProjectId("project-1"),
                runId = RunId("run-1"),
                attemptId = AttemptId("attempt-1"),
                issueId = "default:t-1",
                issueIdentifier = "t-1",
                attemptDir = attemptDir,
                definedStates = listOf("todo", "review", "needs_info"),
                runner = "claude-code",
                deny = listOf(DenyEntry("push_base", DenyClass.Violation, listOf("git push"))),
                activeTurn = { activeTurn },
            ),
        )
    }

    private fun turnIds(
        thread: String,
        turn: String,
    ) = TurnIds(SessionId("$thread-$turn"), TurnId(turn))

    private fun RecordedEvent.ids(): Pair<String?, String?> = sessionId?.value to turnId?.value

    /** What the approvals' deny list check was given, the action as the broker passed it on. */
    private val checked = mutableListOf<String>()

    /** The approvals on the events the sink recorded, an entry matched when its command prefix starts the action. */
    private fun approvals(
        history: suspend (ProjectId) -> Result<List<RecordedEvent>> = { project -> Result.success(all.filter { it.projectId == project }) },
        denied: DeniedAction =
            DeniedAction { entries, action ->
                checked += action
                entries.firstOrNull { e -> e.commands.any { action.startsWith(it) } }?.id
            },
    ) = ApprovalRequests(history = history, sink = sink, clock = clock, denied = denied, newId = { "req1" })

    private fun approvalBroker(
        approvals: ApprovalRequests = approvals(),
        redactor: Redactor = Redactor.NONE,
    ) = ToolBroker({ tokens.of(it) }, sink, redactor, clock, approvals = approvals)

    private fun BrokerReply.answerField(key: String): String? =
        answer?.let {
            Json
                .parseToJsonElement(it)
                .jsonObject[key]
                ?.jsonPrimitive
                ?.content
        }

    private fun broker(redactor: Redactor = Redactor.NONE) = ToolBroker({ tokens.of(it) }, sink, redactor, clock)

    private var ids = 0

    /** Handles [request] with a request id of its own, as `loop tool` sends it since m5-16. */
    private suspend fun ToolBroker.send(request: BrokerRequest): BrokerReply = handle(request.copy(requestId = "r-${++ids}"))

    private fun queued(): List<ToolRequest> =
        ToolRequestQueue(dir.resolve("attempt")).pending().map { assertIs<QueuedRequest.Valid>(it).request }

    @Test
    fun `a move of a defined state is queued and recorded with the token's attempt and issue`() =
        runTest {
            val token = grant()

            val reply = broker().send(BrokerRequest(token, BrokerTools.MOVE, state = "review", sessionId = "s-1", turnId = "t_1"))

            assertEquals(BrokerReply(ok = true, issue = "t-1"), reply)
            assertEquals(listOf<ToolRequest>(ToolRequest.Move("review")), queued())
            val event = recorded.single()
            assertEquals("issue_move_requested", event.kind)
            assertEquals(AttemptId("attempt-1"), event.attemptId)
            assertEquals("default:t-1", event.issueId)
            assertEquals("s-1", event.sessionId?.value)
            assertEquals("t_1", event.turnId?.value)
        }

    @Test
    fun `a call is recorded with the turn that runs, not with the ids its process got when it started`() =
        runTest {
            val token = grant()
            val broker = broker()

            // The tool process of a session that lives across turns keeps the ids of the turn that spawned it.
            suspend fun comment(text: String) =
                broker.send(BrokerRequest(token, BrokerTools.COMMENT, text = text, sessionId = "th1-t1", turnId = "t1"))

            activeTurn = turnIds("th1", "t1")
            comment("in turn 1")
            activeTurn = turnIds("th1", "t2")
            comment("in turn 2")
            broker.send(BrokerRequest(token, BrokerTools.MOVE, state = "todo", sessionId = "th1-t1", turnId = "t1"))
            // A rotation: a new thread, whose turn count starts again.
            activeTurn = turnIds("th2", "t3")
            comment("after the rotation")

            assertEquals(listOf("th1-t1" to "t1", "th1-t2" to "t2", "th2-t3" to "t3"), recorded.map { it.ids() })
            assertEquals(
                listOf("th1-t1" to "t1", "th1-t2" to "t2", "th1-t2" to "t2", "th2-t3" to "t3"),
                all.filter { it.kind == "broker_call" }.map { it.ids() },
                "a refused call is recorded with its turn too",
            )
        }

    @Test
    fun `a call that ends after its turn did is recorded with the turn it came in`() =
        runTest {
            val token = grant()
            activeTurn = turnIds("th1", "t1")
            val approvals =
                approvals(
                    history = { project ->
                        activeTurn = turnIds("th1", "t2")
                        Result.success(all.filter { it.projectId == project })
                    },
                )

            approvalBroker(approvals)
                .send(BrokerRequest(token, BrokerTools.REQUEST_APPROVAL, action = "registry.npmjs.org", reason = "npm"))

            assertEquals(turnIds("th1", "t2"), activeTurn, "the turn changed while the call ran")
            assertEquals("th1-t1" to "t1", all.single { it.kind == "broker_call" }.ids())
        }

    @Test
    fun `a state the tracker does not define is refused with exit 2 and nothing is queued`() =
        runTest {
            val reply = broker().send(BrokerRequest(grant(), BrokerTools.MOVE, state = "done"))

            assertEquals(false, reply.ok)
            assertEquals(2, reply.exit)
            assertEquals(
                "\"done\" is not a state of the issue's tracker. Valid states: todo, review, needs_info. Nothing queued.",
                reply.message,
            )
            assertEquals(emptyList(), queued())
            assertEquals(emptyList(), recorded)
        }

    @Test
    fun `a comment is redacted with the run's redactor and its length recorded, and an empty one is refused`() =
        runTest {
            val token = grant()
            val redactor = Redactor { it.replace("s3cret", "[REDACTED]") }

            val reply = broker(redactor).send(BrokerRequest(token, BrokerTools.COMMENT, text = "  key s3cret  "))
            val empty = broker(redactor).send(BrokerRequest(token, BrokerTools.COMMENT, text = " \n "))

            assertEquals(BrokerReply(ok = true, issue = "t-1", chars = "key [REDACTED]".length), reply)
            assertEquals(listOf<ToolRequest>(ToolRequest.Comment("key [REDACTED]")), queued())
            assertEquals(mapOf("chars" to "14"), recorded.single().data)
            assertEquals(2, empty.exit)
        }

    @Test
    fun `an invalid result is refused, and a valid one is queued with its status`() =
        runTest {
            val token = grant()

            val invalid = broker().send(BrokerRequest(token, BrokerTools.SUBMIT_RESULT, result = """{"status":"blocked"}"""))
            val valid =
                broker().send(
                    BrokerRequest(
                        token,
                        BrokerTools.SUBMIT_RESULT,
                        result = """{"status":"needs_info","summary":"Blocked on the format.","question":"Which export format?"}""",
                    ),
                )

            assertEquals(2, invalid.exit, "$invalid")
            assertTrue(invalid.message.orEmpty().startsWith("the result is invalid: "), "$invalid")
            assertEquals(BrokerReply(ok = true, issue = "t-1", status = "needs_info"), valid)
            assertIs<ToolRequest.Result>(queued().single())
        }

    @Test
    fun `an unknown token, a tool the broker does not serve and a line that is not a request are refused`() =
        runTest {
            val token = grant()

            val unknown = broker().send(BrokerRequest("f".repeat(64), BrokerTools.MOVE, state = "review"))
            val tool = broker().send(BrokerRequest(token, "deploy"))
            val missing = broker().send(BrokerRequest(token, BrokerTools.MOVE))
            val line = decodeReply(broker().answer("not json"))

            assertEquals(5, unknown.exit)
            assertEquals(2, tool.exit)
            assertEquals(
                "the broker serves no tool \"deploy\", only move, comment, submit_result, ask, file_followup, " +
                    "request_resource, release_resource, tool_output, request_approval, run_ui_tests. Nothing queued.",
                tool.message,
            )
            assertEquals("state is required, a string. Nothing queued.", missing.message)
            assertEquals(BrokerReply.refused("the request is not a broker request. Nothing queued.", 2), line)
            assertEquals(emptyList(), queued())
            assertEquals(emptyList(), recorded)
        }

    @Test
    fun `an expected issue is a precondition only, refused when the token is of another issue and never acted on`() =
        runTest {
            val token = grant()

            val other =
                broker().send(
                    BrokerRequest(
                        token,
                        BrokerTools.MOVE,
                        state = "review",
                        expectIssueIds = listOf("default:t-3", "t-3"),
                        expectIssue = "t-3",
                    ),
                )
            val own =
                broker().send(
                    BrokerRequest(token, BrokerTools.MOVE, state = "review", expectIssueIds = listOf("default:t-1"), expectIssue = "t-1"),
                )

            assertEquals(BrokerReply.refused("attempt attempt- belongs to issue t-1, not t-3. Nothing queued.", 5), other)
            assertEquals(BrokerReply(ok = true, issue = "t-1"), own)
            assertEquals(listOf<ToolRequest>(ToolRequest.Move("review")), queued())
            assertEquals("default:t-1", recorded.single().issueId)
        }

    @Test
    fun `a revoked token is refused, and a second grant replaces the first token`() =
        runTest {
            val first = grant()
            val second = grant()

            assertNull(tokens.of(first))
            assertEquals("t-1", tokens.of(second)?.issueIdentifier)
            tokens.revoke(AttemptId("attempt-1"))

            assertEquals(5, broker().send(BrokerRequest(second, BrokerTools.COMMENT, text = "late")).exit)
            assertEquals(emptyList(), queued())
        }

    @Test
    fun `a request on its way when the attempt ends is refused, never queued after the last drain`() =
        runTest {
            val token = grant()
            // The grant as a request read it just before the revoke: the token check passed, the queue write had not run.
            val seen = tokens.of(token)
            val broker = ToolBroker({ seen }, sink, Redactor.NONE, clock)
            assertEquals(true, broker.send(BrokerRequest(token, BrokerTools.COMMENT, text = "first")).ok)

            tokens.revoke(AttemptId("attempt-1"))
            broker.forget(AttemptId("attempt-1"))
            val late = broker.send(BrokerRequest(token, BrokerTools.COMMENT, text = "late"))

            assertEquals(false, late.ok)
            assertEquals(5, late.exit)
            assertEquals(listOf<ToolRequest>(ToolRequest.Comment("first")), queued())
        }

    @Test
    fun `a transient queue failure is not kept for its request id, so a retry with that id queues`() =
        runTest {
            val token = grant()
            val requests = dir.resolve("attempt").resolve(REQUESTS_DIR)
            // A queue that cannot take a file for now: its folder is a file.
            requests.toFile().deleteRecursively()
            requests.toFile().writeText("")
            val broker = broker()
            val request = BrokerRequest(token, BrokerTools.COMMENT, text = "retried", requestId = "same-id")

            val failed = broker.handle(request)
            requests.toFile().delete()
            requests.createDirectories()
            val retried = broker.handle(request)

            assertEquals(false, failed.ok, "$failed")
            assertEquals(1, failed.exit)
            assertEquals(BrokerReply(ok = true, issue = "t-1", chars = 7), retried)
            assertEquals(listOf<ToolRequest>(ToolRequest.Comment("retried")), queued())
        }

    @Test
    fun `refusals and replays are recorded once per reason in a window, accepted calls every time`() =
        runTest {
            val token = grant()
            val broker = broker()

            repeat(5) { broker.send(BrokerRequest(token, BrokerTools.MOVE, state = "todo")) }
            repeat(3) { broker.handle(BrokerRequest(token, BrokerTools.COMMENT, text = "hi")) }
            val accepted = BrokerRequest(token, BrokerTools.COMMENT, text = "once", requestId = "kept")
            repeat(4) { broker.handle(accepted) }
            broker.send(BrokerRequest(token, BrokerTools.COMMENT, text = "twice"))

            val calls = all.filter { it.kind == "broker_call" }.map { "${it.data["outcome"]} ${it.data["reason"].orEmpty()}".trim() }
            assertEquals(listOf("refused illegal_move", "refused invalid_request_id", "accepted", "replayed", "accepted"), calls)
        }

    @Test
    fun `the action of request_approval is redacted before the approvals see it or record it`() =
        runTest {
            val token = grant()
            val broker = approvalBroker(redactor = Redactor { it.replace("s3cret", "[REDACTED]") })

            val reply =
                broker.send(
                    BrokerRequest(
                        token,
                        BrokerTools.REQUEST_APPROVAL,
                        action = "git push https://s3cret@github.com/o/r",
                        reason = "ship it",
                    ),
                )

            assertEquals("deny_list", reply.answerField("error"), reply.toString())
            assertEquals(listOf("git push https://[REDACTED]@github.com/o/r"), checked)
            val denial = recorded.single { it.kind == "policy_denied" }
            assertEquals("git push https://[REDACTED]@github.com/o/r", denial.data["command"])
            assertTrue(all.none { event -> event.data.values.any { "s3cret" in it } }, all.toString())
        }

    @Test
    fun `request_approval records through the attempt's gate, so a request whose attempt ends on its way answers ended`() =
        runTest {
            val token = grant()
            lateinit var broker: ToolBroker
            // The attempt ends while the request is checked, after the broker found its ledger.
            val ending =
                approvals(
                    denied =
                        DeniedAction { _, _ ->
                            broker.forget(AttemptId("attempt-1"))
                            null
                        },
                )
            broker = approvalBroker(ending)

            val reply = broker.send(BrokerRequest(token, BrokerTools.REQUEST_APPROVAL, action = "registry.npmjs.org", reason = "npm"))

            assertEquals("ended", reply.answerField("error"), reply.toString())
            assertEquals(emptyList(), recorded)
        }

    @Test
    fun `an approval store failure is the broker's transient store error, not kept for its request id`() =
        runTest {
            val token = grant()
            var down = true
            val flaky =
                approvals(
                    history = { project ->
                        if (down) {
                            Result.failure(IllegalStateException("database is locked"))
                        } else {
                            Result.success(all.filter { it.projectId == project })
                        }
                    },
                )
            val broker = approvalBroker(flaky)
            val request =
                BrokerRequest(token, BrokerTools.REQUEST_APPROVAL, action = "registry.npmjs.org", reason = "npm", requestId = "same-id")

            val failed = broker.handle(request)
            down = false
            val retried = broker.handle(request)

            assertEquals(BrokerResources.STORE_ERROR, failed.answerField("error"), failed.toString())
            assertEquals("pending", retried.answerField("status"), retried.toString())
            assertEquals(1, recorded.count { it.kind == "approval_requested_mid_run" })
        }

    @Test
    fun `deny list requests record one policy_denied per entry in a window`() =
        runTest {
            val token = grant()
            val broker = approvalBroker()

            val replies =
                listOf("git push", "git push origin main", "git push --tags").map { action ->
                    broker.send(BrokerRequest(token, BrokerTools.REQUEST_APPROVAL, action = action, reason = "ship it"))
                }

            assertEquals(listOf("deny_list", "deny_list", "deny_list"), replies.map { it.answerField("error") })
            assertEquals(1, recorded.count { it.kind == "policy_denied" }, recorded.toString())
            assertTrue("Loop recorded it" in replies.first().answerField("message").orEmpty())
            assertTrue(replies.drop(1).none { "recorded" in it.answerField("message").orEmpty() })
        }

    @Test
    fun `a queue that holds too much refuses the next request until it is drained, and the refusal is not kept for its id`() =
        runTest {
            val token = grant()
            val requests = dir.resolve("attempt").resolve(REQUESTS_DIR)
            val outputs = dir.resolve("attempt").resolve(TOOL_OUTPUTS_DIR).createDirectories()
            val broker = broker()
            val request = BrokerRequest(token, BrokerTools.COMMENT, text = "later", requestId = "same-id")

            // Over the bytes: one large full reply, sparse so the test writes nothing.
            val large = outputs.resolve("large.json")
            RandomAccessFile(large.toFile(), "rw").use { it.setLength(BrokerRules.MAX_QUEUED_BYTES + 1L) }
            val overBytes = broker.handle(request)
            Files.delete(large)
            // Over the files: as many small requests as an attempt may queue.
            val files = (1..BrokerRules.MAX_QUEUED_FILES).map { requests.resolve("%04d.json".format(it)).also { f -> f.writeText("{}") } }
            val overFiles = broker.send(BrokerRequest(token, BrokerTools.TOOL_OUTPUT, name = "read", text = "full"))
            files.forEach(Files::delete)
            val retried = broker.handle(request)

            listOf(overBytes, overFiles).forEach { reply ->
                assertEquals(false, reply.ok, "$reply")
                assertEquals(1, reply.exit)
                assertEquals(
                    "attempt attempt- already queued what Loop takes in one turn, ${BrokerRules.MAX_QUEUED_FILES} requests or " +
                        "${BrokerRules.MAX_QUEUED_BYTES shr 20} MiB: Loop applies them when this turn ends, call again then. " +
                        "Nothing queued.",
                    reply.message,
                )
            }
            assertEquals(BrokerReply(ok = true, issue = "t-1", chars = 5), retried)
            assertEquals(listOf<ToolRequest>(ToolRequest.Comment("later")), queued())
            assertEquals(listOf("queue_full"), all.filter { it.kind == "broker_call" }.mapNotNull { it.data["reason"] }.distinct())
        }
}
