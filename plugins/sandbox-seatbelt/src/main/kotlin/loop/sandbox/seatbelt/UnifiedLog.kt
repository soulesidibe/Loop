package loop.sandbox.seatbelt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.IncompleteDenialsException
import loop.api.SandboxDenial
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Where a [SeatbeltSandbox] reads the denials of one process: [open] before it starts, the reader after its end. */
internal fun interface DenialLog {
    /**
     * A reader of the denials whose rules carry [tag], from now on. [marker] is a file that exists, which a reader may
     * deny itself to mark a point in the log. Waits for nothing and never throws: the log can only leave the denials
     * unknown, never fail the start.
     */
    fun open(
        tag: String,
        marker: Path,
    ): DenialReader
}

/** The denials of one process, read once it ended. */
internal interface DenialReader {
    /**
     * Every denial of the process, in order, once it ended. Throws [IncompleteDenialsException] with those it read when
     * it cannot tell that it read them all.
     */
    fun finish(): List<SandboxDenial>

    /** Frees what the reader holds; never throws, a no op the second time. */
    fun close()
}

/**
 * The denials Seatbelt writes to the unified log (m5-38, open question 4). A real `sandbox-exec` run showed one line per
 * denial from the kernel, sender `Sandbox`: `Sandbox: <process>(<pid>) deny(1) <operation> <target>`, followed by
 * `\n<tag>` when the rule that denied carries `(with message "<tag>")`, as every deny rule of [SeatbeltRender] does. So
 * the lines of the tag are the denials of the wrapped process and of every child, and no other sandbox's. The log gives
 * these kernel lines the process id 0, so the tag, not a pid, narrows the read to the process.
 *
 * The denials are read from the stored log once the process ended (decided on 2026-12-03): `log show --start` from
 * [SLACK] before [open], `--style ndjson`, sender `Sandbox` and the tag. A live `log stream` read while the process ran
 * lost or delayed lines on the loaded x64 CI runner, six runs in a row, and the store keeps them. [open] only notes the
 * time and marks the start; nothing waits on the log before the process starts.
 *
 * Two markers, denials of the [marker] file tagged `<tag>:start` and `<tag>:end`, bound the process in the log. They are
 * Seatbelt's own lines, written by the kernel the way the denials are, so an end marker in the store proves the denials
 * before it are there too; a line of `logger` takes another path into the log, with no order against the kernel's. The
 * start is marked as the process starts, without a wait, the end once it ended. The store is read again, each pause
 * twice the last from half a second up to 8 seconds, until it shows the end marker, within [readTimeout], 2 minutes by
 * default. A read that never shows it, or shows the end but not the start (the read began too late), hands back what it
 * read as [IncompleteDenialsException], so a lost denial is never read as none.
 */
