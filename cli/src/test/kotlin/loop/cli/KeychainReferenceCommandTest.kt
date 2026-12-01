package loop.cli

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import loop.core.secrets.KeychainSecrets
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.zip.GZIPInputStream
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * m5-13, stories 147 and 148: a token written `keychain:<service>` in `WORKFLOW.md` is read by Loop host side, through
 * a fake `security` standing in for `/usr/bin/security`, so no shell variable holds it. `loop run` hands it to no child,
 * agent, check or hook, and redacts it in the event log; `loop approve`, `loop send-back` and `loop resume` read it the
 * same way, so the operator passes no token to them.
 */
class KeychainReferenceCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val value = "github_pat_m513Kc7ValueQ93xZ0vK2mN5"

    private val service = "loop-m513-token"

    /** Outside the project and the workspaces, where each child writes the environment it got. */
    private val dumps: Path by lazy { Files.createDirectories(root.resolve("dumps")) }

    private val securityCalls: Path by lazy { root.resolve("security-calls.log") }

    /** The fake `security`: it logs its arguments and answers the item [service] with [value], any other as missing. */
    private val security: Path by lazy {
        root.resolve("fake-security").also { script ->
            script.writeText(
                """
                |#!/bin/sh
                |echo "$*" >> "$securityCalls"
                |if [ "${'$'}3" = "$service" ]; then printf '%s\n' "$value"; exit 0; fi
                |echo "security: The specified item could not be found in the keychain." >&2
                |exit 44
                |
                """.trimMargin(),
            )
            script.setPosixFilePermissions(permissions("rwx------"))
        }
    }

    private val keychain: KeychainSecrets by lazy { KeychainSecrets(security = security, env = emptyMap()) }

    @Test
    fun `loop run hands a keychain token to no agent, check or hook, and redacts it in the event log`() {
        fixture.issue("n-1")
        fixture.writeWorkflow(
            extra =
                """
                |agent:
                |  max_turns: 1
                |hooks:
                |  after_create: env > "$dumps/hook.env"
                |kinds:
                |  code:
                |    verify:
                |      checks:
                |        - { type: command, run: "env > $dumps/check.env" }
                """.trimMargin(),
        )
        fixture.workflow.writeText(
            fixture.workflow.readText().replace("  kind: files\n", "  kind: files\n  provider:\n    token: keychain:$service\n"),
        )
        // The agent cannot know the value; it echoes it here only to prove the redactor learned it.
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |env > "$dumps/agent.env"
            |echo "agent stdout $value"
            |echo "hello" > hello.txt
            |loop tool move review
            |
            """.trimMargin(),
        )

        val result =
            fixture.loop(
                "run",
                fixture.workflow.toString(),
                "--once",
                properties = mapOf(Host.SECURITY_PROPERTY to security.toString()),
            )

        assertEquals(0, result.exitCode, result.toString())
        // The verified result waits for approval, so the check ran.
        assertContains(result.stderr, "n-1 needs you, approval_waiting")
        assertEquals(
            listOf("find-generic-password -s $service -w"),
            securityCalls
                .readText()
                .lines()
                .filter { it.isNotBlank() }
                .distinct(),
        )
        listOf("agent", "check", "hook").forEach { child ->
            val dump = dumps.resolve("$child.env")
            assertTrue(dump.exists(), "the $child did not run: $result")
            assertFalse(value in dump.readText(), "the $child's environment holds the value")
            assertFalse(service in dump.readText(), "the $child's environment names the Keychain item")
        }
        val lines = fixture.query("SELECT data FROM events WHERE kind = 'runner_output'").mapNotNull { it["data"] }
        assertTrue(lines.any { "agent stdout [redacted:keychain:$service]" in it }, lines.toString())
        // Every file under the loop home, the tool config snapshot and the attempt file included, read decompressed.
        val written = Files.walk(fixture.loopHome).use { paths -> paths.filter { it.isRegularFile() }.toList() }
        val texts =
            written.associate { it.toString() to String(decompressed(it), Charsets.ISO_8859_1) } +
                mapOf("stdout" to result.stdout, "stderr" to result.stderr)
        texts.forEach { (where, text) -> assertFalse(value.take(16) in text, "the value is in $where") }
    }

    @Test
    fun `loop run refuses a missing keychain item at preflight, naming the service`() {
        fixture.workflow.writeText(
            fixture.workflow.readText().replace("  kind: files\n", "  kind: files\n  provider:\n    token: keychain:loop-m513-absent\n"),
        )

        val result =
            fixture.loop("run", fixture.workflow.toString(), "--once", properties = mapOf(Host.SECURITY_PROPERTY to security.toString()))

        assertEquals(1, result.exitCode, result.toString())
        assertContains(result.stderr, "tracker.provider.token: the Keychain item loop-m513-absent is not in the Keychain")
    }

    // Story 148: the one off commands, on a github tracker whose token is a Keychain reference.

    private val recorded: Path =
        Path.of(System.getProperty("loop.githubRecorded") ?: fail("system property loop.githubRecorded is not set"))

    private val openIssues: Map<String, JsonObject> =
        Json
            .parseToJsonElement(recorded.resolve("open-issues-page-1.json").readText())
            .jsonArray
            .associate { (it as JsonObject).getValue("number").toString() to it }

    /** Every request the server got: its method, its path and its `Authorization` header. */
    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/api/") { exchange ->
                val path = exchange.requestURI.rawPath
                requests += "${exchange.requestMethod} $path ${exchange.requestHeaders.getFirst("Authorization")}"
                val number = Regex("/api/repos/octocat/Hello-World/issues/(\\d+)").matchEntire(path)?.groupValues?.get(1)
                val (status, body) =
                    openIssues[number]?.let { 200 to it.toString() }
                        ?: (404 to recorded.resolve("issue-not-found.json").readText())
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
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

    private fun githubProject() {
        fixture.workflow.writeText(
            "---\n" +
                "tracker:\n" +
                "  kind: github\n" +
                "  provider:\n" +
                "    repo: octocat/Hello-World\n" +
                "    token: keychain:$service\n" +
                "    api_url: $apiUrl\n" +
                "  required_labels: [ready-for-agent]\n" +
                "workspace:\n" +
                "  root: ./workspaces\n" +
                "runner:\n" +
                "  kind: command\n" +
                "runners:\n" +
                "  command:\n" +
                "    command: \"${fixture.agentScript.toAbsolutePath()}\"\n" +
                "---\n" +
                "Work on {{ issue.identifier }}\n",
        )
    }

    /** Runs [args] with no variable of the environment holding the token, and checks the tracker got it from the Keychain. */
    private fun assertReadsTheKeychain(vararg args: String) {
        githubProject()

        val result =
            fixture.inProcess(
                *args,
                "--workflow",
                fixture.workflow.toString(),
                env = mapOf("USER" to "soule"),
                keychain = keychain,
            )

        assertTrue(
            "GET /api/repos/octocat/Hello-World/issues/26 Bearer $value" in requests.toList(),
            "the tracker was not read with the Keychain value: ${requests.toList()}\n$result",
        )
        assertFalse("Keychain" in result.stderr, result.toString())
        assertFalse(value in result.stdout || value in result.stderr, "the value leaked\n$result")
        assertEquals(listOf("find-generic-password -s $service -w"), securityCalls.readText().lines().filter { it.isNotBlank() })
    }

    @Test
    fun `loop approve reads the keychain token with no token in its environment`() {
        assertReadsTheKeychain("approve", "26")
    }

    @Test
    fun `loop send-back reads the keychain token with no token in its environment`() {
        assertReadsTheKeychain("send-back", "26", "--reason", "redo it")
    }

    @Test
    fun `loop resume reads the keychain token with no token in its environment`() {
        assertReadsTheKeychain("resume", "26")
    }

    @Test
    fun `loop status never runs security, a read only command needs no secret`() {
        githubProject()

        val result = fixture.inProcess("status", fixture.workflow.toString(), keychain = keychain)

        assertEquals(0, result.exitCode, result.toString())
        assertFalse(securityCalls.exists(), "security ran for loop status")
        assertEquals(emptyList(), requests.toList())
    }

    private fun decompressed(file: Path): ByteArray =
        if (file.fileName.toString().endsWith(".gz")) {
            GZIPInputStream(Files.newInputStream(file)).use { it.readBytes() }
        } else {
            file.readBytes()
        }
}
