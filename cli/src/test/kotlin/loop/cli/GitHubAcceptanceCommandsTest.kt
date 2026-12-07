package loop.cli

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.core.verify.AcceptanceCriteria
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * m5-00: `acceptance_commands` on the GitHub tracker, whose default `trusted_associations` declare its issue text
 * trusted. End to end through the installed launcher, on the answers recorded from `octocat/Hello-World` served by a
 * loopback server: issue 26, by the repository's owner, labelled `ready-for-agent`, whose body and comments a test sets.
 */
class GitHubAcceptanceCommandsTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val token = "github_pat_m500RunToken0123456789abcdefghijkl"

    private val env = mapOf("GITHUB_TOKEN" to token)

    private val recorded: Path =
        Path.of(System.getProperty("loop.githubRecorded") ?: fail("system property loop.githubRecorded is not set"))

    private val recordedIssue: JsonObject =
        Json
            .parseToJsonElement(recorded.resolve("open-issues-page-1.json").readText())
            .jsonArray
            .map { it.jsonObject }
            .single { it.getValue("number").jsonPrimitive.content == "26" }

    /** The body of issue 26 as GitHub serves it now; a test edits it as a human would. */
    @Volatile
    private var body: String = body("- [ ] `test -f hello.txt` passes.")

    /** The bodies of the comments of issue 26, each by the repository's owner, so each reaches the agent. */
    @Volatile
    private var comments: List<String> = emptyList()

    private val labels: MutableSet<String> = Collections.synchronizedSet(linkedSetOf("ready-for-agent"))

    /** Every request the server got: its method and path. */
    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val repo = "/api/repos/octocat/Hello-World"

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/api/") { exchange ->
                val path = exchange.requestURI.rawPath
                val method = exchange.requestMethod
                requests += "$method $path"
                val (status, answer) =
                    if (method == "GET") answer(path, exchange.requestURI.rawQuery.orEmpty()) else answerWrite(method, path)
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                exchange.responseHeaders.add("x-ratelimit-limit", "60")
                exchange.responseHeaders.add("x-ratelimit-remaining", "56")
                val bytes = answer.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    private fun body(criteria: String): String = "## What\n\nWrite hello.txt in the workspace.\n\n## Acceptance criteria\n\n$criteria\n"

    private fun answer(
        path: String,
        query: String,
    ): Pair<Int, String> =
        when {
            path == "$repo/issues" && "state=open" in query -> 200 to JsonArray(listOf(issue())).toString()
            path == "$repo/issues" -> 200 to JsonArray(emptyList()).toString()
            path == "$repo/issues/26" -> 200 to issue().toString()
            path == "$repo/issues/26/comments" -> 200 to JsonArray(comments.mapIndexed(::comment)).toString()
            path == repo -> 200 to recorded.resolve("repository.json").readText()
            else -> 404 to recorded.resolve("issue-not-found.json").readText()
        }

    /** Issue 26 with the current body, labels and comment count, by the repository's owner. */
    private fun issue(): JsonObject =
        JsonObject(
            recordedIssue +
                mapOf(
                    "body" to JsonPrimitive(body),
                    "labels" to JsonArray(labels.toList().map { JsonObject(mapOf("name" to JsonPrimitive(it))) }),
                    "comments" to JsonPrimitive(comments.size),
                    "author_association" to JsonPrimitive("OWNER"),
                ),
        )

    private fun comment(
        index: Int,
        text: String,
    ): JsonObject =
        JsonObject(
            mapOf(
                "id" to JsonPrimitive(4_591_300 + index),
                "user" to JsonObject(mapOf("login" to JsonPrimitive("octocat"))),
                "created_at" to JsonPrimitive("2026-11-28T09:0$index:00Z"),
                "body" to JsonPrimitive(text),
                "author_association" to JsonPrimitive("OWNER"),
            ),
        )

    /** The recorded answer to a label add or removal on issue 26, the labels changed as asked. */
    private fun answerWrite(
        method: String,
        path: String,
    ): Pair<Int, String> {
        val name =
            when {
                method == "POST" && path == "$repo/issues/26/labels" -> "add-labels-26".also { labels += "needs-review" }
                method == "DELETE" && path.startsWith("$repo/issues/26/labels/") ->
                    "remove-label-26".also { labels -= path.substringAfterLast('/') }
                method == "POST" && path == "$repo/issues/26/comments" -> "create-comment-26"
                else -> "issue-not-found"
            }
        val status =
            recorded
                .resolve("$name.headers")
                .readLines()
                .first()
                .substringAfter(':')
                .trim()
                .toInt()
        return status to recorded.resolve("$name.json").readText()
    }

    private val apiUrl: String get() = "http://${server.address.address.hostAddress}:${server.address.port}/api"

    /**
     * `WORKFLOW.md` with the GitHub tracker `gh` as the primary tracker, the [extra] front matter lines, and a `code` kind
     * that delivers by a move and checks the acceptance commands.
     */
    private fun writeWorkflow(
        extra: String = "",
        agents: Int = 1,
    ) {
        fixture.workflow.writeText(
            "---\n" +
                "tracker:\n" +
                "  kind: github\n" +
                "  id: gh\n" +
                "  provider:\n" +
                "    repo: octocat/Hello-World\n" +
                "    token: \$GITHUB_TOKEN\n" +
                "    api_url: $apiUrl\n" +
                "  required_labels: [ready-for-agent]\n" +
                extra +
                "agent:\n" +
                "  max_concurrent_agents: $agents\n" +
                "  max_turns: 1\n" +
                "  max_retry_backoff_ms: 1000\n" +
                "workspace:\n" +
                "  root: ./workspaces\n" +
                "sandbox:\n" +
                "  kind: none\n" +
                "runner:\n" +
                "  kind: command\n" +
                "runners:\n" +
                "  command:\n" +
                "    command: \"${fixture.agentScript.toAbsolutePath()}\"\n" +
                "polling:\n" +
                "  interval_ms: 1000\n" +
                "kinds:\n" +
                "  code:\n" +
                "    delivery: { policy: auto, auto_merge: { enabled: true } }\n" +
                "    verify:\n" +
                "      checks:\n" +
                "        - { type: acceptance_commands }\n" +
                "---\n" +
                "Work on {{ issue.identifier }}: {{ issue.title }}\n\n{{ issue.description }}\n",
        )
    }

    /** The one trace line of the event [kind], after its time column. */
    private fun List<String>.line(
        kind: String,
        result: Any,
    ): String = singleOrNull { "  $kind " in it } ?: fail("no single $kind line in $result")

    /** The frozen list rows, by namespaced issue id: digest and count. */
    private fun frozenRows(): Map<String, Pair<String, String>> =
        fixture
            .query("SELECT issue_id, digest, count FROM acceptance_commands ORDER BY issue_id")
            .associate { it.getValue("issue_id").orEmpty() to (it.getValue("digest").orEmpty() to it.getValue("count").orEmpty()) }

    @Test
    fun `a trusted author's issue runs its runnable criteria as command checks, its judgment calls in the evidence`() {
        UnixSockets.assumeConnect()
        body =
            body(
                "- [ ] `test -f hello.txt && echo ${'$'}LOOP_ISSUE_IDENTIFIER > checked.txt` passes.\n" +
                    "- [ ] A human reads `hello.txt`.",
            )
        writeWorkflow()

        val run = fixture.loop("run", fixture.workflow.toString(), "--once", env = env)

        assertEquals(0, run.exitCode, run.toString())
        val checked = fixture.workspace("Hello-World-26").resolve("checked.txt")
        assertEquals("Hello-World-26", checked.readText().trim(), run.toString())
        assertTrue("needs-review" in labels, "the verified issue is handed off to review\n$run")
        val trace = fixture.inProcess("trace", "26", "--workflow", fixture.workflow.toString(), env = env)
        assertEquals(0, trace.exitCode, trace.toString())
        val lines = trace.stdout.lines()
        assertContains(lines.line("acceptance_commands_frozen", trace), "count=1")
        assertContains(
            lines.line("check_finished", trace),
            "command=\"test -f hello.txt && echo \$LOOP_ISSUE_IDENTIFIER > checked.txt\"",
        )
        val judgment = lines.line("judgment_calls", trace)
        assertContains(judgment, "count=1")
        val file = Regex("""evidence=(\S+)""").find(judgment)?.groupValues?.get(1) ?: fail(judgment)
        val evidence = fixture.loopHome.resolve("attempts/${fixture.projectId()}/$file").readText()
        assertContains(evidence, "judgment_calls: 1\n")
        assertContains(evidence, "\n- A human reads `hello.txt`.\n")
        val verdict = lines.line("verdict", trace)
        assertContains(verdict, "verified")
        assertContains(verdict, "checks=1")
        assertContains(verdict, "judgment_calls=1")
        assertEquals(
            mapOf("gh:26" to (AcceptanceCriteria.digest(listOf("test -f hello.txt && echo \$LOOP_ISSUE_IDENTIFIER > checked.txt")) to "1")),
            frozenRows(),
        )
    }

    @Test
    fun `a body whose commands change between the first dispatch and the first verification parks, loop resume accepts the new list`() {
        UnixSockets.assumeConnect()
        body = body("- [ ] `test -f hello.txt` passes.\n- [ ] `echo second` passes.")
        // The first attempt fails before any verification; the retry does the work.
        val failedOnce = root.resolve("failed-once")
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |if [ ! -e '$failedOnce' ]; then touch '$failedOnce'; exit 1; fi
            |echo "hello from ${'$'}LOOP_ISSUE_IDENTIFIER" > hello.txt
            |loop tool move review
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(fixture.agentScript, PosixFilePermissions.fromString("rwxr-xr-x"))
        writeWorkflow()

        val first = fixture.loop("run", fixture.workflow.toString(), "--once", env = env)

        assertEquals(0, first.exitCode, first.toString())
        assertTrue(failedOnce.exists(), first.toString())
        val dispatched = AcceptanceCriteria.digest(listOf("test -f hello.txt", "echo second"))
        assertEquals(mapOf("gh:26" to (dispatched to "2")), frozenRows(), "frozen at the first dispatch\n$first")
        assertEquals(0, fixture.query("SELECT 1 FROM events WHERE kind = 'verdict'").size, first.toString())
        // The author edits the body before the retry.
        body = body("- [ ] `test -f hello.txt` passes.")
        val dueAt = Instant.parse(fixture.query("SELECT due_at FROM retry_states").single()["due_at"]!!)
        while (Clock.System.now() <= dueAt) Thread.sleep(100)

        val parked = fixture.loop("run", fixture.workflow.toString(), "--once", env = env)

        assertEquals(0, parked.exitCode, parked.toString())
        assertEquals(
            listOf("unverified"),
            fixture.query("SELECT reason FROM parked_issues WHERE issue_id = 'gh:26'").map { it["reason"] },
            parked.toString(),
        )
        assertEquals(0, fixture.query("SELECT 1 FROM events WHERE kind = 'check_started'").size, "no command ran")
        assertFalse("needs-review" in labels, "nothing was handed off")
        val trace = fixture.inProcess("trace", "26", "--workflow", fixture.workflow.toString(), env = env)
        val lines = trace.stdout.lines()
        assertContains(lines.line("acceptance_commands_changed", trace), "frozen=2 count=1")
        assertContains(lines.line("verdict", trace), "reason=\"acceptance commands changed\"")

        val changed = AcceptanceCriteria.digest(listOf("test -f hello.txt"))
        val shown = fixture.inProcess("resume", "26", "--workflow", fixture.workflow.toString(), env = env)

        assertEquals(6, shown.exitCode, shown.toString())
        assertContains(shown.stdout, "The list it parked on, $changed, holds:\n  1. test -f hello.txt\n")

        val resume = fixture.inProcess("resume", "26", "--workflow", fixture.workflow.toString(), "--accept-commands", changed, env = env)

        assertEquals(0, resume.exitCode, resume.toString())
        assertContains(resume.stdout, "Accepted the changed acceptance commands of Hello-World-26, checked from its next verification:\n")
        assertContains(resume.stdout, "  1. test -f hello.txt\n")
        assertEquals(mapOf("gh:26" to (AcceptanceCriteria.digest(listOf("test -f hello.txt")) to "1")), frozenRows())

        val verified = fixture.loop("run", fixture.workflow.toString(), "--once", env = env)

        assertEquals(0, verified.exitCode, verified.toString())
        assertEquals(1, fixture.query("SELECT 1 FROM events WHERE kind = 'check_started'").size, verified.toString())
        assertTrue("needs-review" in labels, "verified on the accepted list\n$verified")
    }

    @Test
    fun `a GitHub issue and a files issue with the same native id keep separate frozen lists`() {
        UnixSockets.assumeConnect()
        body = body("- [ ] `test -f hello.txt` passes.")
        fixture.issue("26", criteria = "- [ ] `test -f hello.txt` passes.\n- [ ] `echo files-issue` passes.")
        writeWorkflow(extra = "trackers:\n  - id: default\n    kind: files\n    required_labels: [ready-for-agent]\n", agents = 2)

        val run = fixture.loop("run", fixture.workflow.toString(), "--once", env = env)

        assertEquals(0, run.exitCode, run.toString())
        assertEquals(
            mapOf(
                "default:26" to (AcceptanceCriteria.digest(listOf("test -f hello.txt", "echo files-issue")) to "2"),
                "gh:26" to (AcceptanceCriteria.digest(listOf("test -f hello.txt")) to "1"),
            ),
            frozenRows(),
            run.toString(),
        )
        val verdicts = fixture.query("SELECT issue_id, data FROM events WHERE kind = 'verdict' ORDER BY issue_id")
        assertEquals(listOf("default:26", "gh:26"), verdicts.map { it["issue_id"] }, run.toString())
        assertTrue(verdicts.all { "\"verdict\":\"verified\"" in it["data"].orEmpty() }, verdicts.toString())
        assertEquals(3, fixture.query("SELECT 1 FROM events WHERE kind = 'check_started'").size, run.toString())
        assertEquals("review", fixture.stateOf("26"), run.toString())
        assertTrue("needs-review" in labels, run.toString())
    }

    @Test
    fun `a trusted comment holding an acceptance criteria section adds no command`() {
        UnixSockets.assumeConnect()
        body = body("- [ ] `test -f hello.txt` passes.")
        val injected = root.resolve("injected.txt")
        comments = listOf("## Acceptance criteria\n\n- [ ] `touch $injected` passes.\n")
        writeWorkflow()

        val run = fixture.loop("run", fixture.workflow.toString(), "--once", env = env)

        assertEquals(0, run.exitCode, run.toString())
        assertTrue("GET $repo/issues/26/comments" in requests, "the comment was read for the prompt\n$run")
        assertFalse(injected.exists(), "the comment's command never ran")
        assertEquals(mapOf("gh:26" to (AcceptanceCriteria.digest(listOf("test -f hello.txt")) to "1")), frozenRows(), run.toString())
        val checks = fixture.query("SELECT data FROM events WHERE kind = 'check_finished'")
        assertEquals(1, checks.size, run.toString())
        assertContains(checks.single()["data"].orEmpty(), "test -f hello.txt")
        val verdict = fixture.query("SELECT data FROM events WHERE kind = 'verdict'").single()["data"].orEmpty()
        assertContains(verdict, "\"verdict\":\"verified\"")
    }
}
