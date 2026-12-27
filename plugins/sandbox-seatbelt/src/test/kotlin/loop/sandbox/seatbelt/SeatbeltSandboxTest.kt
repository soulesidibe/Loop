package loop.sandbox.seatbelt

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.IncompleteDenialsException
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
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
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
    ) : DenialLog {
        val tags = mutableListOf<String>()
        var closed = 0

        override fun open(
            tag: String,
            marker: Path,
        ): DenialReader {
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
    fun `wrapping with recordDenials false skips opening the denial log and still deletes the profile on release`() {
        val log = ScriptedLog()
        val sandbox = sandbox(log)
        val profile = SandboxProfile(writable = listOf(SandboxPath("/w")))
        val command = SandboxCommand(listOf("echo", "hi"), dir, mapOf("A" to "1"))

        val wrapped = sandbox.wrap(command, profile, recordDenials = false)
        val file = Path.of(wrapped.argv[2])

        assertTrue(log.tags.isEmpty(), "expected no denial log opened")
        assertTrue(file.exists(), "expected profile file to exist before release")
        val rendered = file.readText()
        assertTrue("(with no-report)" in rendered, "expected no-report deny rules when recordDenials is false:\n$rendered")
        assertFalse("(with message" in rendered, "expected no tagged deny rules when recordDenials is false:\n$rendered")
        assertFailsWith<SandboxException> { wrapped.denials() }
        assertFalse(file.exists(), "expected profile file deleted after release")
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
        assertFalse(
            SeatbeltSandbox.writableUnder(profile.copy(unwritable = listOf(SandboxPath("/T/loop-attempt-7"))), "/T/loop-attempt-7/x"),
        )
        assertTrue(SeatbeltSandbox.writableUnder(profile, "/T/other"))
    }

    @Test
    fun `with no sandbox-exec, the wrap fails and the start fails naming seatbelt`() {
        val sandbox = SeatbeltSandbox(folder = ::profiles, log = ScriptedLog(), sandboxExec = dir.resolve("absent"))

        val failed = assertIs<ProcessEvent.SpawnFailed>(launch(sandbox).single())

        assertTrue("seatbelt" in failed.message && "only macOS ships" in failed.message, failed.message)
    }

    @Test
    fun `the wrap waits for no log, and a log that cannot be read leaves the denials unknown, never the start failed`() {
        // m5-38, 2026-12-03: the live stream and its start marker made a loaded CI runner refuse wraps. Nothing waits now.
        val slow = UnifiedLog(logCommand = dir.resolve("absent-log"), sandboxExec = slowMarker(), readTimeout = 2.seconds)
        val started = System.nanoTime()
        val wrapped =
            SeatbeltSandbox(folder = ::profiles, log = slow, sandboxExec = standIn())
                .wrap(SandboxCommand(listOf("true"), dir, environment), SandboxProfile())
        val took = (System.nanoTime() - started) / 1_000_000
        wrapped.release()
        assertTrue(took < 1_000, "the wrap took $took ms, though its start marker takes 30 seconds")
        val unreadable = UnifiedLog(logCommand = dir.resolve("absent-log"), sandboxExec = countingMarker(marks()), readTimeout = 2.seconds)

        val events = launch(SeatbeltSandbox(folder = ::profiles, log = unreadable, sandboxExec = standIn()))

        assertTrue(events.any { it is ProcessEvent.Line && it.text == "ran" }, events.toString())
        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertTrue("cannot run" in exited.incomplete?.reason.orEmpty(), exited.toString())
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

    /** A `sandbox-exec` for the markers that sleeps 30 seconds, as on a machine too loaded to start one at once. */
    private fun slowMarker(): Path =
        dir.resolve("slow-marker-exec").also {
            it.writeText("#!/bin/sh\nexec sleep 30\n")
            it.toFile().setExecutable(true)
        }

    /** A `sandbox-exec` for the markers that only counts them, one line each in [marks]. */
    private fun countingMarker(marks: Path): Path =
        dir.resolve("marker-exec").also {
            it.writeText("#!/bin/sh\necho mark >> '$marks'\n")
            it.toFile().setExecutable(true)
        }

    private fun marks(): Path = dir.resolve("marks")

    private fun markCount(): Int = runCatching { marks().readText().lines().count { it == "mark" } }.getOrDefault(0)

    /**
     * The lines of a recorded `log show --style ndjson` read, a resource of `log-show/`, or a derived variant:
     * `no-start` omits the start marker, `partial-with-markers` keeps both markers with only the first denial, `partial-no-end`
     * is `no-end` with only the first denial.
     */
    private fun recorded(name: String): List<String> =
        when (name) {
            "no-start" -> recorded("complete").filterNot { "$recordedTag:start" in it }
            "partial-with-markers" -> recorded("complete").filterNot { "file-write-create" in it }
            "partial-no-end" -> recorded("no-end").filterNot { "file-write-create" in it }
            else -> checkNotNull(javaClass.getResource("/log-show/$name.ndjson")) { "no recording $name" }.readText().lines()
        }

    /** A marker `sandbox-exec` whose first call (start) exits at once and whose later calls (end) hang. */
    private fun slowEndMarker(): Path {
        val count = dir.resolve("slow-end-calls")
        return dir.resolve("slow-end-marker").also {
            it.writeText(
                "#!/bin/sh\n" +
                    "n=$(cat '$count' 2>/dev/null || echo 0); n=$((n + 1)); echo \$n > '$count'\n" +
                    "if [ \"\$n\" -ge 2 ]; then exec sleep 30; fi\n",
            )
            it.toFile().setExecutable(true)
        }
    }

    /**
     * A `log` that prints the recorded reads [reads], one per call, the last one again on every later call, as a store
     * that catches up. Each call writes its arguments, one per line, to `args`, and counts itself in `calls`.
     */
    private fun recordedLog(vararg reads: String): Path {
        val cases =
            reads.mapIndexed { index, name ->
                val copy = dir.resolve("read-$index.ndjson").also { it.writeText(recorded(name).joinToString("\n")) }
                val pattern = if (index == reads.lastIndex) "*" else "${index + 1}"
                "  $pattern) cat '$copy' ;;\n"
            }
        return dir.resolve("log").also {
            it.writeText(
                "#!/bin/sh\nprintf '%s\\n' \"\$@\" > '${dir.resolve("args")}'\n" +
                    "n=$(cat '${dir.resolve("calls")}' 2>/dev/null || echo 0); n=$((n + 1)); echo \$n > '${dir.resolve("calls")}'\n" +
                    "case \$n in\n${cases.joinToString("")}esac\n",
            )
            it.toFile().setExecutable(true)
        }
    }

    private fun calls(): Int =
        dir
            .resolve("calls")
            .readText()
            .trim()
            .toInt()

    /** The tag of the recorded reads, a real run of 2026-12-03 on macOS 27. */
    private val recordedTag = "loop-b93fd4fbba2ddbd11aba102744e9bf3b"

    private val recordedDenials =
        listOf(
            SandboxDenial("file-read-data", "/private/tmp/lsx/secret"),
            SandboxDenial("file-write-create", "/private/tmp/lsx/out"),
        )

    private fun marker(): Path = dir.resolve("marker").also { it.writeText("") }

    @Test
    fun `a recorded log show read of a whole run gives its denials, a repeat folded, and both markers`() {
        val read = LogShowRead.parse(recorded("complete").asSequence(), recordedTag)

        assertEquals(recordedDenials, read.denials)
        assertEquals(setOf("start", "end"), read.markers)
        assertEquals(0, read.overflow)
    }

    @Test
    fun `a recorded read of a store that has not caught up has the denials so far and no end marker`() {
        val read = LogShowRead.parse(recorded("no-end").asSequence(), recordedTag)

        assertEquals(recordedDenials, read.denials)
        assertEquals(setOf("start"), read.markers)
        assertEquals(LogShowRead(emptyList(), emptySet(), 0), LogShowRead.parse(recorded("complete").asSequence(), "loop-other"))
    }

    /** A `log` that cycles through [reads] on each call, or exits 1 when an entry is `"fail"`. */
    private fun scriptedLog(vararg reads: String): Path {
        val copies =
            reads.mapIndexed { index, name ->
                if (name == "fail") {
                    null
                } else {
                    dir.resolve("scripted-$index.ndjson").also { it.writeText(recorded(name).joinToString("\n")) }
                }
            }
        val cases =
            copies.mapIndexed { index, copy ->
                val action = if (copy == null) "echo log failed >&2; exit 1" else "cat '$copy'"
                "  $index) $action ;;\n"
            }
        return dir.resolve("scripted-log").also {
            it.writeText(
                "#!/bin/sh\n" +
                    "n=$(cat '${dir.resolve("calls")}' 2>/dev/null || echo 0); n=$((n + 1)); echo \$n > '${dir.resolve("calls")}'\n" +
                    "i=\$(( (n - 1) % ${reads.size} ))\n" +
                    "case \$i in\n${cases.joinToString("")}esac\n",
            )
            it.toFile().setExecutable(true)
        }
    }

    @Test
    fun `doubled log show lines with the same timestamp, thread id and message are skipped`() {
        val doubled = recorded("complete").flatMap { line -> listOf(line, line) }
        val read = LogShowRead.parse(doubled.asSequence(), recordedTag)

        assertEquals(recordedDenials, read.denials)
        assertEquals(setOf("start", "end"), read.markers)
        assertEquals(0, read.overflow)
    }

    @Test
    fun `denials past the most kept are counted, not kept`() {
        val read = LogShowRead.parse(recorded("complete").asSequence(), recordedTag, maxKept = 1)

        assertEquals(recordedDenials.take(1), read.denials)
        assertEquals(1, read.overflow)
    }

    @Test
    fun `log show reads from a few seconds before the start, for the sandbox's lines of the tag, in ndjson`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("complete"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settleMinDenials = NO_SETTLE,
            )
        val opened = Instant.now()

        val denials = log.open(recordedTag, marker()).finish()

        assertEquals(recordedDenials, denials)
        val args = dir.resolve("args").readText().lines()
        assertEquals(listOf("show", "--start"), args.take(2))
        assertEquals(
            listOf("--style", "ndjson", "--predicate", "sender == \"Sandbox\" AND eventMessage CONTAINS \"$recordedTag\""),
            args.subList(3, 7),
        )
        val start = ZonedDateTime.parse(args[2], DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ssZ")).toInstant()
        assertTrue(start <= opened.minusSeconds(5) && start > opened.minusSeconds(8), "read from $start, opened at $opened")
        assertEquals(1, calls())
        assertEquals(2, markCount(), "a start marker and an end marker")
    }

    @Test
    fun `a read below the settle threshold skips the settle and makes a single log call`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("complete"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settleMinDenials = recordedDenials.size + 1,
            )

        val denials = log.open(recordedTag, marker()).finish()

        assertEquals(recordedDenials, denials)
        assertEquals(1, calls())
    }

    @Test
    fun `gh-334 by default every read settles, so a small read is read again`() {
        assertEquals(0, UnifiedLog.SETTLE_MIN_DENIALS)
        val log =
            UnifiedLog(
                logCommand = recordedLog("complete"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settlePause = 100.milliseconds,
            )

        val denials = log.open(recordedTag, marker()).finish()

        assertEquals(recordedDenials, denials)
        assertEquals(2, calls(), "the first read and one settle re-read that agrees")
    }

    @Test
    fun `when the settle re-read agrees with the initial read, only one extra read is made`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("complete"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settlePause = 200.milliseconds,
                settleMaxPause = 400.milliseconds,
                settleTimeout = 5.seconds,
                settleMinDenials = 1,
            )

        val denials = log.open(recordedTag, marker()).finish()

        assertEquals(recordedDenials, denials)
        assertEquals(2, calls())
    }

    @Test
    fun `when late denials arrive after both markers show, the settle re-read returns the later list`() {
        assertEquals(recordedDenials.take(1), LogShowRead.parse(recorded("partial-with-markers").asSequence(), recordedTag).denials)
        val log =
            UnifiedLog(
                logCommand = recordedLog("partial-with-markers", "complete", "complete"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settlePause = 200.milliseconds,
                settleMaxPause = 400.milliseconds,
                settleTimeout = 5.seconds,
                settleMinDenials = 1,
            )

        val denials = log.open(recordedTag, marker()).finish()

        assertEquals(recordedDenials, denials)
        assertEquals(3, calls())
    }

    @Test
    fun `when a settle re-read returns fewer denials than an earlier read, the longer read is kept`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("complete", "partial-with-markers", "partial-with-markers"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settlePause = 150.milliseconds,
                settleMaxPause = 300.milliseconds,
                settleTimeout = 5.seconds,
                settleMinDenials = 1,
            )

        val denials = log.open(recordedTag, marker()).finish()

        assertEquals(recordedDenials, denials)
        assertEquals(3, calls())
    }

    @Test
    fun `when the store shows fewer denials with the markers than before them, the longer read is kept`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-end", "partial-with-markers"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settleMinDenials = NO_SETTLE,
            )

        assertEquals(recordedDenials, log.open(recordedTag, marker()).finish())
    }

    @Test
    fun `an incomplete read hands back the most denials a read had, not those of the last one`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-end", "partial-no-end"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 3.seconds,
            )

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        assertEquals(recordedDenials, failure.denials)
    }

    @Test
    fun `when settle re-reads never agree, settling stops at its cap and returns the longest read`() {
        val log =
            UnifiedLog(
                logCommand = scriptedLog("partial-with-markers", "complete"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settlePause = 150.milliseconds,
                settleMaxPause = 200.milliseconds,
                settleTimeout = 1.seconds,
                settleMinDenials = 1,
            )
        val started = System.nanoTime()

        val denials = log.open(recordedTag, marker()).finish()

        val took = (System.nanoTime() - started) / 1_000_000
        assertEquals(recordedDenials, denials)
        assertTrue(calls() >= 3, "expected multiple settle reads before cap, got ${calls()}")
        assertTrue(took < 3_000, "settle ran $took ms past its 1s cap")
    }

    @Test
    fun `when a settle re-read fails, the earlier read is returned without failing`() {
        val log =
            UnifiedLog(
                logCommand = scriptedLog("complete", "fail"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settlePause = 150.milliseconds,
                settleMaxPause = 300.milliseconds,
                settleTimeout = 5.seconds,
                settleMinDenials = 1,
            )

        val denials = log.open(recordedTag, marker()).finish()

        assertEquals(recordedDenials, denials)
        assertEquals(2, calls())
    }

    @Test
    fun `a store that shows the end marker only on a later read is read again, backing off, until it does`() {
        // The stored log keeps what the live stream dropped on the loaded x64 CI runner, but it may lag behind the end.
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-end", "no-end", "complete"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settleMinDenials = NO_SETTLE,
            )
        val reader = log.open(recordedTag, marker())
        val started = System.nanoTime()

        val denials = reader.finish()

        val took = (System.nanoTime() - started) / 1_000_000
        assertEquals(recordedDenials, denials)
        assertEquals(3, calls())
        assertTrue(took in 1_400..10_000, "two pauses, half a second then a second, took $took ms in all")
        assertEquals(2, markCount(), "the end is marked once")
    }

    @Test
    fun `an end marker the store never shows within the bound hands back the denials read, incomplete, saying why`() {
        val log = UnifiedLog(logCommand = recordedLog("no-end"), sandboxExec = countingMarker(marks()), readTimeout = 3.seconds)

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        assertEquals(recordedDenials, failure.denials)
        assertFalse(failure.missingStartMarker)
        val message = failure.message.orEmpty()
        assertTrue("the unified log did not show its end marker within 3s" in message, message)
        assertTrue(Regex("""after [3-5] reads of log show""").containsMatchIn(message), message)
    }

    @Test
    fun `through the shared start, a missing end marker keeps the denials read and records them as incomplete`() {
        val log = UnifiedLog(logCommand = recordedLog("no-end"), sandboxExec = countingMarker(marks()), readTimeout = 2.seconds)
        // The recorded reads carry their own tag, so the log is opened with it whatever tag the wrap drew.
        val sandbox = SeatbeltSandbox(folder = ::profiles, log = { _, marker -> log.open(recordedTag, marker) }, sandboxExec = standIn())

        val exited = assertIs<ProcessEvent.Exited>(launch(sandbox).last())

        assertEquals(recordedDenials, exited.denials)
        assertTrue("did not show its end marker within 2s" in exited.incomplete?.reason.orEmpty(), exited.toString())
    }

    @Test
    fun `a start marker that flushes after the end marker is retried until both markers show`() {
        // Under concurrency, kernel buffers on different threads can flush the end marker before the start marker.
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-start", "complete"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 20.seconds,
                settleMinDenials = NO_SETTLE,
            )

        val denials = log.open(recordedTag, marker()).finish()

        assertEquals(recordedDenials, denials)
        assertEquals(2, calls())
    }

    @Test
    fun `an end marker shown without the start marker until the bound means the read missed the start`() {
        val log = UnifiedLog(logCommand = recordedLog("no-start"), sandboxExec = countingMarker(marks()), readTimeout = 2.seconds)

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        assertEquals(recordedDenials, failure.denials)
        assertTrue(failure.missingStartMarker)
        assertTrue("not its start marker" in failure.message.orEmpty(), failure.message)
        assertTrue(calls() >= 2, "expected retries before giving up, got ${calls()} calls")
    }

    @Test
    fun `a read that is interrupted hands back the denials read until then, incomplete, and starts no other read`() {
        val log = UnifiedLog(logCommand = recordedLog("no-end"), sandboxExec = countingMarker(marks()), readTimeout = 60.seconds)
        val reader = log.open(recordedTag, marker())
        val result = java.util.concurrent.CompletableFuture<Result<List<SandboxDenial>>>()
        val reading = Thread { result.complete(runCatching { reader.finish() }) }.apply { start() }
        // The second read has started, so the first one ended with both denials.
        val deadline = System.nanoTime() + 20.seconds.inWholeNanoseconds
        while (runCatching { calls() }.getOrDefault(0) < 2 && System.nanoTime() < deadline) Thread.sleep(20)

        reading.interrupt()

        val failure = assertIs<IncompleteDenialsException>(result.get(5, java.util.concurrent.TimeUnit.SECONDS).exceptionOrNull())
        assertEquals(recordedDenials, failure.denials)
        assertTrue("stopped before it ended" in failure.message.orEmpty(), failure.message)
        val made = calls()
        Thread.sleep(500)
        assertEquals(made, calls(), "a read was started after the interrupt")
    }

    @Test
    fun `a start marker arriving inside the grace window after the end marker still completes`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-start", "no-start", "complete"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 30.seconds,
                missingStartGrace = 5.seconds,
                settleMinDenials = NO_SETTLE,
            )

        val denials = log.open(recordedTag, marker()).finish()

        assertEquals(recordedDenials, denials)
        assertEquals(3, calls())
    }

    @Test
    fun `an end marker shown without the start marker fails after the grace window instead of the full read timeout`() {
        val failingStart =
            dir.resolve("failing-start-marker").also {
                it.writeText("#!/bin/sh\necho 'sandbox-exec: bad profile' >&2\nexit 71\n")
                it.toFile().setExecutable(true)
            }
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-start"),
                sandboxExec = failingStart,
                readTimeout = 30.seconds,
                missingStartGrace = 1.seconds,
            )
        val started = System.nanoTime()

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 5_000, "missing start marker waited $took ms instead of failing after the grace window")
        assertEquals(recordedDenials, failure.denials)
        assertTrue(failure.missingStartMarker)
        val message = failure.message.orEmpty()
        assertTrue("shows the end marker but not its start marker within 1s after the end marker" in message, message)
        assertTrue("start marker exited with 71: sandbox-exec: bad profile" in message, message)
    }

    @Test
    fun `a healthy denied start marker is described as expected denial when missing from the log`() {
        val deniedMarker =
            dir.resolve("denied-marker").also {
                it.writeText("#!/bin/sh\necho 'cat: /tmp/marker: Operation not permitted' >&2\nexit 1\n")
                it.toFile().setExecutable(true)
            }
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-start"),
                sandboxExec = deniedMarker,
                readTimeout = 30.seconds,
                missingStartGrace = 1.seconds,
            )

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        assertTrue(failure.missingStartMarker)
        val message = failure.message.orEmpty()
        assertTrue("start marker was denied as expected" in message, message)
        assertFalse("exited with 1" in message, message)
    }

    @Test
    fun `a log show that hangs is stopped at the bound`() {
        val hanging = dir.resolve("hanging-log").also { it.writeText("#!/bin/sh\nexec sleep 600\n") }
        hanging.toFile().setExecutable(true)
        val log = UnifiedLog(logCommand = hanging, sandboxExec = countingMarker(marks()), readTimeout = 2.seconds)
        val started = System.nanoTime()

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 6_000, "the read took $took ms")
        assertEquals(emptyList(), failure.denials)
        assertTrue("did not end" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `a start marker that hangs fails fast at the marker bound and keeps the denials already in the log`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-end"),
                sandboxExec = slowMarker(),
                readTimeout = 30.seconds,
                markTimeout = 300.milliseconds,
            )
        val started = System.nanoTime()

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 5_000, "the failed start marker waited $took ms instead of failing fast")
        assertEquals(recordedDenials, failure.denials)
        assertTrue("could not mark the start" in failure.message.orEmpty(), failure.message)
        assertEquals(1, calls())
    }

    @Test
    fun `a start marker that cannot start fails fast and keeps the denials already in the log`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-end"),
                sandboxExec = dir.resolve("absent-sandbox-exec"),
                readTimeout = 30.seconds,
            )
        val started = System.nanoTime()

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 5_000, "the missing start marker waited $took ms instead of failing fast")
        assertEquals(recordedDenials, failure.denials)
        assertTrue("could not mark the start" in failure.message.orEmpty(), failure.message)
        assertEquals(1, calls())
    }

    @Test
    fun `an end marker that hangs fails fast at the marker bound and keeps the denials already in the log`() {
        val log =
            UnifiedLog(
                logCommand = recordedLog("no-end"),
                sandboxExec = slowEndMarker(),
                readTimeout = 30.seconds,
                markTimeout = 300.milliseconds,
            )
        val started = System.nanoTime()

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 5_000, "the failed marker waited $took ms instead of failing fast")
        assertEquals(recordedDenials, failure.denials)
        assertTrue("could not mark the end" in failure.message.orEmpty(), failure.message)
        assertEquals(1, calls())
    }

    @Test
    fun `an unrunnable log command fails at once instead of retrying until the read timeout`() {
        val log =
            UnifiedLog(
                logCommand = dir.resolve("absent-log"),
                sandboxExec = countingMarker(marks()),
                readTimeout = 30.seconds,
            )
        val started = System.nanoTime()

        val failure = assertFailsWith<IncompleteDenialsException> { log.open(recordedTag, marker()).finish() }

        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 5_000, "the unrunnable log waited $took ms instead of failing fast")
        assertEquals(emptyList(), failure.denials)
        assertTrue("cannot run" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `the denials are read for about 2 minutes, and the launcher waits longer`() {
        assertEquals(2.minutes, UnifiedLog.READ_TIMEOUT)
        // Otherwise a run through the launcher would cut the reads short, and a slow store would leave the denials unknown.
        assertTrue(
            ProcessGroupLauncher.DENIALS_TIMEOUT >= UnifiedLog.READ_TIMEOUT + UnifiedLog.MAX_CALL + 10.seconds,
            "the launcher waits ${ProcessGroupLauncher.DENIALS_TIMEOUT}, the reads ${UnifiedLog.READ_TIMEOUT} and one more call",
        )
    }
}

/** A settle threshold no recorded read reaches, for the cases about the markers, not the settle (gh:334). */
private const val NO_SETTLE = Int.MAX_VALUE