internal class UnifiedLog(
    private val logCommand: Path = Path.of("/usr/bin/log"),
    private val sandboxExec: Path = SeatbeltSandbox.SANDBOX_EXEC,
    private val readTimeout: Duration = READ_TIMEOUT,
    private val markTimeout: Duration = MARK_TIMEOUT,
) : DenialLog {
    override fun open(
        tag: String,
        marker: Path,
    ): DenialReader = Reader(tag, marker, Instant.now()).also { it.markStart() }

    /** The reads of the stored log for one process, from [opened] on. */
    private inner class Reader(
        private val tag: String,
        private val marker: Path,
        private val opened: Instant,
    ) : DenialReader {
        @Volatile private var start: Process? = null

        fun markStart() {
            start = mark(START)
        }

        override fun finish(): List<SandboxDenial> {
            try {
                // The start marker's own process first, so its line comes before the end's.
                start?.let { waitForMarker(it) }
                val endProblem = markAndWait(END)
                if (endProblem != null) {
                    val callNanos = minOf(readTimeout, MAX_CALL).inWholeNanoseconds.coerceAtLeast(MIN_CALL.inWholeNanoseconds)
                    val denials =
                        when (val single = show(callNanos)) {
                            is Shown.Read -> single.read.denials
                            is Shown.Failed, is Shown.Unrunnable -> emptyList()
                        }
                    throw IncompleteDenialsException(
                        "could not mark the end of the process in the unified log: $endProblem",
                        denials,
                    )
                }
                return readUntilEnd()
            } finally {
                close()
            }
        }

        private fun waitForMarker(process: Process): String? {
            if (process.waitFor(markTimeout.inWholeMilliseconds.coerceAtLeast(1), TimeUnit.MILLISECONDS)) return null
            process.destroyForcibly()
            process.waitFor(1, TimeUnit.SECONDS)
            return "marker did not end within $markTimeout"
        }

        private fun markAndWait(name: String): String? {
            val process = mark(name) ?: return "cannot start $sandboxExec for marker $name"
            return waitForMarker(process)
        }

        private fun readUntilEnd(): List<SandboxDenial> {
            val deadline = System.nanoTime() + readTimeout.inWholeNanoseconds
            var pause = RETRY
            var reads = 0
            var last: LogShowRead? = null
            var problem = ""
            while (true) {
                val left = (deadline - System.nanoTime()).coerceAtLeast(MIN_CALL.inWholeNanoseconds)
                reads++
                when (val result = show(minOf(left, MAX_CALL.inWholeNanoseconds))) {
                    is Shown.Read -> {
                        last = result.read
                        problem = ""
                        if (START in result.read.markers && END in result.read.markers) {
                            return complete(result.read)
                        }
                    }
                    is Shown.Failed -> problem = result.why
                    is Shown.Unrunnable -> {
                        throw IncompleteDenialsException(
                            "could not read the unified log: ${result.why}",
                            last?.denials.orEmpty(),
                        )
                    }
                }
                val wait = minOf(pause.inWholeNanoseconds, deadline - System.nanoTime())
                if (wait <= 0) break
                TimeUnit.NANOSECONDS.sleep(wait)
                pause = minOf(pause * 2, MAX_RETRY)
            }
            val read = last ?: LogShowRead(emptyList(), emptySet(), 0)
            val why = if (problem.isEmpty()) "" else ", the last one $problem"
            if (END in read.markers && START !in read.markers) {
                throw IncompleteDenialsException(
                    "the unified log shows the end marker but not its start marker within $readTimeout, " +
                        "after ${reads(reads)} of log show, so the read from ${format(opened - SLACK_JAVA)} missed the start$why",
                    read.denials,
                )
            }
            throw IncompleteDenialsException(
                "the unified log did not show its end marker within $readTimeout, after ${reads(reads)} of log show$why",
                read.denials,
            )
        }

        private fun complete(read: LogShowRead): List<SandboxDenial> {
            if (read.overflow > 0) {
                throw IncompleteDenialsException(
                    "Seatbelt denied the process ${read.denials.size + read.overflow} times, more than the ${read.denials.size} read",
                    read.denials,
                )
            }
            return read.denials
        }

        /** One `log show` of the tag since [opened], ended after [timeoutNanos]. */
        private fun show(timeoutNanos: Long): Shown {
            val out = Files.createTempFile("loop-seatbelt-log-", ".ndjson")
            val err = Files.createTempFile("loop-seatbelt-log-", ".err")
            try {
                val process =
                    try {
                        ProcessBuilder(
                            logCommand.toString(),
                            "show",
                            "--start",
                            format(opened - SLACK_JAVA),
                            "--style",
                            "ndjson",
                            "--predicate",
                            "sender == \"Sandbox\" AND eventMessage CONTAINS \"$tag\"",
                        ).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                            .redirectOutput(out.toFile())
                            .redirectError(err.toFile())
                            .start()
                    } catch (e: Exception) {
                        return Shown.Unrunnable("cannot run $logCommand show: ${e.message}")
                    }
                try {
                    if (!process.waitFor(timeoutNanos, TimeUnit.NANOSECONDS)) {
                        return Shown.Failed("did not end within ${timeoutNanos.milliseconds()}")
                    }
                } finally {
                    if (process.isAlive) {
                        process.destroyForcibly()
                        process.waitFor(1, TimeUnit.SECONDS)
                    }
                }
                if (process.exitValue() != 0) {
                    val said = Files.readString(err).trim().takeLast(MAX_SAID)
                    return Shown.Failed("exited with ${process.exitValue()}${if (said.isEmpty()) "" else ": $said"}")
                }
                return Files.newBufferedReader(out).use { Shown.Read(LogShowRead.parse(it.lineSequence(), tag)) }
            } finally {
                runCatching { Files.deleteIfExists(out) }
                runCatching { Files.deleteIfExists(err) }
            }
        }

        /** A denial of the [marker] file tagged `<tag>:<name>`, under a profile of its own, started and not waited for. */
        private fun mark(name: String): Process? {
            val profile =
                "(version 1) (allow default) (deny file-read-data (literal ${SeatbeltRender.string(marker.toString())}) " +
                    "(with message ${SeatbeltRender.string("$tag:$name")}))"
            return runCatching {
                ProcessBuilder(sandboxExec.toString(), "-p", profile, "/bin/cat", marker.toString())
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            }.getOrNull()
        }

        override fun close() {
            start?.takeIf { it.isAlive }?.destroyForcibly()
        }
    }

    /** What one `log show` gave. */
    private sealed interface Shown {
        data class Read(
            val read: LogShowRead,
        ) : Shown

        data class Failed(
            val why: String,
        ) : Shown

        data class Unrunnable(
            val why: String,
        ) : Shown
    }

    companion object {
        /** How long [DenialReader.finish] reads the stored log for the end marker by default. */
        val READ_TIMEOUT: Duration = 2.minutes

        /** How long a start or end marker process may take before being stopped. */
        val MARK_TIMEOUT: Duration = 20.seconds

        /** The longest one `log show` may run: a read once took over 100 seconds on macOS 27, over hours of log. */
        val MAX_CALL: Duration = 60.seconds

        /** How long before [DenialLog.open] the read starts, for the clock's second the time is cut to and some margin. */
        val SLACK: Duration = 5.seconds

        private val SLACK_JAVA = java.time.Duration.ofSeconds(SLACK.inWholeSeconds)
        private val MIN_CALL = 1.seconds
        private val RETRY = 500.milliseconds
        private val MAX_RETRY = 8.seconds
        private const val START = "start"
        private const val END = "end"
        private const val MAX_SAID = 300

        /** The form `log show --start` reads: local time with its offset, `2026-12-03 15:24:51+0000`. */
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ssZ")

        private fun format(instant: Instant): String = TIME.format(instant.atZone(ZoneId.systemDefault()))

        private fun Long.milliseconds(): Duration = (this / 1_000_000).milliseconds

        private fun reads(count: Int): String = if (count == 1) "1 read" else "$count reads"
    }
}

