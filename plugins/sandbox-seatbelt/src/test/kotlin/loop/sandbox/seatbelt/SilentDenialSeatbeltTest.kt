package loop.sandbox.seatbelt

import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * gh:334: a silent denial under a real `sandbox-exec`, through the provider and its denials read from the unified log.
 * Each case holds a reported control in the same process, so a missing silent denial is no lost log line: the controls
 * are read back, and [loop.api.SandboxedCommand.denials] returns with no incomplete read. Skips off macOS and inside an
 * outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set ([RealSeatbelt]).
 */
@ExtendWith(FailuresOnConsole::class)
class SilentDenialSeatbeltTest {
    private lateinit var workspace: Path
    private lateinit var closed: Path

    /** Skips before any folder is made; the folders are made only for a case that runs. */
    @BeforeEach
    fun realSeatbelt() {
        RealSeatbelt.require()
        workspace = Files.createTempDirectory("silent-workspace").toRealPath()
        closed = Files.createTempDirectory("silent-closed").toRealPath()
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterEach
    fun cleanUp() {
        if (::workspace.isInitialized) workspace.deleteRecursively()
        if (::closed.isInitialized) closed.deleteRecursively()
    }

    /**
     * Runs [argv] in the workspace under [profile], and hands back its output, standard error included, and its denials.
     * The process is stopped past [TIMEOUT_SECONDS], failing the case, and the wrap is released whatever happens.
     */
    private fun run(
        argv: List<String>,
        profile: SandboxProfile,
    ): Pair<String, List<SandboxDenial>> {
        val wrapped =
            SeatbeltProvider().create().wrap(SandboxCommand(argv, workspace, mapOf("PATH" to "/usr/bin:/bin")), profile)
        // The output goes to a file, so a full pipe can never hold the process while the case waits for it.
        val log = Files.createTempFile(workspace, "output", ".txt")
        try {
            val process =
                ProcessBuilder(wrapped.argv)
                    .directory(workspace.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .also {
                        it.environment().clear()
                        it.environment().putAll(wrapped.environment)
                    }.start()
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(STOP_SECONDS, TimeUnit.SECONDS)
                throw AssertionError("$argv did not end within $TIMEOUT_SECONDS seconds")
            }
            val output = log.readText()
            // Throws IncompleteDenialsException, failing the case, when the read is incomplete.
            return output to wrapped.denials()
        } finally {
            wrapped.release()
        }
    }

    @Test
    fun `a silent path is blocked and not reported, a path both silent and secret is blocked and still reported`() {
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
    fun `a denial after a silent one in the same process is still reported`() {
        // Review of #338: on macOS 26 git's reported write of a ref lock went missing, and git reads its silent
        // .CFUserTextEncoding first. `read` and `echo` are builtins of the shell, so both are one process's own.
        val silent = closed.resolve("silent").also { it.writeText(CONTENT) }
        val after = closed.resolve("after-silent")
        val profile =
            SandboxProfile(
                writable = listOf(SandboxPath(workspace.toString())),
                closed = listOf(SandboxPath(closed.toString())),
                silentRead = listOf(SandboxPath(silent.toString(), Match.Literal)),
            )
        val script = "read line < '$silent'; echo \"${'$'}line\"; echo x > '$after'; exit 0"

        val (output, denials) =
            runUntilReported(listOf("/bin/sh", "-c", script), profile) { found -> found.any { it.target == after.toString() } }

        assertEquals(2, Regex("Operation not permitted").findAll(output).count(), output)
        assertTrue(CONTENT !in output, "the silent file was read: $output")
        val targets = denials.map { it.target }
        assertTrue(after.toString() in targets, "the write after the silent read is not reported: $denials")
        assertTrue(silent.toString() !in targets, "the silent path is reported: $denials")
    }

    @Test
    fun `a silent mach service lookup is refused and not reported, another lookup still is`() {
        val profile =
            SandboxProfile(
                writable = listOf(SandboxPath(workspace.toString())),
                silentMachServices = listOf(LIBINFO),
            )

        val (output, denials) = runUntilReported(ID, profile) { NOTIFICATION_CENTER in lookups(it) }

        // Refused: without libinfo `id -un` cannot find the user's name and prints the user id instead.
        val printed = output.trim()
        assertTrue(printed.isNotEmpty() && printed.all(Char::isDigit), "id found a name, so libinfo was not refused: $output")
        assertNotEquals(System.getProperty("user.name"), printed, "id found the user's name")
        val lookups = lookups(denials)
        assertTrue(NOTIFICATION_CENTER in lookups, "the control lookup is not reported: $denials")
        assertTrue(lookups.none { LIBINFO in it }, "the silent lookup is reported: $denials")

        // The same command with libinfo not silent proves `id` looks it up on this macOS, so the absence above is not vacuous,
        // and the reported refusal prints the same.
        val reported = SandboxProfile(writable = listOf(SandboxPath(workspace.toString())))
        val (reportedOutput, reportedDenials) = runUntilReported(ID, reported) { found -> lookups(found).any { LIBINFO in it } }
        assertTrue(lookups(reportedDenials).any { LIBINFO in it }, "id did not look up libinfo, or it is not reported: $reportedDenials")
        assertEquals(printed, reportedOutput.trim(), "a silent refusal behaves as a reported one")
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
        const val TIMEOUT_SECONDS = 60L
        const val STOP_SECONDS = 5L
        val ID = listOf("/usr/bin/id", "-un")
        const val CONTENT = "not for the sandbox"
        const val LIBINFO = "com.apple.system.opendirectoryd.libinfo"
        const val NOTIFICATION_CENTER = "com.apple.system.notification_center"
    }
}
