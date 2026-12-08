package loop.api

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The behavior every [SandboxProvider] must show (m5-18): it serves one kind, the command it wraps runs in its folder
 * with its environment, the profile reaches the sandbox, and the denials the sandbox recorded come back once the process
 * ended. A provider's test extends this class; the fake of the test fixtures runs it in `plugin-api`'s own tests, a real
 * provider on the system it serves (m5-38).
 */
public abstract class SandboxProviderContract {
    /** The provider under test. */
    protected abstract fun provider(): SandboxProvider

    /**
     * The profiles the provider's sandboxes got, in order, read from the fixture, never through the provider; null when
     * the fixture cannot tell, which skips that case.
     */
    protected open fun profilesSeen(): List<SandboxProfile>? = null

    /**
     * A command the sandbox denies something to when run in [workspace] under [profile], and the denials it must hand
     * back; null when the fixture has none, which skips that case.
     */
    protected open fun deniedProbe(workspace: Path): DeniedProbe? = null

    /** The profile each case wraps its command in: [workspace] writable, nothing else. */
    protected open fun profile(workspace: Path): SandboxProfile = SandboxProfile(writable = listOf(SandboxPath(workspace.toString())))

    /** A command the sandbox must deny, [argv], and the [denials] it must hand back after the process ended. */
    public data class DeniedProbe(
        public val argv: List<String>,
        public val denials: List<SandboxDenial>,
    )

    @Test
    public fun `the provider serves one kind, and its sandbox is of that kind`() {
        val provider = provider()

        assertTrue(provider.kind.isNotBlank(), "the provider serves a blank kind")
        assertNotEquals("none", provider.kind, "none is the kind of no sandbox, which no provider serves")
        assertEquals(provider.kind, provider.create().kind, "the sandbox is not of its provider's kind")
    }

    @Test
    public fun `the wrapped command runs in its folder with its environment`() {
        val workspace = workspace()
        val command =
            SandboxCommand(
                listOf("sh", "-c", "printf %s \"\$LOOP_CONTRACT_VALUE\" > out.txt"),
                workspace,
                mapOf("PATH" to "/usr/bin:/bin", "LOOP_CONTRACT_VALUE" to "ran"),
            )

        val exit = run(provider().create().wrap(command, profile(workspace)), workspace)

        assertEquals(0, exit, "the wrapped command failed")
        val out = workspace.resolve("out.txt")
        assertTrue(Files.isRegularFile(out), "the wrapped command did not run in its folder $workspace")
        assertEquals("ran", Files.readString(out), "the wrapped command did not get its environment")
    }

    @Test
    public fun `the profile reaches the sandbox`() {
        val workspace = workspace()
        val profile = profile(workspace).copy(deniedOperations = listOf("appleevent-send"))
        val sandbox = provider().create()

        sandbox.wrap(SandboxCommand(listOf("true"), workspace, mapOf("PATH" to "/usr/bin:/bin")), profile)

        val seen = profilesSeen()
        assumeTrue(seen != null, "the fixture cannot tell which profile its sandbox got")
        assertEquals(profile, seen!!.lastOrNull(), "the sandbox did not get the profile it was given")
    }

    @Test
    public fun `the denials come back once the process ended`() {
        val workspace = workspace()
        val probe = deniedProbe(workspace)
        assumeTrue(probe != null, "the fixture has no command the sandbox denies")
        val wrapped =
            provider().create().wrap(SandboxCommand(probe!!.argv, workspace, mapOf("PATH" to "/usr/bin:/bin")), profile(workspace))

        run(wrapped, workspace)

        val denials = wrapped.denials()
        assertTrue(denials.containsAll(probe.denials), "the sandbox handed back $denials, not ${probe.denials}")
    }

    @Test
    public fun `wrapping with recordDenials false runs the command and releases cleanly`() {
        val workspace = workspace()
        val command =
            SandboxCommand(
                listOf("sh", "-c", "printf %s \"\$LOOP_CONTRACT_VALUE\" > out.txt"),
                workspace,
                mapOf("PATH" to "/usr/bin:/bin", "LOOP_CONTRACT_VALUE" to "quiet"),
            )
        val wrapped = provider().create().wrap(command, profile(workspace), recordDenials = false)
        try {
            val exit = run(wrapped, workspace)
            assertEquals(0, exit, "the wrapped command failed")
            assertEquals("quiet", Files.readString(workspace.resolve("out.txt")))
        } finally {
            wrapped.release()
        }
    }

    private fun workspace(): Path = Files.createTempDirectory("loop-sandbox-contract").toRealPath()

    /** Runs [wrapped] in [cwd] to its end, with exactly its environment, and returns its exit code. */
    private fun run(
        wrapped: SandboxedCommand,
        cwd: Path,
    ): Int {
        val builder = ProcessBuilder(wrapped.argv).directory(cwd.toFile()).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            putAll(wrapped.environment)
        }
        val process = builder.start()
        process.outputStream.close()
        process.inputStream.readAllBytes()
        assertTrue(process.waitFor(RUN_SECONDS, TimeUnit.SECONDS), "the wrapped command did not end within $RUN_SECONDS seconds")
        return process.exitValue()
    }

    private companion object {
        const val RUN_SECONDS = 30L
    }
}
