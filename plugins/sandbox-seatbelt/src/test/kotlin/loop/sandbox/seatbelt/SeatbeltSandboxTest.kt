package loop.sandbox.seatbelt

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxException
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEvent
import loop.runner.process.ProcessGroupLauncher
import loop.runner.process.SandboxLaunch
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * m5-38: the Seatbelt sandbox around `sandbox-exec`, with a stand in `sandbox-exec` that runs the command as it is and a
 * scripted denial log, so it runs anywhere. A wrap or a denial read that fails gives a failed start or denials marked
 * unknown, never a silent end (#209, item 1). The real `sandbox-exec` runs are the `SeatbeltTest` classes.
 */
class SeatbeltSandboxTest {
    @TempDir
    lateinit var dir: Path

    private val environment = mapOf("PATH" to "/usr/bin:/bin")

    /** A `sandbox-exec` that drops `-f <file>` and runs the command unsandboxed. */
    private fun standIn(): Path =
        dir.resolve("sandbox-exec").also {
            it.writeText("#!/bin/sh\nshift 2\nexec \"\$@\"\n")
            it.toFile().setExecutable(true)
        }

    private fun profiles(): Path = Files.createDirectories(dir.resolve("loop-seatbelt-test")).toRealPath()

    /** A scripted log whose readers record their tag and hand back [denials], or throw [failure]. */
    private class ScriptedLog(
        private val denials: List<SandboxDenial> = emptyList(),
        private val failure: Throwable? = null,
        private val openFailure: Throwable? = null,
    ) : DenialLog {
        val tags = mutableListOf<String>()
        var closed = 0

        override fun open(
            tag: String,
            marker: Path,
        ): DenialReader {
            openFailure?.let { throw it }
            tags += tag
            return object : DenialReader {
                override fun finish(): List<SandboxDenial> = failure?.let { throw it } ?: denials

                override fun close() {
                    closed++
                }
            }
        }
    }

    private fun sandbox(log: DenialLog) = SeatbeltSandbox(folder = ::profiles, log = log, sandboxExec = standIn())

    private fun launch(
        sandbox: SeatbeltSandbox,
        profile: SandboxProfile = SandboxProfile(writable = listOf(SandboxPath(dir.toRealPath().resolve("ws").toString()))),
    ): List<ProcessEvent> {
        val spec = LaunchSpec(listOf("sh", "-c", "echo ran"), dir, environment, sandbox = SandboxLaunch(sandbox, profile))
        return runBlocking { withTimeout(10.seconds) { ProcessGroupLauncher().launch(spec).toList() } }
    }

    @Test
    fun `the provider is found through ServiceLoader under the kind seatbelt`() {
        val providers = ServiceLoader.load(SandboxProvider::class.java).toList()

        val seatbelt = providers.single { it.kind == "seatbelt" }
        assertIs<SeatbeltProvider>(seatbelt)
        assertEquals("seatbelt", seatbelt.create().kind)
    }

    @Test
    fun `the wrap starts sandbox-exec with the profile file it wrote, the command and its environment unchanged`() {
        val log = ScriptedLog()
        val sandbox = sandbox(log)
        val profile = SandboxProfile(writable = listOf(SandboxPath("/w")))
        val command = SandboxCommand(listOf("echo", "hi"), dir, mapOf("A" to "1"))

        val wrapped = sandbox.wrap(command, profile)

        val file = Path.of(wrapped.argv[2])
        assertEquals(listOf(standIn().toString(), "-f", file.toString(), "echo", "hi"), wrapped.argv)
        assertEquals(mapOf("A" to "1"), wrapped.environment)
        assertEquals(profiles(), file.parent)
        assertEquals(SeatbeltRender.render(profile, log.tags.single()), file.readText())
        assertTrue(log.tags.single().matches(Regex("loop-[0-9a-f]{32}")), log.tags.single())
    }

    @Test
    fun `each wrap gets its own tag and its own file, deleted once its denials are read`() {
        val sandbox = sandbox(ScriptedLog())

        val first = sandbox.wrap(SandboxCommand(listOf("true"), dir, environment), SandboxProfile())
        val second = sandbox.wrap(SandboxCommand(listOf("true"), dir, environment), SandboxProfile())

        assertTrue(first.argv[2] != second.argv[2])
        first.denials()
        assertFalse(Path.of(first.argv[2]).exists(), "the read denials delete the profile file")
        assertTrue(Path.of(second.argv[2]).exists())
        second.release()
        assertFalse(Path.of(second.argv[2]).exists(), "a release deletes it too")
    }

    @Test
    fun `a profile under which its own file would be writable is refused`() {
        val sandbox = sandbox(ScriptedLog())
        val opened = SandboxProfile(writable = listOf(SandboxPath(dir.toRealPath().toString())))

        val refused = assertFailsWith<SandboxException> { sandbox.wrap(SandboxCommand(listOf("true"), dir, environment), opened) }

        assertTrue("write its own profile file" in refused.message.orEmpty(), refused.message)
        assertEquals(emptyList(), profiles().listDirectoryEntries())
    }

    @Test
    fun `a profile file inside a denied folder of a writable one is unwritable, unless an exception writable reopens it`() {
        val file = "/T/loop-seatbelt-1/profile-1.sb"
        val profile =
            SandboxProfile(
                writable = listOf(SandboxPath("/T")),
                denied = listOf(SandboxPath("/T/loop", Match.Prefix)),
                exceptions = listOf(SandboxPath("/T/loop-attempt-7")),
            )

        assertFalse(SeatbeltSandbox.writableUnder(profile, file))
        assertTrue(SeatbeltSandbox.writableUnder(profile, "/T/loop-attempt-7/x"))
        assertFalse(SeatbeltSandbox.writableUnder(profile.copy(readOnly = listOf(SandboxPath("/T/loop-attempt-7"))), "/T/loop-attempt-7/x"))
        assertFalse(SeatbeltSandbox.writableUnder(profile.copy(secrets = listOf(SandboxPath("/T/loop-attempt-7"))), "/T/loop-attempt-7/x"))
        assertTrue(SeatbeltSandbox.writableUnder(profile, "/T/other"))
    }

    @Test
    fun `with no sandbox-exec, the wrap fails and the start fails naming seatbelt`() {
        val sandbox = SeatbeltSandbox(folder = ::profiles, log = ScriptedLog(), sandboxExec = dir.resolve("absent"))

        val failed = assertIs<ProcessEvent.SpawnFailed>(launch(sandbox).single())

        assertTrue("seatbelt" in failed.message && "only macOS ships" in failed.message, failed.message)
    }

    @Test
    fun `a log that cannot be read fails the start, and no profile file is left`() {
        val sandbox = sandbox(ScriptedLog(openFailure = IllegalStateException("log is gone")))

        val failed = assertIs<ProcessEvent.SpawnFailed>(launch(sandbox).single())

        assertTrue("seatbelt" in failed.message && "log is gone" in failed.message, failed.message)
        assertEquals(emptyList(), profiles().listDirectoryEntries())
    }

    @Test
    fun `the denials of the log come back on the end of the process`() {
        val denials = listOf(SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519"))
        val log = ScriptedLog(denials)

        val events = launch(sandbox(log))

        assertTrue(events.any { it is ProcessEvent.Line && it.text == "ran" }, events.toString())
        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(denials, exited.denials)
        assertNull(exited.incomplete)
        assertEquals(1, log.closed)
        assertEquals(emptyList(), profiles().listDirectoryEntries())
    }

    @Test
    fun `a log that cannot hand back the denials leaves them unknown, never none`() {
        val log = ScriptedLog(failure = SandboxException("the unified log did not show its end marker within 8s"))

        val exited = assertIs<ProcessEvent.Exited>(launch(sandbox(log)).last())

        assertEquals(emptyList(), exited.denials)
        assertNull(exited.incomplete?.dropped)
        assertTrue("end marker" in exited.incomplete?.reason.orEmpty(), exited.toString())
        assertEquals(1, log.closed)
    }

    @Test
    fun `the denials are read once`() {
        val wrapped = sandbox(ScriptedLog()).wrap(SandboxCommand(listOf("true"), dir, environment), SandboxProfile())

        wrapped.denials()

        assertFailsWith<SandboxException> { wrapped.denials() }
    }

    @Test
    fun `a log line of the tag is a denial with its operation and its target`() {
        val tag = "loop-abc"

        assertEquals(
            SeatbeltLogLine.Denied(SandboxDenial("file-read-data", "/Users/me/.zshrc"), repeated = false),
            SeatbeltLogLine.parse("Sandbox: cat(76708) deny(1) file-read-data /Users/me/.zshrc\n$tag", tag),
        )
        assertEquals(
            SeatbeltLogLine.Denied(SandboxDenial("signal", "others [sleep(77705)] signum:15"), repeated = false),
            SeatbeltLogLine.parse("Sandbox: bash(77708) deny(1) signal others [sleep(77705)] signum:15\n$tag", tag),
        )
        assertEquals(
            SeatbeltLogLine.Denied(SandboxDenial("file-write-create", "/tmp/a b"), repeated = false),
            SeatbeltLogLine.parse("Sandbox: Google Chrome (Helper)(12) deny(1) file-write-create /tmp/a b\n$tag", tag),
        )
        assertEquals(
            SeatbeltLogLine.Denied(SandboxDenial("mach-lookup", "com.apple.logd"), repeated = true),
            SeatbeltLogLine.parse("5 duplicate reports for Sandbox: java(1) deny(1) mach-lookup com.apple.logd\n$tag", tag),
        )
    }

    @Test
    fun `a marker, another tag and a line in an unknown form`() {
        val tag = "loop-abc"

        assertEquals(SeatbeltLogLine.Marker("end"), SeatbeltLogLine.parse("Sandbox: cat(1) deny(1) file-read-data /p\n$tag:end", tag))
        assertNull(SeatbeltLogLine.parse("Sandbox: cat(1) deny(1) file-read-data /p\nloop-other", tag))
        assertNull(SeatbeltLogLine.parse("Sandbox: cat(1) deny(1) file-read-data /p", tag))
        assertEquals(
            SeatbeltLogLine.Denied(SandboxDenial("unknown", "Sandbox: something new"), repeated = false),
            SeatbeltLogLine.parse("Sandbox: something new\n$tag", tag),
        )
    }

    /**
     * A `log` that prints the start marker of the tag in its predicate after [delaySeconds], or never when null, then
     * stays alive, as `log stream` does.
     */
    private fun slowLog(delaySeconds: Int?): Path =
        dir.resolve("log").also {
            val marker =
                if (delaySeconds == null) {
                    ""
                } else {
                    "sleep $delaySeconds\n" +
                        "tag=$(printf '%s' \"\$5\" | sed 's/.*CONTAINS \"\\(loop-[0-9a-f]*\\)\".*/\\1/')\n" +
                        "printf '{\"eventMessage\":\"Sandbox: cat(1) deny(1) file-read-data /p\\\\n%s:start\"}\\n' \"\$tag\"\n"
                }
            it.writeText("#!/bin/sh\necho 'Filtering the log data using the predicate'\n${marker}exec sleep 60\n")
            it.toFile().setExecutable(true)
        }

    @Test
    fun `the unified log waits for a start marker a busy machine shows late`() {
        // A small x64 CI runner right after a simulator boot, for example: the wait must outlast a slow log.
        val marker = dir.resolve("marker").also { it.writeText("") }
        val log = UnifiedLog(logCommand = slowLog(delaySeconds = 6), sandboxExec = Path.of("/usr/bin/true"))

        val reader = log.open(SeatbeltSandbox.newTag(), marker)

        reader.close()
    }

    @Test
    fun `a start marker never shown fails the wrap, saying how many marks were tried and what the stream read`() {
        val marker = dir.resolve("marker").also { it.writeText("") }
        val log = UnifiedLog(logCommand = slowLog(delaySeconds = null), sandboxExec = Path.of("/usr/bin/true"), startTimeout = 2.seconds)

        val failure = assertFailsWith<SandboxException> { log.open(SeatbeltSandbox.newTag(), marker) }

        val message = failure.message.orEmpty()
        assertTrue("did not show its start marker within 2s" in message, message)
        assertTrue(Regex("""after \d+ marks""").containsMatchIn(message), message)
        assertTrue("log stream printed 1 line" in message, message)
    }

    /**
     * A `log` that prints the start marker of the tag in its predicate at once, then a denial, and the end marker only
     * after [endDelaySeconds], or never when null, as `log stream` lagging on a loaded machine; then stays alive.
     */
    private fun laggingLog(endDelaySeconds: Int?): Path =
        dir.resolve("lagging-log").also {
            val event = "printf '{\"eventMessage\":\"Sandbox: %s(1) deny(1) %s\\\\n%s\"}\\n'"
            val end = if (endDelaySeconds == null) "" else "sleep $endDelaySeconds\n$event cat 'file-read-data /m' \"\$tag:end\"\n"
            it.writeText(
                "#!/bin/sh\necho 'Filtering the log data using the predicate'\n" +
                    "tag=$(printf '%s' \"\$5\" | sed 's/.*CONTAINS \"\\(loop-[0-9a-f]*\\)\".*/\\1/')\n" +
                    "$event cat 'file-read-data /m' \"\$tag:start\"\n" +
                    "$event sh 'file-write-create /outside/written.txt' \"\$tag\"\n" +
                    end +
                    "exec sleep 600\n",
            )
            it.toFile().setExecutable(true)
        }

    /** A `sandbox-exec` for the markers that only counts them, one line each in [marks]. */
    private fun countingMarker(marks: Path): Path =
        dir.resolve("marker-exec").also {
            it.writeText("#!/bin/sh\necho mark >> '$marks'\n")
            it.toFile().setExecutable(true)
        }

    @Test
    fun `the end marker wait outlasts a log stream that lags on a loaded machine, marking again until it shows`() {
        // The x64 CI runner of run 47094599344: log stream showed no end marker within the 30 seconds of then.
        assertTrue(UnifiedLog.END_TIMEOUT >= 180.seconds, "the default end wait is ${UnifiedLog.END_TIMEOUT}")
        val marks = dir.resolve("marks")
        val log = UnifiedLog(logCommand = laggingLog(endDelaySeconds = 4), sandboxExec = countingMarker(marks), endTimeout = 20.seconds)
        val reader = log.open(SeatbeltSandbox.newTag(), dir.resolve("marker").also { it.writeText("") })
        val startMarks = marks.readText().lines().count { it == "mark" }

        val denials = reader.finish()

        assertEquals(listOf(SandboxDenial("file-write-create", "/outside/written.txt")), denials)
        val endMarks = marks.readText().lines().count { it == "mark" } - startMarks
        assertTrue(endMarks in 2..6, "the end was marked $endMarks times in 4 seconds, again and again but backing off")
    }

    @Test
    fun `the launcher waits for the denials longer than the unified log waits for its end marker`() {
        // Otherwise a run through the launcher would cut the wait short, and a lagging log would leave the denials unknown.
        assertTrue(
            ProcessGroupLauncher.DENIALS_TIMEOUT > UnifiedLog.END_TIMEOUT,
            "the launcher waits ${ProcessGroupLauncher.DENIALS_TIMEOUT}, the end marker ${UnifiedLog.END_TIMEOUT}",
        )
    }

    @Test
    fun `an end marker the log never shows within the bound leaves the denials incomplete, saying why`() {
        val log =
            UnifiedLog(
                logCommand = laggingLog(endDelaySeconds = null),
                sandboxExec = countingMarker(dir.resolve("marks")),
                endTimeout = 2.seconds,
            )
        val sandbox = SeatbeltSandbox(folder = ::profiles, log = log, sandboxExec = standIn())

        val exited = assertIs<ProcessEvent.Exited>(launch(sandbox).last())

        val reason = exited.incomplete?.reason.orEmpty()
        assertTrue("did not show its end marker within 2s" in reason, exited.toString())
        assertTrue(Regex("""after \d+ marks, log stream printed 3 lines""").containsMatchIn(reason), reason)
    }
}
