package loop.cli

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.core.secrets.KeychainSecrets
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.util.Collections
import java.util.zip.GZIPInputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    /** #196: with Loop's own keychain file at its default path, which the installed launcher reads. */
    private val fixture by lazy { LoopFixture(root).also { it.keychainFile } }

    /** Matches no token pattern of the redactor, so only a redactor that learned it from the Keychain hides it. */
    private val value = "m513-keychain-value-Q93xZ0vK2mN5"

    private val service = "loop-m513-token"

    /** Outside the project and the workspaces, where each child writes the environment it got. */
    private val dumps: Path by lazy { Files.createDirectories(root.resolve("dumps")) }

    private val securityCalls: Path by lazy { root.resolve("security-calls.log") }

    /** Loop-207: the unlocks of Loop's keychain file, which come before each read, logged apart from the reads. */
    private val unlockCalls: Path by lazy { root.resolve("unlock-calls.log") }

    /** Loop-161: an item whose value reads like a variable reference, ` $OTHER_VARIABLE` with a leading space. */
    private val dollarService = "loop-m513-dollar"

    /**
     * The fake `security`: it logs its arguments and answers the item [service] with [value], [dollarService] with
     * ` $OTHER_VARIABLE`, any other as missing. Loop-207: it unlocks any file with the empty password, logging that apart.
     */
    private val security: Path by lazy {
        root.resolve("fake-security").also { script ->
            script.writeText(
                """
                |#!/bin/sh
                |if [ "${'$'}1" = unlock-keychain ]; then echo "$*" >> "$unlockCalls"; exit 0; fi
                |echo "$*" >> "$securityCalls"
                |if [ "${'$'}3" = "$service" ]; then printf '%s\n' "$value"; exit 0; fi
                |if [ "${'$'}3" = "$dollarService" ]; then printf '%s\n' ' ${'$'}$OTHER_VARIABLE'; exit 0; fi
                |echo "security: The specified item could not be found in the keychain." >&2
                |exit 44
                |
                """.trimMargin(),
            )
            script.setPosixFilePermissions(permissions("rwx------"))
        }
    }

    /** #196: the arguments of a read of [service], from Loop's keychain file at its default path under the fixture's home. */
    private val securityCall: String by lazy { "find-generic-password -s $service -w ${fixture.keychainFile}" }

    private val keychain: KeychainSecrets by lazy { KeychainSecrets(security = security, env = emptyMap(), file = fixture.keychainFile) }

    @Test
    fun `loop run hands a keychain token to no agent, check or hook, and redacts it in the event log`() {
        fixture.issue("n-1")
        // The pull request token is a secret of every tracker, the files tracker's included; the delivery waits for approval.
        fixture.writeWorkflow(
            extra =
                """
                |agent:
                |  max_turns: 1
                |hooks:
                |  after_create: env > "$dumps/hook.env"
                |kinds:
                |  code:
                |    delivery:
                |      pull_request:
                |        repo: acme/widgets
                |        token: keychain:$service
                |        # m5-14: the value matches no token pattern of the redactor, so it keeps no GitHub prefix.
                |        allow_classic_token: true
                |        api_url: "$DEAD_API_URL"
                |    verify:
                |      checks:
                |        - { type: command, run: "env > $dumps/check.env" }
                """.trimMargin(),
        )
        cloneMode()
        // The agent cannot know the value; it echoes it here only to prove the redactor learned it.
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |env > "$dumps/agent.env"
            |echo "agent stdout $value"
            |echo "hello" > hello.txt
            |git add hello.txt
            |git -c user.name="Loop agent" -c user.email=agent@example.com commit -q -m "work on ${'$'}LOOP_ISSUE_IDENTIFIER"
            |mkdir -p .loop
            |echo '{ "status": "done", "summary": "done" }' > .loop/result.json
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
            listOf(securityCall),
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
        githubProject(token = "keychain:loop-m513-absent")

        val result =
            fixture.loop("run", fixture.workflow.toString(), "--once", properties = mapOf(Host.SECURITY_PROPERTY to security.toString()))

        assertEquals(1, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "tracker.provider.token: the Keychain item loop-m513-absent is not in Loop's keychain file ${fixture.keychainFile}",
        )
    }

    @Test
    fun `an existing keychain file LOOP_KEYCHAIN names reaches security as its last argument, unlocked first`() {
        githubProject(token = "keychain:loop-m513-absent")
        val named =
            root
                .resolve("elsewhere")
                .createDirectories()
                .resolve("named.keychain-db")
                .createFile()

        val result =
            fixture.loop(
                "run",
                fixture.workflow.toString(),
                "--once",
                env = mapOf("LOOP_KEYCHAIN" to named.toString()),
                properties = mapOf(Host.SECURITY_PROPERTY to security.toString()),
            )

        assertEquals(1, result.exitCode, result.toString())
        assertEquals(
            listOf("find-generic-password -s loop-m513-absent -w $named"),
            securityCalls.readText().lines().filter { it.isNotBlank() },
        )
        assertEquals(listOf("unlock-keychain -p  $named"), unlockCalls.readText().lines().filter { it.isNotBlank() })
        assertContains(result.stderr, "tracker.provider.token: the Keychain item loop-m513-absent is not in Loop's keychain file $named")
    }

    @Test
    fun `loop run refuses a relative LOOP_KEYCHAIN at preflight, never resolved against its folder, and runs no security`() {
        githubProject()
        fixture.projectDir
            .resolve("keys")
            .createDirectories()
            .resolve("loop.keychain-db")
            .createFile()

        val result =
            fixture.loop(
                "run",
                fixture.workflow.toString(),
                "--once",
                env = mapOf("LOOP_KEYCHAIN" to "keys/loop.keychain-db"),
                properties = mapOf(Host.SECURITY_PROPERTY to security.toString()),
            )

        assertEquals(1, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "tracker.provider.token: the Keychain item $service could not be read, LOOP_KEYCHAIN must be an absolute path, " +
                "got \"keys/loop.keychain-db\"",
        )
        assertFalse(securityCalls.exists() || unlockCalls.exists(), "security ran")
    }

    @Test
    fun `loop run refuses a missing keychain file at preflight, naming the path LOOP_KEYCHAIN gives, and runs no security`() {
        githubProject()
        val missing = root.resolve("elsewhere/loop.keychain-db")

        val result =
            fixture.loop(
                "run",
                fixture.workflow.toString(),
                "--once",
                env = mapOf("LOOP_KEYCHAIN" to missing.toString()),
                properties = mapOf(Host.SECURITY_PROPERTY to security.toString()),
            )

        assertEquals(1, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "tracker.provider.token: the Keychain item $service could not be read, Loop's keychain file $missing does not exist",
        )
        assertFalse(securityCalls.exists(), "security ran")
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

    private fun githubProject(
        repo: String = "octocat/Hello-World",
        token: String = "keychain:$service",
    ) {
        fixture.workflow.writeText(
            "---\n" +
                "tracker:\n" +
                "  kind: github\n" +
                "  provider:\n" +
                "    repo: $repo\n" +
                "    token: $token\n" +
                // m5-14: the value matches no token pattern of the redactor, so it keeps no GitHub prefix.
                "    allow_classic_token: true\n" +
                "    api_url: $apiUrl\n" +
                "  required_labels: [ready-for-agent]\n" +
                "workspace:\n" +
                "  root: ./workspaces\n" +
                "sandbox:\n" +
                "  kind: none\n" +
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
        assertEquals(listOf(securityCall), securityCalls.readText().lines().filter { it.isNotBlank() })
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
    fun `a keychain value that starts with a dollar is refused, never read as another variable`() {
        githubProject(token = "keychain:$dollarService")
        val other = "m513-other-variable-value-7Hq2"

        val result =
            fixture.inProcess(
                "approve",
                "26",
                "--workflow",
                fixture.workflow.toString(),
                env = mapOf(OTHER_VARIABLE to other),
                keychain = keychain,
            )

        assertEquals(1, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "tracker.provider.token: the Keychain item $dollarService starts with \$, which Loop does not read as a variable",
        )
        assertFalse("not set" in result.stderr, result.toString())
        assertEquals(emptyList(), requests.toList())
        assertFalse(other in result.stdout || other in result.stderr, result.toString())
    }

    @Test
    fun `loop status never runs security, a read only command needs no secret`() {
        githubProject()

        val result = fixture.inProcess("status", fixture.workflow.toString(), keychain = keychain)

        assertEquals(0, result.exitCode, result.toString())
        assertFalse(securityCalls.exists(), "security ran for loop status")
        assertEquals(emptyList(), requests.toList())
    }

    // Round 2 of the review: a value read by a load that then fails is redacted wherever the failure goes.

    @Test
    fun `a reference in a key the tracker does not declare a secret is never read, the tracker sees it as written`() {
        githubProject(repo = "keychain:loop-m513-repo")

        val result = fixture.inProcess("approve", "26", "--workflow", fixture.workflow.toString(), keychain = keychain)

        assertEquals(1, result.exitCode, result.toString())
        assertContains(result.stderr, "tracker.provider.repo must be owner/name, got \"keychain:loop-m513-repo\"")
        // The token, a declared secret, is read; repo is not.
        assertEquals(listOf(securityCall), securityCalls.readText().lines().filter { it.isNotBlank() })
    }

    @Test
    fun `a value read by a load that then fails is redacted in the output of loop approve`() {
        // The operator pasted the value in repo too: the tracker reads the token from the Keychain, then echoes repo.
        githubProject(repo = value)

        val result = fixture.inProcess("approve", "26", "--workflow", fixture.workflow.toString(), keychain = keychain)

        assertEquals(1, result.exitCode, result.toString())
        assertContains(result.stderr, "tracker.provider.repo must be owner/name, got \"[redacted:keychain:$service]\"")
        assertValueNowhere(result)
    }

    @Test
    fun `a value read by a load that then fails is redacted in the output and the files of loop run`() {
        githubProject(repo = value)

        val result =
            fixture.loop("run", fixture.workflow.toString(), "--once", properties = mapOf(Host.SECURITY_PROPERTY to security.toString()))

        assertEquals(1, result.exitCode, result.toString())
        assertContains(result.stderr, "got \"[redacted:keychain:$service]\"")
        assertValueNowhere(result)
    }

    @Test
    fun `a value first read by a reload that fails is redacted in every tick's lines, the log file and the events`() {
        fixture.writeWorkflow(extra = "agent:\n  max_turns: 1")
        val running = fixture.start("run", fixture.workflow.toString(), properties = mapOf(Host.SECURITY_PROPERTY to security.toString()))
        val result =
            try {
                awaitCondition("the first tick", running) { fixture.storeFile.exists() && preflights("ok") >= 1 }
                // The reload reads the pull request token from the Keychain, then fails on api_url, which echoes the value.
                fixture.writeWorkflow(
                    extra =
                        """
                        |agent:
                        |  max_turns: 1
                        |kinds:
                        |  code:
                        |    delivery:
                        |      pull_request:
                        |        repo: acme/widgets
                        |        token: keychain:$service
                        |        api_url: "$value"
                        |    verify:
                        |      checks: []
                        """.trimMargin(),
                )
                awaitCondition("two failed ticks", running) { preflights("failed") >= 2 }
                running
            } finally {
                // loop stop cannot load the invalid file, so the run is stopped by its process.
                running.process.descendants().forEach { it.destroyForcibly() }
                running.process.destroyForcibly()
            }.await(30)

        val rejected = fixture.query("SELECT data FROM events WHERE kind = 'config_reload_failed'").mapNotNull { it["data"] }
        assertEquals(1, rejected.size, rejected.toString())
        assertContains(rejected.single(), "[redacted:keychain:$service]")
        assertTrue(result.stderr.lines().count { "event=preflight" in it && "[redacted:keychain:$service]" in it } >= 2, result.toString())
        assertTrue(fixture.humanLog.exists(), "no log file")
        assertValueNowhere(result)
    }

    @Test
    fun `an exception during a load after a Keychain read is reported redacted`() {
        githubProject()
        val host =
            Host(
                env = mapOf("HOME" to fixture.homeDir.toString(), "LOOP_HOME" to fixture.loopHome.toString()),
                launcherProperty = null,
                userHome = fixture.homeDir.toString(),
                workingDir = fixture.projectDir,
                keychain = keychain,
            )
        val scope = RedactorScope(fallbackRedactor(host.rawEnv, host.keychain))

        val error =
            assertFailsWith<IllegalStateException> {
                host.openProject(fixture.workflow.toString(), Access.WRITE, scope) { loader, file ->
                    loader.load(file).getOrThrow()
                    error("a crash holding $value")
                }
            }

        assertEquals("a crash holding [redacted:keychain:$service]", scope.redactor.redact(error.message.orEmpty()))
    }

    @Test
    fun `a security that is not an absolute path is refused, never looked up on PATH`() {
        githubProject()

        val result =
            fixture.loop("run", fixture.workflow.toString(), "--once", properties = mapOf(Host.SECURITY_PROPERTY to "security"))

        assertEquals(1, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "tracker.provider.token: the Keychain item $service could not be read, security must be an absolute path, got \"security\"",
        )
    }

    /** `workspace.git: clone` in a git repository with an `origin` remote, which a pull request delivery's preflight needs. */
    private fun cloneMode() {
        fixture.workflow.writeText(fixture.workflow.readText().replace("  git: hooks\n", "  git: clone\n"))
        val repo = TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        repo.git("remote", "add", "origin", root.resolve("remote.git").toString())
    }

    private fun preflights(result: String): Int =
        if (!fixture.storeFile.exists()) {
            0
        } else {
            fixture
                .query("SELECT data FROM events WHERE kind = 'preflight'")
                .count { row ->
                    Json
                        .parseToJsonElement(row["data"] ?: "{}")
                        .jsonObject["result"]
                        ?.jsonPrimitive
                        ?.content == result
                }
        }

    /**
     * Polls [condition] for up to 60 seconds while [running] writes the store. A read of the store can meet the
     * run's write (SQLITE_BUSY) or a store whose tables are not created yet, so a [SQLException] counts as not yet
     * and the poll goes on; when the wait runs out, the failure names the last one, and a store error of its own last
     * read of the events is named in the message too.
     */
    private fun awaitCondition(
        what: String,
        running: LoopFixture.RunningLoop,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        var lastError: SQLException? = null
        while (System.nanoTime() < deadline) {
            try {
                if (condition()) return
            } catch (e: SQLException) {
                lastError = e
            }
            Thread.sleep(100)
        }
        running.process.descendants().forEach { it.destroyForcibly() }
        running.process.destroyForcibly()
        val result = running.await(30)
        // Loop-161: a store error here is reported in the message, so it never replaces the condition that failed.
        val events =
            try {
                if (fixture.storeFile.exists()) fixture.query("SELECT kind, data FROM events ORDER BY seq").joinToString("\n") else ""
            } catch (e: SQLException) {
                "the events could not be read: ${e.message}"
            }
        fail("$what never happened, last store error: ${lastError?.message}\n$result\n$events")
    }

    /** The value is in no output of [result] and no file under the loop home, the store, the log file and the attempt files included. */
    private fun assertValueNowhere(result: LoopResult) {
        val written =
            if (fixture.loopHome.exists()) {
                Files.walk(fixture.loopHome).use { paths -> paths.filter { it.isRegularFile() }.toList() }
            } else {
                emptyList()
            }
        val texts =
            written.associate { it.toString() to String(decompressed(it), Charsets.ISO_8859_1) } +
                mapOf("stdout" to result.stdout, "stderr" to result.stderr)
        texts.forEach { (where, text) -> assertFalse(value.take(16) in text, "the value is in $where:\n$text") }
    }

    private companion object {
        /** A loopback address nothing listens on, so the base fetch of a pull request delivery never leaves the machine. */
        const val DEAD_API_URL = "http://127.0.0.1:9/api"

        /** Loop-161: the variable the value of the item `loop-m513-dollar` names, set in the test's environment. */
        const val OTHER_VARIABLE = "LOOP_M513_OTHER"
    }

    private fun decompressed(file: Path): ByteArray =
        if (file.fileName.toString().endsWith(".gz")) {
            GZIPInputStream(Files.newInputStream(file)).use { it.readBytes() }
        } else {
            file.readBytes()
        }
}
