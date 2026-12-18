package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.test
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import loop.api.AttemptId
import loop.api.LedgerAttempt
import loop.api.LedgerSetup
import loop.api.LedgerTokens
import loop.api.ParkReason
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.WaitReason
import loop.api.WaitingIssue
import loop.core.waiting.Wait
import loop.store.SqliteEventStore
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

/**
 * `loop operator mcp` (op-05): the operator's read only MCP server, end to end through the installed launcher on a
 * seeded store, like an MCP host on stdio.
 */
class OperatorMcpCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val project by lazy { ProjectId(fixture.projectId()) }

    private val initialize =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},""" +
            """"clientInfo":{"name":"claude-code","version":"2.1.0"}}}"""
    private val initialized = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""

    private fun call(
        id: Int,
        tool: String,
        arguments: String = "{}",
    ) = """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}"""

    /**
     * Runs `loop operator mcp` like an MCP host: the handshake, then [requests], each answered by its id from 2 on. Its
     * stdin stays open until every reply is read, then closes. Every stdout line must be JSON-RPC.
     */
    private fun session(
        vararg requests: String,
        env: Map<String, String?> = emptyMap(),
        args: List<String> = listOf("--workflow", fixture.workflow.toString()),
    ): Pair<Map<Int, JsonObject>, LoopResult> {
        val run = fixture.start("operator", "mcp", *args.toTypedArray(), cwd = root, env = env)
        val stdin = run.process.outputStream.bufferedWriter()
        (listOf(initialize, initialized) + requests).forEach { stdin.write(it + "\n") }
        stdin.flush()
        val ids = (2 until 2 + requests.size).map(Int::toString).toSet()
        val deadline = System.nanoTime() + 60_000_000_000L
        while (System.nanoTime() < deadline && run.process.isAlive) {
            if (messages(run.stdoutSoFar()).mapNotNull { it["id"]?.jsonPrimitive?.content }.containsAll(ids)) break
            Thread.sleep(50)
        }
        stdin.close()
        val result = run.await()
        val replies =
            messages(result.stdout)
                .filter { it["id"]?.jsonPrimitive?.content in ids }
                .associate { it.getValue("id").jsonPrimitive.int to it.getValue("result").jsonObject }
        return replies to result
    }

    private fun messages(stdout: String): List<JsonObject> =
        stdout.lines().filter { it.isNotBlank() }.map { line ->
            runCatching { Json.parseToJsonElement(line).jsonObject }.getOrElse { fail("not a JSON-RPC line on stdout: $line") }
        }

    private fun JsonObject.text(): String =
        getValue("content")
            .jsonArray
            .single()
            .jsonObject
            .getValue("text")
            .jsonPrimitive.content

    private fun JsonObject.answer(): JsonObject = Json.parseToJsonElement(text()).jsonObject

    private fun JsonObject.isError(): Boolean = this["isError"]?.jsonPrimitive?.boolean == true

    private fun JsonObject.issues(key: String): List<String> =
        getValue(key).jsonArray.map {
            it.jsonObject
                .getValue("issue")
                .jsonPrimitive.content
        }

    /**
     * The seeded store: t-1 with a finished attempt in the ledger, t-2 waiting for approval with its pull request, t-3
     * parked, and a pending approval request of t-4's running attempt.
     */
    private fun seed() {
        val now = Clock.System.now()
        fixture.writeWorkflow(extra = "budgets:\n  per_day_tokens: 5000\n  per_day_usd: 2.0")
        fixture.seed(
            fixture.attemptStarted(T1_ATTEMPT, "t-1"),
            fixture.attemptFinished(T1_ATTEMPT, "t-1"),
            fixture.attemptStarted(T4_ATTEMPT, "t-4"),
            fixture.approvalRequested("req-1", T4_ATTEMPT, "t-4"),
        )
        SqliteEventStore.open(fixture.loopHome, fixture.projectDir, Redactor.NONE).getOrThrow().use { store ->
            runBlocking {
                store
                    .startWaiting(
                        WaitingIssue(
                            projectId = project,
                            issueId = "t-2",
                            identifier = "t-2",
                            reason = WaitReason.Approval,
                            attemptId = AttemptId(T2_ATTEMPT),
                            runId = RunId(LoopFixture.RUN_ID),
                            since = now - 1.hours,
                            data = mapOf("pull_request" to "https://github.com/o/r/pull/7"),
                        ),
                    ).getOrThrow()
                store
                    .park(
                        ParkedIssue(
                            projectId = project,
                            issueId = "t-3",
                            identifier = "t-3",
                            reason = ParkReason.MaxAttempts,
                            state = "todo",
                            labels = setOf("ready-for-agent"),
                            parkedAt = now - 2.hours,
                            runId = RunId(LoopFixture.RUN_ID),
                        ),
                    ).getOrThrow()
                store
                    .recordAttempt(
                        LedgerAttempt(
                            projectId = project,
                            runId = RunId(LoopFixture.RUN_ID),
                            issueId = "t-1",
                            identifier = "t-1",
                            attemptId = AttemptId(T1_ATTEMPT),
                            setup = LedgerSetup("files", null, "command", null, "t".repeat(64), null),
                            startedAt = now - 2.hours,
                            finishedAt = now - 1.hours,
                            outcome = "succeeded",
                            reason = null,
                            turns = 1,
                            issueState = "review",
                            tokens = LedgerTokens(1000, 200, 0, 0),
                            costUsd = 0.5,
                            checks = null,
                            guards = null,
                            verdict = null,
                        ),
                    ).getOrThrow()
            }
        }
    }

    /** Every row of every table of the store, as text, to compare before and after a session. */
    private fun dump(): Map<String, List<Map<String, String?>>> =
        fixture
            .query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")
            .map { it.getValue("name")!! }
            .associateWith { table -> fixture.query("SELECT * FROM \"$table\"") }

    @Test
    fun `the four read tools answer from the seeded store, and the store is unchanged`() {
        seed()
        val before = dump()

        val (replies, run) =
            session(
                """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
                call(3, "status"),
                call(4, "waits"),
                call(5, "issue_timeline", """{"issue":"t-1"}"""),
                call(6, "spend_today"),
            )

        assertEquals(0, run.exitCode, run.toString())
        val tools =
            replies
                .getValue(2)
                .getValue("tools")
                .jsonArray
                .map { it.jsonObject }
        assertEquals(
            setOf("status", "waits", "issue_timeline", "spend_today"),
            tools.map { it.getValue("name").jsonPrimitive.content }.toSet(),
        )
        tools.forEach { tool ->
            val readOnly =
                tool
                    .getValue("annotations")
                    .jsonObject
                    .getValue("readOnlyHint")
                    .jsonPrimitive.boolean
            assertTrue(readOnly, tool.toString())
        }

        val status = replies.getValue(3).also { assertTrue(!it.isError(), it.toString()) }.answer()
        assertEquals(project.value, status.getValue("project").jsonPrimitive.content)
        assertEquals(listOf("t-2"), status.issues("waiting"))
        assertEquals(listOf("t-3"), status.issues("parked"))
        assertEquals(1, status.getValue("approval_requests").jsonPrimitive.int)
        // The approval wait of t-2 and the request of t-4.
        assertEquals(2, status.getValue("waiting_for_you").jsonPrimitive.int)

        val waits = replies.getValue(4).answer()
        val wait =
            waits
                .getValue("waits")
                .jsonArray
                .single()
                .jsonObject
        assertEquals("t-2", wait.getValue("issue").jsonPrimitive.content)
        assertEquals("approval", wait.getValue("reason").jsonPrimitive.content)
        assertEquals("https://github.com/o/r/pull/7", wait.getValue("pull_request").jsonPrimitive.content)
        assertTrue(wait.getValue("for_you").jsonPrimitive.boolean)
        val parked =
            waits
                .getValue("parked")
                .jsonArray
                .single()
                .jsonObject
        assertEquals("t-3", parked.getValue("issue").jsonPrimitive.content)
        assertEquals(ParkReason.MaxAttempts.wire, parked.getValue("reason").jsonPrimitive.content)
        val request =
            waits
                .getValue("approval_requests")
                .jsonArray
                .single()
                .jsonObject
        assertEquals("req-1", request.getValue("id").jsonPrimitive.content)
        assertEquals("t-4", request.getValue("issue").jsonPrimitive.content)

        val timeline = replies.getValue(5).answer()
        assertEquals("t-1", timeline.getValue("issue").jsonPrimitive.content)
        val attempt =
            timeline
                .getValue("attempts")
                .jsonArray
                .single()
                .jsonObject
        assertEquals(T1_ATTEMPT, attempt.getValue("attempt_id").jsonPrimitive.content)
        assertEquals(1, attempt.getValue("number").jsonPrimitive.int)

        val spend =
            replies
                .getValue(6)
                .answer()
                .getValue("project")
                .jsonObject
        assertEquals(1, spend.getValue("attempts").jsonPrimitive.int)
        assertEquals(1200L, spend.getValue("tokens").jsonPrimitive.long)
        assertEquals("0.5", spend.getValue("usd").jsonPrimitive.content)
        assertEquals(5000L, spend.getValue("budget_tokens").jsonPrimitive.long)
        assertEquals("2.0", spend.getValue("budget_usd").jsonPrimitive.content)

        assertEquals(before, dump(), "loop operator mcp wrote to the store")
    }

    @Test
    fun `op-17 --all serves every project under LOOP_HOME, summed or one by one, and the store is unchanged`() {
        // A project quiet for 30 days with a wait still open counts, with its wait; one with nothing waiting does not.
        OtherProject.seedStale(fixture)
        seed()
        OtherProject.seed(fixture)
        val before = dump()
        val ours = OtherProject.holdRunFile(fixture, project, LoopFixture.RUN_ID)
        val other = OtherProject.holdRunFile(fixture)
        val (replies, run) =
            try {
                session(
                    """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
                    call(3, "projects"),
                    call(4, "status"),
                    call(5, "spend_today"),
                    call(6, "waits", """{"project":"other"}"""),
                    call(7, "issue_timeline", """{"project":"other","issue":"o-1"}"""),
                    call(8, "status", """{"project":"nope"}"""),
                    call(9, "waits", """{"project":"stale"}"""),
                    call(10, "status", """{"project":"gone"}"""),
                    args = listOf("--all"),
                )
            } finally {
                other.release()
                ours.release()
            }

        assertEquals(0, run.exitCode, run.toString())
        assertEquals(
            setOf("projects", "status", "waits", "issue_timeline", "spend_today"),
            replies
                .getValue(2)
                .getValue("tools")
                .jsonArray
                .map {
                    it.jsonObject
                        .getValue("name")
                        .jsonPrimitive.content
                }.toSet(),
        )

        val projects =
            replies
                .getValue(3)
                .answer()
                .getValue("projects")
                .jsonArray
                .map { it.jsonObject }
        assertEquals(
            listOf(OtherProject.ID.value, OtherProject.STALE.value, project.value).sorted(),
            projects.map { it.getValue("project").jsonPrimitive.content },
        )

        // t-4 and o-1 run; t-2, the request of t-4, o-2 and s-2 wait for you.
        val status = replies.getValue(4).also { assertTrue(!it.isError(), it.toString()) }.answer()
        assertEquals(2, status.getValue("running").jsonPrimitive.int)
        assertEquals(4, status.getValue("waiting_for_you").jsonPrimitive.int)
        assertEquals(3, status.getValue("projects").jsonArray.size)

        // 50 cents in this project and 25 in the other, both counted by the machine.
        val spend = replies.getValue(5).answer()
        val byProject =
            spend.getValue("projects").jsonArray.associate {
                it.jsonObject
                    .getValue("project")
                    .jsonPrimitive.content to
                    it.jsonObject
                        .getValue("spend")
                        .jsonObject
                        .getValue("usd")
                        .jsonPrimitive.content
            }
        assertEquals(mapOf(project.value to "0.5", OtherProject.ID.value to "0.25", OtherProject.STALE.value to "0.0"), byProject)
        assertEquals(
            "0.75",
            spend
                .getValue("machine")
                .jsonObject
                .getValue("usd")
                .jsonPrimitive.content,
        )

        val waits = replies.getValue(6).also { assertTrue(!it.isError(), it.toString()) }.answer()
        assertEquals(listOf("default:o-2"), waits.issues("waits"))

        val timeline = replies.getValue(7).also { assertTrue(!it.isError(), it.toString()) }.answer()
        assertEquals(
            OtherProject.O1_ATTEMPT,
            timeline
                .getValue("attempts")
                .jsonArray
                .single()
                .jsonObject
                .getValue("attempt_id")
                .jsonPrimitive.content,
        )

        assertTrue(replies.getValue(8).isError(), replies.toString())
        val staleWaits = replies.getValue(9).also { assertTrue(!it.isError(), it.toString()) }.answer()
        assertEquals(listOf("default:s-2"), staleWaits.issues("waits"))
        assertTrue(replies.getValue(10).isError(), "a project with nothing waiting and no recent event is not counted")
        assertEquals(before, dump(), "loop operator mcp --all wrote to the store")
    }

    @Test
    fun `op-17 --all on a Loop home with no store starts with no project and creates nothing`() {
        val store = fixture.loopHome.resolve(SqliteEventStore.FILE_NAME)
        assertTrue(!Files.exists(store), "no store yet")

        val (replies, run) = session(call(2, "projects"), call(3, "status"), call(4, "spend_today"), args = listOf("--all"))

        assertEquals(0, run.exitCode, run.toString())
        val projects = replies.getValue(2).also { assertTrue(!it.isError(), it.toString()) }.answer()
        assertEquals(0, projects.getValue("projects").jsonArray.size)
        assertEquals(
            "the active projects: each with a live run, an event in the last 7 days, or something waiting, an open wait or a parked issue",
            projects.getValue("counted").jsonPrimitive.content,
        )
        val status = replies.getValue(3).also { assertTrue(!it.isError(), it.toString()) }.answer()
        assertEquals(0, status.getValue("running").jsonPrimitive.int)
        assertEquals(0, status.getValue("waiting_for_you").jsonPrimitive.int)
        assertTrue(!replies.getValue(4).isError(), replies.toString())
        assertTrue(!Files.exists(store), "the store was created")
    }

    @Test
    fun `op-17 --all takes no --workflow`() {
        fixture.writeWorkflow()

        val result = fixture.inProcess("operator", "mcp", "--all", "--workflow", fixture.workflow.toString())

        assertEquals(2, result.exitCode, result.toString())
        assertTrue("--all" in result.stderr, result.toString())
    }

    /** Loop-498: one finished attempt of issue [issueId], whose identifier is pg-31. */
    private fun seedNamed(issueId: String) {
        val started = fixture.attemptStarted(T1_ATTEMPT, issueId).copy(issueIdentifier = "pg-31")
        fixture.seed(started, started.copy(kind = "attempt_finished"))
    }

    /** Loop-498: the timelines [replies] gives from [first] on, the id, the identifier, then an unknown issue. */
    private fun assertIdAndIdentifier(
        replies: Map<Int, JsonObject>,
        first: Int,
        shown: String,
        unknown: String,
    ) {
        val byId = replies.getValue(first).also { assertTrue(!it.isError(), it.toString()) }.answer()
        val byIdentifier = replies.getValue(first + 1).also { assertTrue(!it.isError(), it.toString()) }.answer()
        assertEquals(byId, byIdentifier)
        assertEquals(shown, byId.getValue("issue").jsonPrimitive.content)
        assertEquals(
            T1_ATTEMPT,
            byId
                .getValue("attempts")
                .jsonArray
                .single()
                .jsonObject
                .getValue("attempt_id")
                .jsonPrimitive.content,
        )
        val missing = replies.getValue(first + 2)
        assertTrue(missing.isError(), missing.toString())
        assertEquals(
            "the store recorded nothing for \"$unknown\" in this project, read as an issue id or as an issue identifier. " +
                "Give the issue id, as loop trace takes it, or the identifier status and waits show.",
            missing.text(),
        )
    }

    @Test
    fun `Loop-498 issue_timeline takes the identifier status and waits show as well as the id, and an unknown issue is an error`() {
        fixture.writeWorkflow()
        seedNamed("31")

        val (replies, run) =
            session(
                call(2, "issue_timeline", """{"issue":"31"}"""),
                call(3, "issue_timeline", """{"issue":"pg-31"}"""),
                call(4, "issue_timeline", """{"issue":"pg-99"}"""),
                call(5, "waits"),
            )

        assertEquals(0, run.exitCode, run.toString())
        assertIdAndIdentifier(replies, 2, "pg-31", "pg-99")
        assertTrue(!replies.getValue(5).isError(), replies.toString())
    }

    @Test
    fun `Loop-498 with trackers, issue_timeline takes the namespaced identifier as well as the namespaced id`() {
        fixture.projectDir
            .resolve("other")
            .toFile()
            .mkdirs()
        fixture.writeWorkflow(extra = "trackers:\n  - id: local\n    kind: files\n    provider:\n      dir: ./other\n")
        seedNamed("default:31")

        val (replies, run) =
            session(
                call(2, "issue_timeline", """{"issue":"default:31"}"""),
                call(3, "issue_timeline", """{"issue":"default:pg-31"}"""),
                call(4, "issue_timeline", """{"issue":"local:pg-31"}"""),
                call(5, "waits"),
            )

        assertEquals(0, run.exitCode, run.toString())
        assertIdAndIdentifier(replies, 2, "default:pg-31", "local:pg-31")
        assertTrue(!replies.getValue(5).isError(), replies.toString())
    }

    @Test
    fun `Loop-498 --all, issue_timeline of a project takes the identifier as well as the id`() {
        fixture.writeWorkflow()
        seedNamed("default:31")

        val (replies, run) =
            session(
                call(2, "issue_timeline", """{"project":"${project.value}","issue":"default:31"}"""),
                call(3, "issue_timeline", """{"project":"${project.value}","issue":"default:pg-31"}"""),
                call(4, "issue_timeline", """{"project":"${project.value}","issue":"pg-99"}"""),
                call(5, "status"),
                args = listOf("--all"),
            )

        assertEquals(0, run.exitCode, run.toString())
        assertIdAndIdentifier(replies, 2, "default:pg-31", "pg-99")
        assertTrue(!replies.getValue(5).isError(), replies.toString())
    }

    @Test
    fun `an issue id of an unknown tracker is a tool error, and the session goes on`() {
        seed()

        val (replies, run) = session(call(2, "issue_timeline", """{"issue":"nope:t-1"}"""), call(3, "waits"))

        assertEquals(0, run.exitCode, run.toString())
        assertTrue(replies.getValue(2).isError(), replies.toString())
        assertTrue(!replies.getValue(3).isError(), replies.toString())
    }

    @Test
    fun `it refuses to start inside an attempt, before anything is read`() {
        seed()
        val before = dump()

        val (replies, run) = session(call(2, "status"), env = mapOf("LOOP_ATTEMPT_ID" to T4_ATTEMPT))

        assertEquals(5, run.exitCode, run.toString())
        assertEquals("", run.stdout)
        assertTrue(replies.isEmpty())
        assertEquals(
            "loop operator mcp: refused inside a Loop attempt, only an operator runs it. Nothing was read.",
            run.stderr.trim(),
        )
        assertEquals(before, dump())
    }

    @Test
    fun `a token recorded unredacted in the store reaches no reply, every string is redacted`() {
        val token = "ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8"
        fixture.writeWorkflow()
        // Redactor.NONE, as a store written before a pattern existed, with a quote and a backslash around the token.
        fixture.seed(
            fixture.attemptStarted(T4_ATTEMPT, "t-4"),
            fixture.approvalRequested("req-1", T4_ATTEMPT, "t-4", reason = "push with \"$token\" and \\$token"),
        )

        val (replies, run) = session(call(2, "waits"), call(3, "issue_timeline", """{"issue":"t-4"}"""))

        assertEquals(0, run.exitCode, run.toString())
        val reason =
            replies
                .getValue(2)
                .answer()
                .getValue("approval_requests")
                .jsonArray
                .single()
                .jsonObject
                .getValue("from_agent")
                .jsonObject
                .getValue("reason")
                .jsonPrimitive.content
        assertEquals("push with \"[redacted:github-token]\" and \\[redacted:github-token]", reason)
        val timeline = replies.getValue(3).text()
        assertTrue("[redacted:github-token]" in timeline, timeline)
        listOf(replies.getValue(2).text(), timeline, run.stdout).forEach { assertTrue(token !in it, it) }
    }

    @Test
    fun `a missing store fails at startup with exit 3 and is not created`() {
        fixture.writeWorkflow()
        val store = fixture.loopHome.resolve(SqliteEventStore.FILE_NAME)
        assertTrue(!Files.exists(store), "no store yet")

        val (replies, run) = session(call(2, "status"))

        assertEquals(3, run.exitCode, run.toString())
        assertTrue(replies.isEmpty())
        assertEquals("", run.stdout)
        assertTrue(run.stderr.startsWith("loop operator mcp: cannot open the store at"), run.stderr)
        assertTrue(!Files.exists(store), "the store was created")
    }

    @Test
    fun `waits and spend today answer when the run file cannot be read, status says why, and the store is unchanged`() {
        seed()
        val runFile = fixture.loopHome.resolve("runs").resolve("${project.value}.json")
        Files.createDirectories(runFile.parent)
        runFile.writeText("not a run record")
        val before = dump()

        val (replies, run) =
            session(call(2, "waits"), call(3, "spend_today"), call(4, "status"), call(5, "issue_timeline", """{"issue":"t-4"}"""))

        assertEquals(0, run.exitCode, run.toString())
        assertTrue(!replies.getValue(2).isError(), replies.toString())
        assertEquals(listOf("t-2"), replies.getValue(2).answer().issues("waits"))
        val spend = replies.getValue(3).also { assertTrue(!it.isError(), it.toString()) }.answer()
        assertEquals(
            1200L,
            spend
                .getValue("project")
                .jsonObject
                .getValue("tokens")
                .jsonPrimitive.long,
        )
        assertTrue("cannot read the run file at $runFile" in spend.getValue("run_file_error").jsonPrimitive.content, "$spend")
        val status = replies.getValue(4)
        assertTrue(status.isError(), "$status")
        assertTrue(status.text().startsWith("cannot read the run file at $runFile"), status.text())
        val attempt =
            replies
                .getValue(5)
                .answer()
                .getValue("attempts")
                .jsonArray
                .single()
                .jsonObject
        assertEquals("unfinished", attempt.getValue("outcome").jsonPrimitive.content)
        assertEquals(before, dump(), "loop operator mcp wrote to the store")
    }

    @Test
    fun `a new WORKFLOW_md is read again when its modification time changes, in the same session`() {
        seed()
        val run = fixture.start("operator", "mcp", "--workflow", fixture.workflow.toString(), cwd = root)
        val stdin = run.process.outputStream.bufferedWriter()

        fun send(line: String) {
            stdin.write(line + "\n")
            stdin.flush()
        }

        fun replyTo(id: Int): JsonObject {
            val deadline = System.nanoTime() + 60_000_000_000L
            while (System.nanoTime() < deadline && run.process.isAlive) {
                messages(run.stdoutSoFar()).firstOrNull { it["id"]?.jsonPrimitive?.content == "$id" }?.let {
                    return it.getValue("result").jsonObject
                }
                Thread.sleep(50)
            }
            fail("no reply to $id: ${run.stdoutSoFar()}")
        }

        fun budget(reply: JsonObject) =
            reply
                .answer()
                .getValue("project")
                .jsonObject
                .getValue("budget_usd")
                .jsonPrimitive.content

        send(initialize)
        send(initialized)
        send(call(2, "spend_today"))
        assertEquals("2.0", budget(replyTo(2)))

        val before = Files.getLastModifiedTime(fixture.workflow)
        fixture.writeWorkflow(extra = "budgets:\n  per_day_tokens: 5000\n  per_day_usd: 7.5")
        Files.setLastModifiedTime(fixture.workflow, FileTime.fromMillis(before.toMillis() + 10_000))
        send(call(3, "spend_today"))
        assertEquals("7.5", budget(replyTo(3)))

        stdin.close()
        val result = run.await()
        assertEquals(0, result.exitCode, result.toString())
    }

    @Test
    fun `a token across the 200 character cut of a request reason or a question reaches no reply, not even in part`() {
        val token = "ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8"
        // The token starts 10 characters before the cut: cut first, its first 10 characters would no longer match. Redacted
        // first, the cut falls inside the redaction mark.
        val text = "q".repeat(189) + " " + token + " and more"
        fixture.writeWorkflow()
        fixture.seed(
            fixture.attemptStarted(T4_ATTEMPT, "t-4"),
            fixture.approvalRequested("req-1", T4_ATTEMPT, "t-4", reason = text),
        )
        SqliteEventStore.open(fixture.loopHome, fixture.projectDir, Redactor.NONE).getOrThrow().use { store ->
            val ask =
                Wait
                    .ask(project, "t-3", "t-3", AttemptId(T2_ATTEMPT), RunId(LoopFixture.RUN_ID), Clock.System.now(), "todo", "product")
                    .asking(text)
                    .toRecord()
            runBlocking { store.startWaiting(ask).getOrThrow() }
        }

        val (replies, run) = session(call(2, "waits"))

        assertEquals(0, run.exitCode, run.toString())
        val reply = replies.getValue(2).text()
        assertTrue(token.take(6) !in reply && "a1B2c3" !in reply, reply)
        assertEquals(2, Regex("q{189} \\[redacted:").findAll(reply).count(), reply)
    }

    @Test
    fun `loop operator itself refuses inside an attempt, so every subcommand inherits the guard`() {
        var ran = false
        // A subcommand with no guard of its own, as a later one could be.
        val probe =
            object : CliktCommand(name = "probe") {
                override fun run() {
                    ran = true
                }
            }
        val host = { env: Map<String, String> -> Host(env = env, launcherProperty = null, userHome = root.toString(), workingDir = root) }

        val inside = OperatorCommand(host(mapOf("LOOP_ATTEMPT_ID" to T4_ATTEMPT))).subcommands(probe).test("probe")

        assertEquals(5, inside.statusCode, inside.toString())
        assertEquals(
            "loop operator probe: refused inside a Loop attempt, only an operator runs it. Nothing was read.",
            inside.stderr.trim(),
        )
        assertTrue(!ran, "the subcommand ran inside an attempt")
        val outside = OperatorCommand(host(emptyMap())).subcommands(probe).test("probe")
        assertEquals(0, outside.statusCode, outside.toString())
        assertTrue(ran)
    }

    private companion object {
        const val T1_ATTEMPT = "a1000000-0000-4000-8000-000000000000"
        const val T2_ATTEMPT = "a2000000-0000-4000-8000-000000000000"
        const val T4_ATTEMPT = "a4000000-0000-4000-8000-000000000000"
    }
}
