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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-40: a check under a real `sandbox-exec`, its sandbox built the way `loop run` does ([checkSandboxFor]), with a
 * temporary `HOME`, never the owner's. Its `TMPDIR` is a `loop-check-` folder of `/private/tmp`, and it connects to a
 * Unix socket it binds there, as the tests of a build do. It cannot connect to a socket in its workspace, which it writes,
 * or in another check's temporary folder, both bound by this test outside the sandbox: the connect fails and the listener
 * accepts nothing. Read from the exit codes and the listeners, never the log. Skips off macOS and inside an outer sandbox,
 * like the other real Seatbelt cases. No keychain is made, read or listed.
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
    fun `a check's TMPDIR is a loop-check- folder of private tmp, and the check connects to a socket it binds there`() {
        val script =
            """
            case "${'$'}TMPDIR" in /private/tmp/loop-check-*) ;; *) echo "TMPDIR ${'$'}TMPDIR"; exit 3 ;; esac
            nc -lU "${'$'}TMPDIR/s.sock" > "${'$'}TMPDIR/got" &
            listener=${'$'}!
            i=0
            while [ ! -S "${'$'}TMPDIR/s.sock" ] && [ ${'$'}i -lt 200 ]; do sleep 0.05; i=${'$'}((i + 1)); done
            echo hello | nc -U "${'$'}TMPDIR/s.sock"
            sent=${'$'}?
            # A refused connect leaves the listener waiting: stop it, so the check fails at once rather than at its timeout.
            [ ${'$'}sent -eq 0 ] || kill ${'$'}listener
            wait ${'$'}listener
            echo "sent=${'$'}sent got=${'$'}(cat "${'$'}TMPDIR/got")"
            test ${'$'}sent -eq 0
            """.trimIndent()

        val result = check(script)

        assertTrue(result.passed, describe(result))
        assertTrue("sent=0 got=hello" in result.output, describe(result))
    }

    @Test
    fun `a check cannot connect to a socket in its workspace or in another check's temporary folder`() {
        val other = checks.newTemp().also { made.add(it) }
        val sockets = listOf(workspace.resolve("w.sock"), other.resolve("o.sock"))
        val listeners =
            sockets.map { socket ->
                ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
                    bind(UnixDomainSocketAddress.of(socket))
                    configureBlocking(false)
                }
            }
        try {
            val script = sockets.joinToString("\n") { "echo x | nc -U '$it'; echo \"${it.fileName}=${'$'}?\"" }

            val result = check(script)

            assertNull(result.couldNotRun, describe(result))
            assertTrue("w.sock=1" in result.output, "the check connected to a socket of its workspace: ${describe(result)}")
            assertTrue("o.sock=1" in result.output, "the check connected to another check's socket: ${describe(result)}")
            listeners.zip(sockets).forEach { (listener, socket) ->
                assertNull(listener.accept(), "$socket accepted a connection from the check: ${describe(result)}")
            }
        } finally {
            listeners.forEach { it.close() }
            sockets.forEach { Files.deleteIfExists(it) }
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
