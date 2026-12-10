package loop.sandbox.seatbelt

import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gh:334: a silent denial under a real `sandbox-exec`, through the provider and its denials read from the unified log.
 * Each case holds a reported control in the same process, so a missing silent denial is no lost log line: the controls
 * are read back, and [loop.api.SandboxedCommand.denials] returns with no incomplete read. Skips off macOS and inside an
 * outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set ([RealSeatbelt]).
 */
@ExtendWith(FailuresOnConsole::class)
class SilentDenialSeatbeltTest {
    @BeforeEach
    fun realSeatbelt() = RealSeatbelt.require()

    private val workspace: Path = Files.createTempDirectory("silent-workspace").toRealPath()

    /** Runs [argv] in the workspace under [profile], and hands back its output, standard error included, and its denials. */
    private fun run(
        argv: List<String>,
        profile: SandboxProfile,
    ): Pair<String, List<SandboxDenial>> {
        val wrapped =
            SeatbeltProvider().create().wrap(SandboxCommand(argv, workspace, mapOf("PATH" to "/usr/bin:/bin")), profile)
        val process =
            ProcessBuilder(wrapped.argv)
                .directory(workspace.toFile())
                .redirectErrorStream(true)
                .also {
                    it.environment().clear()
                    it.environment().putAll(wrapped.environment)
                }.start()
        val output = process.inputStream.readAllBytes().decodeToString()
        process.waitFor()
        // Throws IncompleteDenialsException, failing the case, when the read is incomplete.
        return output to wrapped.denials()
    }

    @Test
    fun `a silent path is blocked and not reported, a path both silent and secret is blocked and still reported`() {
        val closed = Files.createTempDirectory("silent-closed").toRealPath()
        val names = listOf("controlA", "silent", "silentAndSecret", "controlB")
        val (controlA, silent, silentAndSecret, controlB) =
            names.map { closed.resolve(it).also { file -> file.writeText(CONTENT) } }
        val profile =
            SandboxProfile(
                writable = listOf(SandboxPath(workspace.toString())),
                closed = listOf(SandboxPath(closed.toString())),
                secrets = listOf(SandboxPath(silentAndSecret.toString(), Match.Literal)),
                silentRead = listOf(SandboxPath(silent.toString(), Match.Literal), SandboxPath(silentAndSecret.toString(), Match.Literal)),
            )
        val script = listOf(controlA, silent, silentAndSecret, controlB).joinToString("; ") { "cat '$it'" } + "; exit 0"

        val controls = listOf(controlA, controlB, silentAndSecret).map { it.toString() }
        val (output, denials) =
            runUntilReported(listOf("/bin/sh", "-c", script), profile) { found ->
                val targets = found.map { it.target }
                controls.all { it in targets }
            }

        assertEquals(4, Regex("Operation not permitted").findAll(output).count(), output)
        assertTrue(CONTENT !in output, "a blocked file was read: $output")
        val targets = denials.map { it.target }
        controls.forEach { assertTrue(it in targets, "$it is not reported in $denials") }
        assertTrue(silent.toString() !in targets, "the silent path is reported: $denials")
    }

    @Test
    fun `a silent mach service lookup is refused and not reported, another lookup still is`() {
        val profile =
            SandboxProfile(
                writable = listOf(SandboxPath(workspace.toString())),
                silentMachServices = listOf(LIBINFO),
            )

        val (_, denials) = runUntilReported(ID, profile) { NOTIFICATION_CENTER in lookups(it) }

        val lookups = lookups(denials)
        assertTrue(NOTIFICATION_CENTER in lookups, "the control lookup is not reported: $denials")
        assertTrue(lookups.none { LIBINFO in it }, "the silent lookup is reported: $denials")

        // The same command with libinfo not silent proves `id` looks it up on this macOS, so the absence above is not vacuous.
        val reported = SandboxProfile(writable = listOf(SandboxPath(workspace.toString())))
        val (_, reportedDenials) = runUntilReported(ID, reported) { found -> lookups(found).any { LIBINFO in it } }
        assertTrue(lookups(reportedDenials).any { LIBINFO in it }, "id did not look up libinfo, or it is not reported: $reportedDenials")
    }

    private fun lookups(denials: List<SandboxDenial>): List<String> = denials.filter { it.operation == "mach-lookup" }.map { it.target }

    /**
     * Runs [argv], and again at most [MAX_RERUNS] times while [controlsReported] is false: the unified log is best effort
     * and can lose a line. Only a missing reported control triggers a rerun, never the absence of a silent path.
     */
    private fun runUntilReported(
        argv: List<String>,
        profile: SandboxProfile,
        controlsReported: (List<SandboxDenial>) -> Boolean,
    ): Pair<String, List<SandboxDenial>> {
        var result = run(argv, profile)
        var reruns = 0
        while (!controlsReported(result.second) && reruns < MAX_RERUNS) {
            result = run(argv, profile)
            reruns++
        }
        return result
    }

    private companion object {
        const val MAX_RERUNS = 2
        val ID = listOf("/usr/bin/id", "-un")
        const val CONTENT = "not for the sandbox"
        const val LIBINFO = "com.apple.system.opendirectoryd.libinfo"
        const val NOTIFICATION_CENTER = "com.apple.system.notification_center"
    }
}
