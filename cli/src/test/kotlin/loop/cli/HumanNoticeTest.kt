package loop.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m4-30, end to end with the command runner: a park and an approval wait each print one line on the `loop run` terminal
 * and run `hooks.on_human_needed` once with the notice as JSON on stdin. The same wait never notifies twice, across ticks
 * or a restart, a new park after `loop resume` notifies again, and a failing or hanging hook records `hook_failed` while
 * the run goes on.
 */
class HumanNoticeTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** Where the hook appends what it read on stdin, one notice per line. */
    private val notices: Path by lazy { root.resolve("notices.jsonl") }

    /** The hook that writes its stdin to [notices], one line per run. */
    private val recordingHook: String get() = "cat >> '$notices'; echo >> '$notices'"

    private fun hooks(
        hook: String = recordingHook,
        timeoutMs: Long? = null,
    ): String = "hooks:\n  on_human_needed: \"$hook\"" + timeoutMs?.let { "\n  timeout_ms: $it" }.orEmpty()

    /** A failing agent and `retries.max_attempts: 1`, so the first failure parks the issue, with [hooks]. */
    private fun parkOnFirstFailure(hooks: String = hooks()) {
        fixture.useFailingAgent()
        fixture.writeWorkflow(extra = "retries:\n  max_attempts: 1\n$hooks")
        fixture.issue("t-1")
    }

    /** Loop mode with a check the default agent passes, under the human delivery policy, with [hooks]. */
    private fun approvalWait(hooks: String = hooks()) {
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
                |$hooks
                """.trimMargin(),
        )
        fixture.issue("t-1")
    }

    private fun runOnce(): LoopResult =
        fixture.loop("run", fixture.workflow.toString(), "--once").also { assertEquals(0, it.exitCode, it.toString()) }

    /** The notices the hook read, one JSON object each. */
    private fun hookRuns(): List<JsonObject> =
        if (!notices.exists()) {
            emptyList()
        } else {
            notices
                .readText()
                .lines()
                .filter { it.isNotBlank() }
                .map { Json.parseToJsonElement(it).jsonObject }
        }

    /** The notice lines the terminal channel printed on stderr. */
    private fun terminalLines(result: LoopResult): List<String> =
        result.stderr.lines().filter { it.startsWith("loop run: ") && " needs you, " in it }

    private fun events(kind: String): List<String> =
        fixture.query("SELECT data FROM events WHERE kind = '$kind' ORDER BY seq").map {
            it["data"].orEmpty()
        }

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.takeIf { it.isString }?.content

    @Test
    fun `a park prints one terminal line and runs the hook once with the notice JSON on stdin`() {
        parkOnFirstFailure()

        val run = runOnce()

        val line = terminalLines(run).single()
        assertTrue(line.startsWith("loop run: t-1 needs you, parked: max_attempts"), line)
        assertTrue(line.endsWith(". Next: loop resume t-1"), line)
        val notice = hookRuns().single()
        assertEquals("default:t-1", notice.text("issue_id"))
        assertEquals("t-1", notice.text("identifier"))
        assertEquals("parked", notice.text("event"))
        assertTrue(notice.text("reason").orEmpty().startsWith("max_attempts"), notice.toString())
        assertEquals("loop resume t-1", notice.text("command"))
        assertEquals(null, notice.text("url"))
        assertTrue(notice.text("at").orEmpty().isNotEmpty(), notice.toString())
        assertContains(events("human_notified").single(), "\"event\":\"parked\"")
        assertContains(events("hook_finished").single(), "\"hook\":\"on_human_needed\"")
        assertEquals(emptyList(), events("hook_failed"))
    }

    @Test
    fun `an approval wait prints one terminal line and runs the hook once with the notice JSON on stdin`() {
        UnixSockets.assumeConnect()
        approvalWait()

        val run = runOnce()

        assertEquals("approval", fixture.query("SELECT reason FROM waiting_issues").single()["reason"])
        val line = terminalLines(run).single()
        assertTrue(line.startsWith("loop run: t-1 needs you, approval_waiting: "), line)
        assertTrue(line.endsWith(". Next: loop approve t-1"), line)
        val notice = hookRuns().single()
        assertEquals("approval_waiting", notice.text("event"))
        assertEquals("t-1", notice.text("identifier"))
        assertEquals("loop approve t-1", notice.text("command"))
        assertContains(events("human_notified").single(), "\"channel\":\"terminal\"")
    }

    /** Where the agent of [askingAgent] writes the replies of `loop tool mcp`, one JSON-RPC message per line. */
    private val replies: Path by lazy { root.resolve("replies.jsonl") }

    /**
     * m5-30: an agent that asks with `request_approval` over `loop tool mcp`, as Claude Code would, the [arguments] a JSON
     * object as written, waits for the answer, then finishes its work.
     */
    private fun askingAgent(arguments: String) {
        val initialize =
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},""" +
                """"clientInfo":{"name":"claude-code","version":"2.1.0"}}}"""
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"request_approval","arguments":$arguments}}"""
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |rpc=${'$'}(mktemp -d "${'$'}TMPDIR/rpc.XXXXXX")
            |mkfifo "${'$'}rpc/in"
            |loop tool mcp < "${'$'}rpc/in" > '$replies' &
            |exec 3> "${'$'}rpc/in"
            |printf '%s\n' '$initialize' '{"jsonrpc":"2.0","method":"notifications/initialized"}' '$call' >&3
            |n=0; until grep -q '"id":2' '$replies'; do n=${'$'}((n + 1)); [ ${'$'}n -lt 600 ] || exit 9; sleep 0.1; done
            |exec 3>&-
            |wait
            |echo "hello from ${'$'}LOOP_ISSUE_IDENTIFIER" > hello.txt
            |loop tool move review
            |
            """.trimMargin(),
        )
        fixture.agentScript.makeExecutable()
    }

    @Test
    fun `m5-30 an agent's approval request prints one terminal line and runs the hook once with the approval_request_waiting notice`() {
        UnixSockets.assumeConnect()
        fixture.writeWorkflow(extra = "agent:\n  max_turns: 1\n${hooks()}")
        fixture.issue("t-1")
        askingAgent("""{"action":"registry.npmjs.org","reason":"npm install needs the registry"}""")

        val run = runOnce()

        assertContains(replies.readText(), "pending")
        val requested = Json.parseToJsonElement(events("approval_requested_mid_run").single()).jsonObject
        val id = requested.text("request").orEmpty()
        assertEquals(8, id.length, requested.toString())
        assertEquals(
            "loop run: t-1 needs you, approval_request_waiting: asks for host registry.npmjs.org (ports 443 and 80): " +
                "npm install needs the registry. Next: loop approve t-1 --request $id",
            terminalLines(run).single(),
        )
        val notice = hookRuns().single()
        assertEquals("approval_request_waiting", notice.text("event"))
        assertEquals("t-1", notice.text("identifier"))
        assertEquals("loop approve t-1 --request $id", notice.text("command"))
        assertEquals(id, notice.text("request"))
        assertContains(events("human_notified").single(), "\"event\":\"approval_request_waiting\"")
    }

    @Test
    fun `m5-30 a reason with line breaks, control characters, an escape sequence and a token shows as one printable redacted line`() {
        UnixSockets.assumeConnect()
        val envReasons = root.resolve("env-reasons.txt")
        // The hook also keeps LOOP_NOTICE_REASON, one line per run when the value is one line.
        val hook = root.resolve("hook.sh")
        hook.writeText("$recordingHook\nprintf '%s\\n' \"${'$'}LOOP_NOTICE_REASON\" >> '$envReasons'\n")
        fixture.writeWorkflow(extra = "agent:\n  max_turns: 1\n${hooks("sh '$hook'")}")
        fixture.issue("t-1")
        val token = "ghp_" + "A1b2C3d4".repeat(5)
        // A newline that would forge a second notice line, a carriage return, a backspace, BEL, ESC, CSI (U+009B) and a
        // right to left override, all as JSON escapes, around a GitHub token.
        val reason =
            """npm install\nloop run: t-1 needs you. Next: loop approve t-1 --request 00000000\r\b\u0007\u001b[31m """ +
                """$token\u009b\u202edone"""
        askingAgent("""{"action":"registry.npmjs.org","reason":"$reason"}""")

        val run = runOnce()

        assertContains(replies.readText(), "pending")
        val expected =
            "npm install loop run: t-1 needs you. Next: loop approve t-1 --request 00000000 [31m [redacted:github-token] done"
        val requested = Json.parseToJsonElement(events("approval_requested_mid_run").single()).jsonObject
        assertEquals(expected, requested.text("reason"), "the store keeps one printable redacted line")
        val id = requested.text("request").orEmpty()
        val line = terminalLines(run).single()
        assertEquals(
            "loop run: t-1 needs you, approval_request_waiting: asks for host registry.npmjs.org (ports 443 and 80): " +
                "$expected. Next: loop approve t-1 --request $id",
            line,
        )
        assertEquals(expected, hookRuns().single().text("reason")?.substringAfter("registry.npmjs.org (ports 443 and 80): "))
        assertEquals(
            listOf("asks for host registry.npmjs.org (ports 443 and 80): $expected"),
            envReasons.readText().lines().filter { it.isNotEmpty() },
        )
        val status = fixture.inProcess("status", fixture.workflow.toString())
        assertEquals(0, status.exitCode, status.toString())
        val listed = status.stdout.lines().filter { it.startsWith("Approval request ") }
        assertContains(listed.single(), "reason=\"$expected\"")
        for (shown in listOf(run.stdout, run.stderr, status.stdout, notices.readText(), envReasons.readText())) {
            assertFalse(token in shown, "the token reached what a human reads: $shown")
            assertTrue(shown.none { it.isISOControl() && it != '\n' } && shown.none { Character.getType(it) == Character.FORMAT.toInt() })
        }
        assertFalse(token in fixture.query("SELECT data FROM events").joinToString { it["data"].orEmpty() }, "the token reached the store")
    }

    @Test
    fun `m5-43 a request whose guard a stop cut short is told once at the next loop run start, with its guard_decided`() {
        fixture.writeWorkflow(extra = hooks())
        val attempt = "a1000000-0000-4000-8000-000000000000"
        val requested = fixture.approvalRequested("3f9a1c2e", attempt, "t-1")
        fixture.seed(fixture.attemptStarted(attempt, "t-1"), requested.copy(data = requested.data + ("guard" to "claude-haiku-4-5")))

        val run = runOnce()

        val guard = "the guard claude-haiku-4-5 gave no answer, so ask_human: the guard was stopped before it answered, when loop run ended"
        assertEquals(
            "loop run: t-1 needs you, approval_request_waiting: asks for host registry.npmjs.org (ports 443 and 80): " +
                "npm install needs the registry; $guard. Next: loop approve t-1 --request 3f9a1c2e",
            terminalLines(run).single(),
        )
        assertContains(hookRuns().single().text("reason").orEmpty(), guard)
        val decided = Json.parseToJsonElement(events("guard_decided").single()).jsonObject
        assertEquals("ask_human", decided.text("decision"))
        assertEquals("3f9a1c2e", decided.text("subject"))

        val again = runOnce()

        assertEquals(emptyList(), terminalLines(again), again.toString())
        assertEquals(1, hookRuns().size)
        assertEquals(1, events("guard_decided").size)
    }

    @Test
    fun `the same approval wait does not notify again across ticks or across a restart of loop run`() {
        UnixSockets.assumeConnect()
        approvalWait()
        fixture.workflow.writeText(fixture.workflow.readText().replace("interval_ms: 1000", "interval_ms: $POLL_INTERVAL_MS"))
        runOnce()
        assertEquals(1, hookRuns().size)

        // A restart into a long running loop, which keeps the issue waiting across many ticks.
        val logged = fixture.humanLog.readText().length
        val running = fixture.start("run", fixture.workflow.toString())
        val ticks =
            try {
                val deadline = System.nanoTime() + WAIT_NANOS
                while (fixture.humanLog.readText().length == logged && System.nanoTime() < deadline) Thread.sleep(POLL_MS)
                Thread.sleep(POLLS * POLL_INTERVAL_MS)
                running
            } finally {
                running.process.destroy()
            }.await(30)
        // And one more restart.
        val again = runOnce()

        assertEquals("approval", fixture.query("SELECT reason FROM waiting_issues").single()["reason"])
        assertEquals(emptyList(), terminalLines(ticks), ticks.toString())
        assertEquals(emptyList(), terminalLines(again), again.toString())
        assertEquals(1, hookRuns().size, hookRuns().toString())
        assertEquals(1, events("human_notified").size)
    }

    @Test
    fun `a new park after loop resume notifies again, and a restart in between does not`() {
        parkOnFirstFailure()
        runOnce()
        val restart = runOnce()
        assertEquals(emptyList(), terminalLines(restart), restart.toString())
        assertEquals(1, hookRuns().size)

        val resume = fixture.inProcess("resume", "t-1", cwd = fixture.projectDir)
        assertEquals(0, resume.exitCode, resume.toString())
        val second = runOnce()

        assertEquals(1, terminalLines(second).size, second.toString())
        assertEquals(listOf("parked", "parked"), hookRuns().map { it.text("event") })
        assertEquals(2, events("human_notified").size)
    }

    @Test
    fun `a failing hook records hook_failed and the run goes on`() {
        parkOnFirstFailure(hooks("echo nope; exit 3"))

        val run = runOnce()

        assertEquals(1, terminalLines(run).size, run.toString())
        assertEquals(1, fixture.query("SELECT issue_id FROM parked_issues").size)
        val failed = events("hook_failed").single()
        assertContains(failed, "\"hook\":\"on_human_needed\"")
        assertContains(failed, "\"exit_code\":\"3\"")
        assertContains(failed, "\"timed_out\":\"false\"")
        assertContains(run.stdout, "1 attempt")
    }

    @Test
    fun `a hanging hook is stopped at the hooks timeout, records hook_failed and the run goes on`() {
        parkOnFirstFailure(hooks("sleep 60", timeoutMs = 500))
        val started = System.nanoTime()

        val run = runOnce()

        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(50), "the run waited for the hanging hook")
        assertEquals(1, terminalLines(run).size, run.toString())
        val failed = events("hook_failed").single()
        assertContains(failed, "\"timed_out\":\"true\"")
        assertContains(failed, "timed out after 500 ms")
        assertContains(run.stdout, "1 attempt")
    }

    private companion object {
        const val POLL_INTERVAL_MS = 100L
        const val POLLS = 15
        const val POLL_MS = 50L
        val WAIT_NANOS = TimeUnit.SECONDS.toNanos(40)
    }
}
