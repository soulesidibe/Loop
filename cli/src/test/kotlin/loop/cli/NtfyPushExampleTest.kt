package loop.cli

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * op-02, the example notice hook `docs/examples/notify/ntfy-push.sh`, run against a local stand in ntfy server: it
 * pushes the title, the body and the link of a notice, takes its token from `NTFY_TOKEN` or the Keychain item
 * `loop-ntfy` (a stand in `security`) and never from the script, and fails when the push fails.
 */
class NtfyPushExampleTest {
    @TempDir
    lateinit var root: Path

    private val script: Path =
        Path
            .of(System.getProperty("loop.rootWorkflow") ?: fail("system property loop.rootWorkflow is not set"))
            .parent
            .resolve("docs/examples/notify/ntfy-push.sh")

    private data class Push(
        val path: String,
        val title: String?,
        val click: String?,
        val authorization: String?,
        val body: String,
    )

    private val pushes: MutableList<Push> = Collections.synchronizedList(mutableListOf())

    /** The header names of each push, lower case, to see a header nobody asked for. */
    private val headerNames: MutableList<Set<String>> = Collections.synchronizedList(mutableListOf())

    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                val headers = exchange.requestHeaders
                headerNames += headers.keys.map { it.lowercase() }.toSet()
                pushes +=
                    Push(
                        path = exchange.requestURI.path,
                        title = headers.getFirst("Title"),
                        click = headers.getFirst("Click"),
                        authorization = headers.getFirst("Authorization"),
                        body = exchange.requestBody.readBytes().decodeToString(),
                    )
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            start()
        }

    private val topic = "http://127.0.0.1:${server.address.port}/loop-topic"

    @AfterEach
    fun stop() = server.stop(0)

    /** Runs the script as Loop runs a notice hook, with only the given variables and a PATH that may hold a stand in. */
    private fun push(
        args: List<String>,
        env: Map<String, String>,
        path: String = "/usr/bin:/bin",
    ): Int {
        val process =
            ProcessBuilder(listOf("sh", script.toString()) + args)
                .directory(root.toFile())
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment()["HOME"] = root.toString()
                    environment()["PATH"] = path
                    environment().putAll(env)
                }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(60, TimeUnit.SECONDS)) fail("the push never ended\n$output")
        return process.exitValue()
    }

    /** A stand in `security` that answers the item `loop-ntfy` with [answer], so no test reads a real Keychain. */
    private fun stubSecurity(answer: String): Path {
        val bin = root.resolve("bin").also { it.toFile().mkdirs() }
        bin.resolve("security").apply {
            writeText("#!/bin/sh\n[ \"$*\" = \"find-generic-password -s loop-ntfy -w\" ] || exit 44\n$answer\n")
            setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        }
        return bin
    }

    private val notice =
        mapOf(
            "LOOP_NOTICE_IDENTIFIER" to "Loop-259",
            "LOOP_NOTICE_EVENT" to "approval_waiting",
            "LOOP_NOTICE_REASON" to "verified, waits for approval",
            "LOOP_NOTICE_COMMAND" to "loop approve Loop-259",
        )

    @Test
    fun `pushes the notice with the token of NTFY_TOKEN and a link to the issue`() {
        val exit = push(listOf(topic, "https://github.com/o/r/issues/"), notice + ("NTFY_TOKEN" to "tk_env"))

        assertEquals(0, exit)
        assertEquals(
            listOf(
                Push(
                    path = "/loop-topic",
                    title = "Loop: Loop-259 approval_waiting",
                    click = "https://github.com/o/r/issues/259",
                    authorization = "Bearer tk_env",
                    body = "verified, waits for approval\nNext: loop approve Loop-259",
                ),
            ),
            pushes,
        )
    }

    @Test
    fun `takes the token from the Keychain item and links to the notice URL`() {
        val bin = stubSecurity("echo tk_keychain")
        val env = notice + ("LOOP_NOTICE_URL" to "https://github.com/o/r/pull/7")

        val exit = push(listOf(topic, "https://github.com/o/r/issues"), env, path = "$bin:/usr/bin:/bin")

        assertEquals(0, exit)
        assertEquals("Bearer tk_keychain", pushes.single().authorization)
        assertEquals("https://github.com/o/r/pull/7", pushes.single().click)
    }

    @Test
    fun `pushes with no token and no link when it has neither`() {
        val env = mapOf("LOOP_NOTICE_IDENTIFIER" to "bl-47", "LOOP_NOTICE_EVENT" to "question")
        val bin = stubSecurity("exit 44")

        val exit = push(listOf(topic), env, path = "$bin:/usr/bin:/bin")

        assertEquals(0, exit)
        assertNull(pushes.single().authorization)
        assertNull(pushes.single().click)
        assertEquals("Loop: bl-47 question", pushes.single().title)
    }

    @Test
    fun `links a GitHub issue of a project with several trackers by its issue id`() {
        val env =
            notice +
                mapOf("LOOP_NOTICE_ISSUE_ID" to "gh:259", "LOOP_NOTICE_IDENTIFIER" to "gh:Loop-259", "NTFY_TOKEN" to "tk_env")

        val exit = push(listOf(topic, "https://github.com/o/r/issues"), env)

        assertEquals(0, exit)
        assertEquals("https://github.com/o/r/issues/259", pushes.single().click)
    }

    @Test
    fun `never links an issue of another tracker to a GitHub issue of the same number`() {
        val cases =
            listOf(
                mapOf("LOOP_NOTICE_ISSUE_ID" to "default:bl-47", "LOOP_NOTICE_IDENTIFIER" to "default:bl-47"),
                mapOf("LOOP_NOTICE_ISSUE_ID" to "bl-47", "LOOP_NOTICE_IDENTIFIER" to "bl-47"),
                mapOf("LOOP_NOTICE_IDENTIFIER" to "default:bl-47"),
            )

        for (case in cases) {
            val exit = push(listOf(topic, "https://github.com/o/r/issues"), notice + case + ("NTFY_TOKEN" to "tk_env"))

            assertEquals(0, exit, "$case")
        }
        assertEquals(listOf(null, null, null), pushes.map { it.click })
    }

    @Test
    fun `sends a reason that starts with an at sign as text, never a file`() {
        val secret = root.resolve("secret.txt").apply { writeText("the secret") }
        val withCommand = notice + mapOf("LOOP_NOTICE_REASON" to "@$secret", "NTFY_TOKEN" to "tk_env")
        val reasonOnly = withCommand - "LOOP_NOTICE_COMMAND"

        assertEquals(0, push(listOf(topic), withCommand))
        assertEquals(0, push(listOf(topic), reasonOnly))

        assertEquals(listOf("@$secret\nNext: loop approve Loop-259", "@$secret"), pushes.map { it.body })
    }

    @Test
    fun `starts the body with the next command when the reason is empty`() {
        val env = notice + mapOf("LOOP_NOTICE_REASON" to "", "NTFY_TOKEN" to "tk_env")

        val exit = push(listOf(topic), env)

        assertEquals(0, exit)
        assertEquals("Next: loop approve Loop-259", pushes.single().body)
    }

    @Test
    fun `a token cannot add curl directives or headers`() {
        val other = "http://127.0.0.1:${server.address.port}/other-topic"
        val token = "tk\"\nheader = \"X-Injected: 1\"\r\nurl = \"$other\""

        val exit = push(listOf(topic), notice + ("NTFY_TOKEN" to token))

        assertEquals(0, exit)
        assertEquals("/loop-topic", pushes.single().path)
        assertFalse("x-injected" in headerNames.single())
        assertEquals("Bearer tk\"header = \"X-Injected: 1\"url = \"$other\"", pushes.single().authorization)
    }

    @Test
    fun `sends a token with backslashes and quotes as written`() {
        val bin = stubSecurity("printf '%s\\n' 'a\\\"b\\\\'")

        val exit = push(listOf(topic), notice, path = "$bin:/usr/bin:/bin")

        assertEquals(0, exit)
        assertEquals("Bearer a\\\"b\\\\", pushes.single().authorization)
    }

    @Test
    fun `fails and sends nothing when the Keychain is locked or denies the item`() {
        val bin = stubSecurity("echo 'User interaction is not allowed.' >&2; exit 36")

        val exit = push(listOf(topic), notice, path = "$bin:/usr/bin:/bin")

        assertNotEquals(0, exit)
        assertEquals(emptyList(), pushes)
    }

    @Test
    fun `fails when the push fails`() {
        val closedPort = ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }

        val bin = stubSecurity("exit 44")

        val exit = push(listOf("http://127.0.0.1:$closedPort/loop-topic"), notice, path = "$bin:/usr/bin:/bin")

        assertNotEquals(0, exit)
    }

    @Test
    fun `holds no token and hands it to curl on stdin, never as an argument`() {
        val text = script.readText()

        assertFalse(Regex("tk_[A-Za-z0-9]").containsMatchIn(text))
        assertContains(text, "--config -")
        assertContains(text, "security find-generic-password -s loop-ntfy -w")
    }
}
