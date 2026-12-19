package loop.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.testing.test
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * r1-08: `loop init --yes` in a fresh Gradle project with a GitHub remote, then `loop run --once` through the installed
 * launcher, dispatches a `ready-for-agent` issue. Only what this machine cannot give is stood in for: the GitHub API is
 * a loopback server serving the responses recorded from `octocat/Hello-World` (`api_url` added), and the agent is a
 * script (the `command` runner in place of the CLI). The tracker, the workspace, the sandbox, the kinds, the delivery
 * and the prompt stay as `loop init` wrote them, with the `$NAME` token of the Linux file, set in the run's env.
 */
class InitRunCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val token = "github_pat_r108InitRunToken0123456789abcdefgh"

    private val recorded: Path =
        Path.of(System.getProperty("loop.githubRecorded") ?: fail("system property loop.githubRecorded is not set"))

    private val openIssues: List<JsonObject> =
        Json
            .parseToJsonElement(recorded.resolve("open-issues-page-1.json").readText())
            .jsonArray
            .map { it as JsonObject }

    /** An open issue labeled `ready-for-agent`, by the repository's owner, with no comment. */
    private fun routed(issue: JsonObject): JsonObject =
        JsonObject(
            issue +
                mapOf(
                    "labels" to JsonArray(listOf(JsonObject(mapOf("name" to JsonPrimitive("ready-for-agent"))))),
                    "comments" to JsonPrimitive(0),
                    "author_association" to JsonPrimitive("OWNER"),
                ),
        )

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/api/") { exchange ->
                val path = exchange.requestURI.rawPath
                val query = exchange.requestURI.rawQuery.orEmpty()
                val repo = "/api/repos/octocat/Hello-World"
                val number = Regex("$repo/issues/(\\d+)").matchEntire(path)?.groupValues?.get(1)
                val (status, body) =
                    when {
                        exchange.requestMethod != "GET" -> 201 to "{}"
                        path == "$repo/issues" && "state=open" in query -> 200 to JsonArray(openIssues.map(::routed)).toString()
                        path == "$repo/issues" -> 200 to "[]"
                        path.endsWith("/comments") -> 200 to "[]"
                        number != null ->
                            openIssues.firstOrNull { it["number"].toString() == number }?.let { 200 to routed(it).toString() }
                                ?: (404 to recorded.resolve("issue-not-found.json").readText())
                        path == repo -> 200 to recorded.resolve("repository.json").readText()
                        else -> 404 to recorded.resolve("issue-not-found.json").readText()
                    }
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                exchange.responseHeaders.add("x-ratelimit-limit", "60")
                exchange.responseHeaders.add("x-ratelimit-remaining", "56")
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    private val apiUrl: String get() = "http://${server.address.address.hostAddress}:${server.address.port}/api"

    @Test
    fun `loop init --yes in a Gradle project with a GitHub remote, then loop run --once, dispatches a ready-for-agent issue`() {
        val project = fixture.projectDir
        // A fresh Gradle project: the fixture's own workflow and issue folder go.
        fixture.workflow.deleteIfExists()
        fixture.issuesDir.deleteIfExists()
        project.resolve("settings.gradle.kts").writeText("rootProject.name = \"hello-world\"\n")
        project.resolve("gradlew").writeText("#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(project.resolve("gradlew"), PosixFilePermissions.fromString("rwxr-xr-x"))
        val repo = TestRepo(project, fixture.homeDir).init(seed = false)
        repo.git("remote", "add", "origin", "git@github.com:octocat/Hello-World.git")
        val env = repo.env + mapOf("PATH" to (System.getenv("PATH") ?: "/usr/bin:/bin"), "LOOP_HOME" to fixture.loopHome.toString())
        val host = Host(env = env, launcherProperty = null, userHome = fixture.homeDir.toString(), workingDir = project, osName = "Linux")

        val init = InitCommand(host, tool = { null }, doctor = { DoctorStandIn() }).test(listOf("--yes"))

        assertEquals(0, init.statusCode, init.output)
        val written = fixture.workflow.readText()
        assertContains(written, "    repo: octocat/Hello-World\n")
        assertContains(written, """- { type: command, run: "./gradlew build" }""")
        val runner = "runner:\n  kind: claude-code\nrunners:\n  claude-code:\n    command: claude\n"
        assertContains(written, runner)
        // The stand ins: the loopback API and a script for the agent.
        fixture.agentScript.writeText(
            "#!/bin/sh\nset -e\necho \"hello from \$LOOP_ISSUE_IDENTIFIER\" > hello.txt\necho \"\$LOOP_ISSUE_ID\" >> \"${fixture.agentCallsFile}\"\n",
        )
        fixture.workflow.writeText(
            written
                .replace("    repo: octocat/Hello-World\n", "    repo: octocat/Hello-World\n    api_url: $apiUrl\n")
                .replace(runner, "runner:\n  kind: command\nrunners:\n  command:\n    command: \"${fixture.agentScript}\"\n"),
        )

        val result = fixture.loop("run", "--once", env = mapOf("GITHUB_TOKEN" to token))

        assertEquals(0, result.exitCode, result.toString())
        // The oldest open issue goes first, in a clone beside the project, as loop init set the workspace root. The stub
        // never hands off, so its one attempt runs every turn of max_turns.
        assertEquals(setOf("26"), fixture.agentCallsFile.readLines().toSet(), result.toString())
        assertContains(result.stdout, "1 attempt, 0 succeeded, 1 with no handoff, 0 failed.")
        val hello = root.resolve("project-workspaces/Hello-World-26/hello.txt")
        assertEquals("hello from Hello-World-26", hello.readText().trim(), result.toString())
        val dispatched = fixture.query("SELECT issue_id FROM events WHERE kind = 'attempt_started'")
        assertEquals(listOf("default:26"), dispatched.map { it["issue_id"] })
        assertTrue(token !in result.stdout && token !in result.stderr, "the token leaked\n$result")
    }

    private class DoctorStandIn : com.github.ajalt.clikt.core.CliktCommand(name = "doctor") {
        private val path by argument()

        override fun run() = echo("doctor checked $path")
    }
}
