package loop.cli

import kotlinx.coroutines.runBlocking
import loop.core.sandbox.CheckSandbox
import loop.core.verify.CheckProcess
import loop.core.verify.CheckResult
import loop.core.verify.CoreCheckRunner
import loop.core.workflow.CheckConfig
import loop.runner.claudecode.PreflightResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-40: a check under a real `sandbox-exec`, its sandbox built the way `loop run` does ([checkSandboxFor]), with a
 * temporary `HOME`, never the owner's. Its `TMPDIR` is a `loop-check-` folder of `/private/tmp`, and it connects to no
 * Unix socket: not one it binds there itself, not one in its workspace or in another check's temporary folder, and not
 * one of an outside listener it moves into its `TMPDIR`, alone or inside a folder, since Seatbelt matches a socket by its
 * path at connect time and a rename keeps the listener. Its own `TMPDIR` is pinned, so it cannot swap it for another
 * folder. The outside sockets are bound by this test outside the sandbox: the connect fails and no listener accepts.
 * Read from the exit codes and the listeners, never the log. Skips off macOS and inside an outer sandbox, like the other
 * real Seatbelt cases. No keychain is made, read or listed.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class CheckSocketSeatbeltTest {
    private lateinit var root: Path
    private lateinit var workspace: Path
    private lateinit var checks: CheckSandbox
    private lateinit var runner: CoreCheckRunner
    private lateinit var env: Map<String, String>
    private lateinit var logHold: RealSeatbelt.LogHold
    private val made = mutableListOf<Path>()

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(CheckSocketSeatbeltTest::class.java)
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "check-socket-probe-").toRealPath()
        val home = root.resolve("home").createDirectories()
        val project = root.resolve("project").createDirectories()
        workspace = project.resolve("workspaces/Probe-1").createDirectories()
        val file =
            project.resolve("WORKFLOW.md").also {
                it.writeText(
                    """
                    |---
                    |tracker:
                    |  kind: files
                    |workspace:
                    |  root: ./workspaces
                    |  git: clone
                    |runner:
                    |  kind: command
                    |runners:
                    |  command:
                    |    command: ./agent.sh
                    |sandbox:
                    |  kind: seatbelt
                    |---
                    |Work on {{ issue.identifier }}
                    """.trimMargin(),
                )
            }
        val user = System.getProperty("user.name")
        env =
            mapOf(
                "HOME" to home.toString(),
                "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin",
                "LOOP_HOME" to home.resolve(".loop").toString(),
                "USER" to user,
                "LOGNAME" to user,
                "LANG" to "en_US.UTF-8",
            )
        val host = Host(env = env, launcherProperty = null, userHome = home.toString(), runnerPreflight = { PreflightResult() })
        val workflow = host.workflowLoader().load(file).getOrThrow()
        checks = checkNotNull(checkSandboxFor(workflow, host)).getOrThrow()
        runner = CoreCheckRunner(sandbox = Result.success(checks))
    }

    @AfterAll
    fun tearDown() {
        try {
            made.forEach { it.toFile().deleteRecursively() }
            if (::root.isInitialized) root.toFile().deleteRecursively()
        } finally {
            if (::logHold.isInitialized) logHold.release()
        }
    }

    @Test
    fun `a check's TMPDIR is a loop-check- folder of private tmp, and the check cannot connect to a socket it binds there`() {
        val script =
            """
            case "${'$'}TMPDIR" in /private/tmp/loop-check-*) ;; *) echo "TMPDIR ${'$'}TMPDIR"; exit 3 ;; esac
            nc -lU "${'$'}TMPDIR/s.sock" > "${'$'}TMPDIR/got" &
            listener=${'$'}!
            i=0
            while [ ! -S "${'$'}TMPDIR/s.sock" ] && [ ${'$'}i -lt 200 ]; do sleep 0.05; i=${'$'}((i + 1)); done
            [ -S "${'$'}TMPDIR/s.sock" ] && echo bound
            echo hello | nc -w 2 -U "${'$'}TMPDIR/s.sock"
            sent=${'$'}?
            # A refused connect leaves the listener waiting: stop it, so the check ends at once rather than at its timeout.
            kill ${'$'}listener 2>/dev/null
            wait ${'$'}listener
            echo "sent=${'$'}sent got=${'$'}(cat "${'$'}TMPDIR/got")."
            """.trimIndent()

        val result = check(script)

        assertTrue(result.passed, describe(result))
        assertTrue("bound" in result.output, "the check could not bind its socket, so the connect was never tried: ${describe(result)}")
        assertTrue("got=." in result.output, "the check's own socket received data: ${describe(result)}")
        assertFalse("sent=0" in result.output, "the check connected to its own socket: ${describe(result)}")
    }

    @Test
    fun `a check cannot connect to a socket in its workspace or in another check's temporary folder`() {
        val other = checks.newTemp().also { made.add(it) }
        val sockets = listOf(workspace.resolve("w.sock"), other.resolve("o.sock"))
        val listeners = sockets.map(::listen)
        try {
            val script = sockets.joinToString("\n") { "echo x | nc -w 2 -U '$it'; echo \"${it.fileName}=${'$'}?\"" }

            val result = check(script)

            assertNull(result.couldNotRun, describe(result))
            assertTrue("w.sock=1" in result.output, "the check connected to a socket of its workspace: ${describe(result)}")
            assertTrue("o.sock=1" in result.output, "the check connected to another check's socket: ${describe(result)}")
            assertNoneAccepted(listeners, result)
        } finally {
            listeners.forEach { it.close() }
            sockets.forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `a check cannot connect to an outside socket it moves into its TMPDIR, alone or inside a folder`() {
        val moved = workspace.resolve("m.sock")
        val folder = workspace.resolve("md").createDirectories()
        val inFolder = folder.resolve("in.sock")
        val listeners = listOf(moved, inFolder).map(::listen)
        try {
            val script =
                """
                mv '$moved' "${'$'}TMPDIR/m.sock"; echo "moved socket=${'$'}?"
                mv '$folder' "${'$'}TMPDIR/md"; echo "moved folder=${'$'}?"
                echo x | nc -w 2 -U "${'$'}TMPDIR/m.sock"; echo "m.sock=${'$'}?"
                echo x | nc -w 2 -U "${'$'}TMPDIR/md/in.sock"; echo "in.sock=${'$'}?"
                """.trimIndent()

            val result = check(script)

            assertNull(result.couldNotRun, describe(result))
            assertTrue("moved socket=0" in result.output, "the check could not move the socket, so nothing was tried: ${describe(result)}")
            assertTrue("moved folder=0" in result.output, "the check could not move the folder, so nothing was tried: ${describe(result)}")
            assertTrue("m.sock=1" in result.output, "the check connected to a socket it moved in: ${describe(result)}")
            assertTrue("in.sock=1" in result.output, "the check connected to a socket in a folder it moved in: ${describe(result)}")
            assertNoneAccepted(listeners, result)
        } finally {
            listeners.forEach { it.close() }
        }
    }

    @Test
    fun `a check cannot move its TMPDIR away and swap in a folder holding an outside socket`() {
        val scratch = workspace.resolve(".scratch").createDirectories()
        val folder = workspace.resolve("sd").createDirectories()
        val listeners = listOf(listen(folder.resolve("in.sock")))
        try {
            val script =
                """
                mv "${'$'}TMPDIR" '${scratch.resolve("old")}'; echo "moved away=${'$'}?"
                mv '$folder' "${'$'}TMPDIR"; echo "moved in=${'$'}?"
                echo x | nc -w 2 -U "${'$'}TMPDIR/in.sock"; echo "swapped=${'$'}?"
                echo x | nc -w 2 -U "${'$'}TMPDIR/sd/in.sock"; echo "inside=${'$'}?"
                """.trimIndent()

            val result = check(script)

            assertNull(result.couldNotRun, describe(result))
            assertFalse("moved away=0" in result.output, "the check moved its pinned TMPDIR away: ${describe(result)}")
            assertTrue("moved in=0" in result.output, "the folder never reached the check's TMPDIR: ${describe(result)}")
            assertTrue("swapped=1" in result.output, "the check connected through a swapped TMPDIR: ${describe(result)}")
            assertTrue("inside=1" in result.output, "the check connected to a socket in a folder it moved in: ${describe(result)}")
            assertNoneAccepted(listeners, result)
        } finally {
            listeners.forEach { it.close() }
        }
    }

    /** A listener on a Unix socket at [socket], bound outside the sandbox, that never blocks on accept. */
    private fun listen(socket: Path): ServerSocketChannel =
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socket))
            configureBlocking(false)
        }

    private fun assertNoneAccepted(
        listeners: List<ServerSocketChannel>,
        result: CheckResult,
    ) {
        listeners.forEach { listener ->
            assertNull(listener.accept(), "${listener.localAddress} accepted a connection from the check: ${describe(result)}")
        }
    }

    private fun check(script: String): CheckResult {
        val result = runBlocking { runner.run(CheckConfig.Command(script, timeoutMs = TIMEOUT_MS), workspace, env, CheckProcess.CHECK) }
        println("check: $script\n  ${describe(result)}")
        return result
    }

    private fun describe(result: CheckResult): String =
        "exit ${result.exitCode}, could not run: ${result.couldNotRun}, output: ${result.output.take(MAX_SHOWN)}, " +
            "denials: ${result.sandbox?.denials.orEmpty().take(MAX_DENIALS_SHOWN).joinToString("; ") { "${it.operation} ${it.target}" }}"

    private companion object {
        const val TIMEOUT_MS = 60_000L
        const val MAX_SHOWN = 2_000
        const val MAX_DENIALS_SHOWN = 20
    }
}