/**
 * One `log show --style ndjson` read of a tag: its [denials] in order, the repeats the kernel folds into
 * `N duplicate reports for ...` left out, the [markers] it shows, and how many denials past the most kept it counted
 * ([overflow]).
 */
internal data class LogShowRead(
    val denials: List<SandboxDenial>,
    val markers: Set<String>,
    val overflow: Int,
) {
    companion object {
        /** The most denials kept of one process. */
        const val MAX_KEPT: Int = 100_000

        private val json = Json { ignoreUnknownKeys = true }

        /** The read of [lines], the output of `log show --style ndjson`, for [tag]. */
        fun parse(
            lines: Sequence<String>,
            tag: String,
            maxKept: Int = MAX_KEPT,
        ): LogShowRead {
            val denials = ArrayList<SandboxDenial>()
            val seen = HashSet<SandboxDenial>()
            val markers = LinkedHashSet<String>()
            var overflow = 0
            for (line in lines) {
                val message = message(line) ?: continue
                when (val entry = SeatbeltLogLine.parse(message, tag)) {
                    null -> {}
                    is SeatbeltLogLine.Marker -> markers += entry.name
                    is SeatbeltLogLine.Denied -> {
                        if (entry.repeated && entry.denial in seen) continue
                        if (denials.size < maxKept) {
                            denials += entry.denial
                            seen += entry.denial
                        } else {
                            overflow++
                        }
                    }
                }
            }
            return LogShowRead(denials, markers, overflow)
        }

        /** The `eventMessage` of one `ndjson` line, null for the closing count or a line that is not an event. */
        private fun message(line: String): String? {
            if (!line.startsWith("{")) return null
            val event = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
            return (event["eventMessage"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
    }
}

/** One line Seatbelt wrote to the unified log for a rule tagged with the reader's tag. */
internal sealed interface SeatbeltLogLine {
    /** A denial; [repeated] for the kernel's `N duplicate reports for ...` summary of a denial already reported. */
    data class Denied(
        val denial: SandboxDenial,
        val repeated: Boolean,
    ) : SeatbeltLogLine

    /** A marker of the reader, its [name] the text after `<tag>:`. */
    data class Marker(
        val name: String,
    ) : SeatbeltLogLine

    companion object {
        private val DENY =
            Regex("""^(\d+ duplicate reports? for )?Sandbox: .+?\(\d+\) deny\(\d+\) (\S+)(?: (.*))?$""", RegexOption.DOT_MATCHES_ALL)

        /**
         * The line [eventMessage] read for [tag]: a [Marker] when its message is `<tag>:<name>`, a [Denied] when it is the
         * tag. Null for a line of another tag. A denial line in a form not seen yet is kept whole as the target of the
         * operation `unknown`, never dropped.
         */
        fun parse(
            eventMessage: String,
            tag: String,
        ): SeatbeltLogLine? {
            val cut = eventMessage.lastIndexOf('\n')
            if (cut < 0) return null
            val body = eventMessage.substring(0, cut)
            val message = eventMessage.substring(cut + 1).trim()
            if (message.startsWith("$tag:")) return Marker(message.removePrefix("$tag:"))
            if (message != tag) return null
            val match = DENY.matchEntire(body) ?: return Denied(SandboxDenial(UNKNOWN, body), repeated = false)
            val (repeated, operation, target) = match.destructured
            return Denied(SandboxDenial(operation, target), repeated = repeated.isNotEmpty())
        }

        const val UNKNOWN = "unknown"
    }
}
