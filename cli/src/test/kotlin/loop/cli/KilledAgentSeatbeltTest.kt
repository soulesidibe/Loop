package loop.cli

import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.api.SandboxedCommand
import loop.core.sandbox.GitDenials
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What `loop run` does with the sandbox denials of an agent it kills, end to end with a sandbox plugin that denies the
 * agent one read. It starts no real Seatbelt: the name is for the macOS job of CI, since the paths of a sandboxed agent
 * need macOS.
 */
class KilledAgentSeatbeltTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root.toRealPath()) }
    private val started: Path get() = root.toRealPath().resolve("agent-started")

    @BeforeEach
    fun macOnly() = RealSeatbelt.require()

    /** A project whose agent never answers, in a sandbox that denied it a read of `~/.ssh` and takes [readMs] to say so. */
    private fun project(
        readMs: Long,
        stallMs: Long,
    ) {
        fixture.agentScript.writeText("#!/bin/sh\nIFS= read -r line\n: > '$started'\nsleep 300\n")
        fixture.agentScript.makeExecutable()
        PluginJars.buildSandbox(
            root.resolve("plugin-work").createDirectories(),
            fixture.loopHome.resolve("plugins").createDirectories(),
            "DenyingSandbox",
            "denying",
            fixture.agentScript,
            fixture.homeDir.resolve(".ssh/id_ed25519").toString(),
            readMs,
        )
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
            |  kind: denying
            |runner:
            |  kind: acp
            |runners:
            |  acp:
            |    command: ${fixture.agentScript}
            |    strict_mcp: false
            |    read_timeout_ms: 600000
            |codex:
            |  stall_timeout_ms: $stallMs
            |polling:
            |  interval_ms: 1000
            |---
            |Work on {{ issue.identifier }}
            |
            """.trimMargin(),
        )
        fixture.issue("t-1")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
    }

    /** `loop run` with a stand in `xcrun`: it asks for the simulators at its start, which these tests need none of. */
    private fun start(vararg args: String): LoopFixture.RunningLoop {
        val bin = root.resolve("stand-in").createDirectories()
        bin.resolve("xcrun").also {
            it.writeText("#!/bin/sh\necho '{\"devices\":{}}'\n")
            it.makeExecutable()
        }
        return fixture.start(
            "run",
            fixture.workflow.toString(),
            *args,
            env = mapOf("PATH" to "$bin:${System.getenv("PATH")}"),
            launcher = classpathLauncher(bin.resolve("loop")),
        )
    }

    /**
     * A `loop` launcher at [path] that runs the cli's main class from this test's classpath with the java running the
     * test, as the installed start script would, its `loop.launcher` property naming itself. The per push Seatbelt CI
     * job skips `installDist`, so this test never needs the installed launcher.
     */
    private fun classpathLauncher(path: Path): Path {
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val classpath = System.getProperty("java.class.path")
        path.writeText(
            "#!/bin/sh\nexec '$java' --enable-native-access=ALL-UNNAMED -XX:TieredStopAtLevel=1 -Dloop.launcher='$path' " +
                "-cp '$classpath' loop.cli.MainKt \"$@\"\n",
        )
        path.makeExecutable()
        return path
    }

    private fun events(kind: String): List<String> =
        fixture.query("SELECT data FROM events WHERE kind = '$kind' ORDER BY seq").map { it["data"].orEmpty() }

    @Test
    fun `a stalled agent that was denied a forbidden read is audited with it, and its issue parks`() {
        project(readMs = 0, stallMs = 2_000)

        val result = start("--once").await(240)

        assertTrue(started.exists(), "the agent never started\n$result")
        assertContains(events("sandbox_denied").joinToString(), ".ssh/id_ed25519", message = result.toString())
        assertEquals(emptyList(), events("sandbox_denials_incomplete"), result.toString())
        val parked = result.stderr.lines().single { "event=issue outcome=parked" in it }
        assertContains(parked, "park_reason=audit")
        assertContains(parked, ".ssh/id_ed25519")
    }

    @Test
    fun `the end of the reads at the shutdown ends those of Loop's own git too`() {
        project(readMs = 0, stallMs = 0)
        val asked = AtomicInteger()
        val slow =
            object : Sandbox {
                override val kind = "denying"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ) = object : SandboxedCommand {
                    override val argv = command.argv
                    override val environment = command.environment

                    override fun denials(): List<SandboxDenial> = emptyList<SandboxDenial>().also { asked.incrementAndGet() }
                }
            }
        val provider =
            object : SandboxProvider {
                override val kind = "denying"

                override fun create(): Sandbox = slow
            }
        val env = mapOf("PATH" to System.getenv("PATH"), "HOME" to fixture.homeDir.toString(), "LOOP_HOME" to fixture.loopHome.toString())
        val plugins = SandboxPlugins.of(listOf(PluginFolder.Found(provider, "denying"))).getOrThrow()
        val host =
            Host(
                env = env,
                launcherProperty = null,
                userHome = fixture.homeDir.toString(),
                sandboxes = Result.success(plugins),
            )
        val workflow = workflowLoader(env, fixture.homeDir, sandboxes = plugins).load(fixture.workflow).getOrThrow()
        val workspace = workflow.workspaceRoot.resolve("t-1").createDirectories()
        val recorded = mutableListOf<GitDenials>()
        val git = checkNotNull(gitSandboxFor(workflow, host) { recorded += it }).getOrThrow()

        host.denialReads.end()
        val wrap = git.wrap(SandboxCommand(listOf("git", "version"), workspace, env), workspace)
        wrap.ended(readDenials = true)
        wrap.close()

        assertEquals(0, asked.get(), "the read was started")
        assertContains(
            recorded
                .single()
                .gap
                ?.reason
                .orEmpty(),
            "Loop is stopping",
        )
    }

    @Test
    fun `SIGTERM while an agent is killed does not wait for its denials`() {
        project(readMs = 120_000, stallMs = 0)
        val running = start()
        try {
            val deadline = System.nanoTime() + 60_000_000_000
            while (!started.exists()) {
                if (System.nanoTime() > deadline || !running.process.isAlive) fail("the agent never started\n${running.stderrSoFar()}")
                Thread.sleep(50)
            }
            running.process.destroy()
            val result = running.await(40)

            // Exit 143 would say that the run was still waiting when its shutdown grace ended.
            assertEquals(0, result.exitCode, result.toString())
            assertContains(result.stderr, "reason=signal")
        } finally {
            running.process.descendants().forEach { it.destroyForcibly() }
            running.process.destroyForcibly()
        }
    }
}
