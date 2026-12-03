package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * m5-20, story 155: `loop run` refuses `sandbox: { kind: seatbelt }` when the workflow's runner declares the `sandbox`
 * capability false, naming the runner (decided 2026-11-30). The capabilities are known only to the cli, which builds the
 * runner, so it hands them to the preflight. The `command` runner never runs in the sandbox. The platform is injected as
 * macOS, so the refusal is the runner's on any machine.
 */
class SandboxCapabilityRefusalTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** Makes the project a git repository, so the clone workspaces a sandbox needs pass their own check. */
    private fun gitInit() {
        val process =
            ProcessBuilder("git", "init", "-q")
                .directory(fixture.projectDir.toFile())
                .redirectErrorStream(true)
                .also { it.environment()["GIT_CONFIG_NOSYSTEM"] = "1" }
                .also { it.environment()["HOME"] = fixture.homeDir.toString() }
                .start()
        assertEquals(true, process.waitFor(30, TimeUnit.SECONDS), "git init ended")
        assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
    }

    @Test
    fun `loop run refuses kind seatbelt with the command runner, naming the runner`() {
        gitInit()
        fixture.writeWorkflow(git = "clone", sandbox = "seatbelt")
        fixture.issue("t-1")

        val run = fixture.inProcess("run", "--once", fixture.workflow.toString(), osName = "Mac OS X")

        assertNotEquals(0, run.exitCode, run.toString())
        assertContains(
            run.stderr,
            "sandbox.kind is seatbelt, and the command runner cannot run in the sandbox; " +
                "use a runner that can, or sandbox: { kind: none }",
        )
        assertEquals(0, fixture.agentCalls(), "nothing was dispatched")
    }
}
