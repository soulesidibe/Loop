package loop.cli

import com.github.ajalt.clikt.testing.test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import loop.runner.claudecode.PreflightResult
import loop.runner.codex.LoopClientTools
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * m5-32, story 161 on Codex, end to end with no model call: `loop run --once` with the Codex runner on a scripted app
 * server whose session calls the client tool `request_approval`. The call goes through the real `loop tool mcp` of the
 * installed launcher and the broker of `loop run` to the approvals of m5-30, and is answered inside the turn: `pending`
 * at once, then, after the operator's `loop approve <issue> --request <id>` from another shell, `approved` on the next
 * call with the same action, as on Claude Code and `agy` ([ToolMcpCommandTest], [HumanNoticeTest]).
 */
class CodexApprovalRunTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val ask =
        buildJsonObject {
            put("action", HOST)
            put("reason", "npm install needs the registry")
        }

    @Test
    fun `m5-32 a Codex session's request_approval answers pending, then approved after loop approve --request`() {
        UnixSockets.assumeConnect()
        val approved = root.resolve("approved")
        val codex = fakeCodex(approved)
        useCodex(codex)
        fixture.issue("t-1")

        val run = CompletableFuture.supplyAsync { LoopCommand(host()).test(listOf("run", fixture.workflow.toString(), "--once")) }
        val requested = awaitRequest(run)
        val id = Json.parseToJsonElement(requested).jsonObject.text("request") ?: fail("no request id: $requested")
        assertContains(requested, "\"action\":\"$HOST\"")
        val approve = fixture.inProcess("approve", "t-1", "--request", id, "--workflow", fixture.workflow.toString())
        assertEquals(0, approve.exitCode, approve.toString())
        approved.writeText("go\n")
        val result = run.get(RUN_SECONDS, TimeUnit.SECONDS)

        assertEquals(0, result.statusCode, result.output + result.stderr)
        val tools = threadStart(codex).getValue("dynamicTools").jsonArray.map { it.jsonObject }
        assertEquals(LoopClientTools.NAMES, tools.map { it.getValue("name").jsonPrimitive.content })
        val (pending, answer) = answers(codex)
        assertEquals(true, pending.first, "$pending")
        val first = Json.parseToJsonElement(pending.second).jsonObject
        assertEquals("pending", first.text("status"), pending.second)
        assertEquals(id, first.text("request"), pending.second)
        assertEquals("host", first.text("kind"), pending.second)
        assertEquals(true, answer.first, "$answer")
        val second = Json.parseToJsonElement(answer.second).jsonObject
        assertEquals("approved", second.text("status"), answer.second)
        assertEquals(id, second.text("request"), answer.second)
        assertContains(second.text("message").orEmpty(), "Your attempt runs with no network proxy")
        // One request, the second call a poll, answered once by the operator; both answered inside the one turn.
        assertEquals(1, fixture.query("SELECT kind FROM events WHERE kind = 'approval_requested_mid_run'").size)
        assertContains(dataOf("approval_request_answered"), "\"answer\":\"approved\"")
        assertEquals(1, fixture.query("SELECT kind FROM events WHERE kind = 'turn_completed'").size)
        assertEquals(emptyList(), fixture.query("SELECT kind FROM events WHERE kind LIKE '%_requested' AND kind <> 'result_requested'"))
    }

    // Helpers.

    /** The data of the agent's request, once `loop run` recorded it; fails when [run] ends first or after a minute. */
    private fun awaitRequest(run: CompletableFuture<*>): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (run.isDone) fail("loop run ended before the agent asked: ${run.get()}")
            val rows =
                try {
                    fixture.query("SELECT data FROM events WHERE kind = 'approval_requested_mid_run'")
                } catch (e: Exception) {
                    // The store is not created yet.
                    emptyList()
                }
            rows.singleOrNull()?.get("data")?.let { return it }
            Thread.sleep(POLL_MS)
        }
        fail("no approval_requested_mid_run within $WAIT_SECONDS s")
    }

    private fun useCodex(command: Path) =
        fixture.workflow.writeText(
            """
            |---
            |tracker:
            |  kind: files
            |  active_states: [todo]
            |  required_labels: [ready-for-agent]
            |workspace:
            |  root: ./workspaces
            |sandbox:
            |  kind: none
            |runner:
            |  kind: codex-app-server
            |runners:
            |  codex:
            |    command: "$command"
            |    strict_mcp: false
            |    read_timeout_ms: 30000
            |agent:
            |  max_turns: 1
            |retries:
            |  max_attempts: 1
            |  max_continuations: 1
            |kinds:
            |  code:
            |    delivery: { policy: auto, auto_merge: { enabled: true } }
            |    verify:
            |      checks:
            |        - { type: command, run: "test -f hello.txt" }
            |---
            |Work on {{ issue.identifier }}
            |
            """.trimMargin(),
        )

    /**
     * Writes a scripted app server: it answers the startup with the real codex 0.167.0 answers (m3-02), calls
     * `request_approval` for [HOST], waits for the answer, then for the file [approved], which the test writes once the
     * operator approved, calls it again with the same action, and completes the turn. Every client line goes to
     * `received-<pid>.jsonl` beside the script.
     */
    private fun fakeCodex(approved: Path): Path {
        val dir = root.resolve("codex-bin").createDirectories()
        var files = 0

        fun line(text: String): String = dir.resolve("line-${++files}.json").also { it.writeText(text + "\n") }.toString()

        fun call(index: Int): String =
            line(
                buildJsonObject {
                    put("id", FIRST_CALL_ID + index)
                    put("method", "item/tool/call")
                    putJsonObject("params") {
                        put("callId", "call-$index")
                        put("threadId", CodexClientToolsRunTest.THREAD_ID)
                        put("turnId", CodexClientToolsRunTest.TURN_ID)
                        put("tool", LoopClientTools.REQUEST_APPROVAL)
                        put("arguments", ask)
                    }
                }.toString(),
            )
        val read = "IFS= read -r line || exit 0\nprintf '%s\\n' \"\$line\" >> '$dir'/received-\$\$.jsonl\n"
        val script = StringBuilder("#!/bin/bash\n")
        script.append(read).append("cat '${line(CodexClientToolsRunTest.INITIALIZE)}'\n")
        script.append(read).append(read).append("cat '${line(CodexClientToolsRunTest.THREAD_START)}'\n")
        script.append(read).append("cat '${line(CodexClientToolsRunTest.TURN_START)}'\n")
        script.append("cat '${call(0)}'\n").append(read)
        script.append("n=0; until [ -f '$approved' ]; do n=\$((n + 1)); [ \$n -lt 1200 ] || exit 9; sleep 0.1; done\n")
        script.append("cat '${call(1)}'\n").append(read)
        script.append("cat '${line(CodexClientToolsRunTest.TURN_COMPLETED)}'\n")
        script.append("while IFS= read -r line; do printf '%s\\n' \"\$line\" >> '$dir'/received-\$\$.jsonl; done\nexit 0\n")
        val file = dir.resolve("codex")
        file.writeText(script.toString())
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
        return file
    }

    private fun received(codex: Path): List<JsonObject> =
        codex.parent
            .listDirectoryEntries("received-*.jsonl")
            .single()
            .readLines()
            .map { Json.parseToJsonElement(it).jsonObject }

    private fun threadStart(codex: Path): JsonObject =
        received(codex).single { it["method"]?.jsonPrimitive?.content == "thread/start" }.getValue("params").jsonObject

    /** Loop's answers to the tool calls of the session, in order: `success` and the one text. */
    private fun answers(codex: Path): List<Pair<Boolean, String>> {
        val byId =
            received(codex).filter { it["method"] == null && it["id"] != null }.associateBy { it.getValue("id").jsonPrimitive.content }
        return generateSequence(FIRST_CALL_ID) { it + 1 }
            .map { byId[it.toString()] }
            .takeWhile { it != null }
            .map { answer ->
                val result = answer!!.getValue("result").jsonObject
                val text =
                    result
                        .getValue("contentItems")
                        .jsonArray
                        .single()
                        .jsonObject
                        .getValue("text")
                        .jsonPrimitive.content
                result
                    .getValue("success")
                    .jsonPrimitive.content
                    .toBooleanStrict() to text
            }.toList()
    }

    private fun dataOf(kind: String) = fixture.query("SELECT data FROM events WHERE kind = '$kind'").single()["data"].orEmpty()

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content

    private fun host(): Host =
        Host(
            env =
                mapOf(
                    "PATH" to System.getenv("PATH"),
                    "HOME" to fixture.homeDir.toString(),
                    "TMPDIR" to ShortTemp.base.toString(),
                    "LOOP_HOME" to fixture.loopHome.toString(),
                    "JAVA_HOME" to System.getProperty("java.home"),
                ),
            launcherProperty = System.getProperty("loop.launcher"),
            userHome = fixture.homeDir.toString(),
            runnerPreflight = { PreflightResult() },
        )

    private companion object {
        const val HOST = "registry.npmjs.org"
        const val FIRST_CALL_ID = 100
        const val WAIT_SECONDS = 60L
        const val RUN_SECONDS = 120L
        const val POLL_MS = 100L
    }
}
