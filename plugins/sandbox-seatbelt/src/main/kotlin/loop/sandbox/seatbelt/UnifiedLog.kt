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
     * Best effort lower bound of the denials of the process, in order, once it ended. Throws
     * [IncompleteDenialsException] with those it read when it detects an incomplete read (a missing or failed marker,
     * an unrunnable log command, or denials past the cap), and when the thread is interrupted before the read ended.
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
 * lost or delayed lines on the loaded x64 CI runner, six runs in a row, and the store keeps more of them. [open] only
 * notes the time and marks the start; nothing waits on the log before the process starts.
 *
 * Two markers, denials of the [marker] file tagged `<tag>:start` and `<tag>:end`, bound the process in the log, but
 * they do not prove every denial between them reached the store. The returned list is best effort and a lower bound:
 * measured on macOS 27, a burst of denials can reach the store tens of seconds after the end marker, and under heavy
 * bursts the kernel drops Sandbox lines for good with no `lossEvent`. For m5-27, an empty or complete looking Seatbelt
 * list is never proof that nothing was denied.
 *
 * The start is marked as the process starts, without a wait, the end once it ended; if either marker cannot start or
 * times out within [markTimeout], [DenialReader.finish] fails fast with [IncompleteDenialsException] and whatever a
 * single read finds. Otherwise the store is read again, each pause twice the last from half a second up to 8 seconds,
 * until both markers show within [readTimeout] (2 minutes by default). Once the end marker shows without the start
 * marker, the reads continue for at most [missingStartGrace] (30 seconds by default, capped by [readTimeout]) before
 * failing with [IncompleteDenialsException] (`missingStartMarker = true`). Once both markers show, a bounded settle re-read
 * runs once the read holds at least [settleMinDenials] denials, 0 by default since gh:334, so every read settles. It was
 * 16, measured on one arm64 Mac where every small read was complete on the first read, but once the silent rules took
 * away the noise that pushed nearly every run past 16, the macOS 26 CI runner lost 2 of a hook's 3 denials, then the one
 * denial of an agent turn whose first complete read showed none.
 * When it runs, it pauses [settlePause] (1 second, doubling up to [settleMaxPause]) until two reads in a row return the
 * same denials, for at most [settleTimeout] (10 seconds) and within [readTimeout], keeping the read with the most
 * denials (so a shorter or failed re-read never drops earlier denials). Detected incomplete reads (a missing or failed
 * marker, an unrunnable `log`, or denials past the cap) throw [IncompleteDenialsException] with the denials read so
 * far. So does a read whose thread is interrupted, by a caller that waits no more.
 */
internal class UnifiedLog(
    private val logCommand: Path = Path.of("/usr/bin/log"),
    private val sandboxExec: Path = SeatbeltSandbox.SANDBOX_EXEC,
    private val readTimeout: Duration = READ_TIMEOUT,
    private val markTimeout: Duration = MARK_TIMEOUT,
    private val settlePause: Duration = SETTLE_PAUSE,
    private val settleMaxPause: Duration = SETTLE_MAX_PAUSE,
    private val settleTimeout: Duration = SETTLE_TIMEOUT,
    private val settleMinDenials: Int = SETTLE_MIN_DENIALS,
    private val missingStartGrace: Duration = MISSING_START_GRACE,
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
        @Volatile private var start: StartedMarker? = null
        private var startStatus: MarkerStatus? = null
        private var endStatus: MarkerStatus? = null

        /** The read with the most denials so far, what an interrupted [finish] hands back. */
        private var best = LogShowRead(emptyList(), emptySet(), 0)

        fun markStart() {
            start = mark(START)
        }

        override fun finish(): List<SandboxDenial> {
            try {
                // The start marker's own process first, so its line comes before the end's.
                val startMarker = start
                val startResult =
                    if (startMarker == null) {
                        MarkerStatus(problem = "cannot start $sandboxExec for marker $START")
                    } else {
                        waitForMarker(startMarker)
                    }
                startStatus = startResult
                if (startResult.problem != null) {
                    throw IncompleteDenialsException(
                        "could not mark the start of the process in the unified log: ${startResult.problem}",
                        singleRead(),
                    )
                }
                val endResult = markAndWait(END)
                endStatus = endResult
                if (endResult.problem != null) {
                    throw IncompleteDenialsException(
                        "could not mark the end of the process in the unified log: ${endResult.problem}",
                        singleRead(),
                    )
                }
                return readUntilEnd()
            } catch (e: InterruptedException) {
                // The caller waits no more: what the store gave until now is kept, a forbidden read may be in it.
                throw IncompleteDenialsException("the read of the unified log was stopped before it ended", best.denials)
            } finally {
                close()
            }
        }

        private fun singleRead(): List<SandboxDenial> {
            val callNanos = minOf(readTimeout, MAX_CALL).inWholeNanoseconds.coerceAtLeast(MIN_CALL.inWholeNanoseconds)
            return when (val single = show(callNanos)) {
                is Shown.Read -> single.read.denials
                is Shown.Failed, is Shown.Unrunnable -> emptyList()
            }
        }

        private fun waitForMarker(marker: StartedMarker): MarkerStatus {
            val process = marker.process
            try {
                if (!process.waitFor(markTimeout.inWholeMilliseconds.coerceAtLeast(1), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(1, TimeUnit.SECONDS)
                    return MarkerStatus(problem = "marker did not end within $markTimeout")
                }
                val said = readStderr(marker.stderr)
                return MarkerStatus(exitCode = process.exitValue(), stderr = said)
            } catch (e: InterruptedException) {
                process.destroyForcibly()
                throw e
            } finally {
                runCatching { Files.deleteIfExists(marker.stderr) }
            }
        }

        private fun markAndWait(name: String): MarkerStatus {
            val marker = mark(name) ?: return MarkerStatus(problem = "cannot start $sandboxExec for marker $name")
            return waitForMarker(marker)
        }

        private fun readStderr(path: Path): String = runCatching { Files.readString(path).trim().takeLast(MAX_SAID) }.getOrDefault("")

        private fun readUntilEnd(): List<SandboxDenial> {
            val deadline = System.nanoTime() + readTimeout.inWholeNanoseconds
            var endWithoutStartDeadline: Long? = null
            var cutShortByMissingStart = false
            var pause = RETRY
            var reads = 0
            var last: LogShowRead? = null
            var problem = ""
            while (true) {
                val activeDeadline = endWithoutStartDeadline ?: deadline
                val left = (activeDeadline - System.nanoTime()).coerceAtLeast(MIN_CALL.inWholeNanoseconds)
                reads++
                when (val result = show(minOf(left, MAX_CALL.inWholeNanoseconds))) {
                    is Shown.Read -> {
                        last = result.read
                        problem = ""
                        if (START in result.read.markers && END in result.read.markers) {
                            val denied = result.read.denials.size + result.read.overflow >= settleMinDenials
                            return complete(if (denied) settle(result.read, deadline) else result.read)
                        }
                        if (END in result.read.markers && START !in result.read.markers && endWithoutStartDeadline == null) {
                            val graceDeadline = System.nanoTime() + missingStartGrace.inWholeNanoseconds
                            if (graceDeadline < deadline) {
                                endWithoutStartDeadline = graceDeadline
                                cutShortByMissingStart = true
                            } else {
                                endWithoutStartDeadline = deadline
                            }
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
                val nextDeadline = endWithoutStartDeadline ?: deadline
                val wait = minOf(pause.inWholeNanoseconds, nextDeadline - System.nanoTime())
                if (wait <= 0) break
                TimeUnit.NANOSECONDS.sleep(wait)
                pause = minOf(pause * 2, MAX_RETRY)
            }
            val read = last ?: LogShowRead(emptyList(), emptySet(), 0)
            val why = if (problem.isEmpty()) "" else ", the last one $problem"
            if (END in read.markers && START !in read.markers) {
                val waitLabel = if (cutShortByMissingStart) "$missingStartGrace after the end marker" else "$readTimeout"
                val detail = startStatus?.describe("start marker").orEmpty()
                throw IncompleteDenialsException(
                    "the unified log shows the end marker but not its start marker within $waitLabel, " +
                        "after ${reads(reads)} of log show, so the read from ${format(opened - SLACK_JAVA)} missed the start$detail$why",
                    read.denials,
                    missingStartMarker = true,
                )
            }
            val detail = endStatus?.describe("end marker").orEmpty()
            throw IncompleteDenialsException(
                "the unified log did not show its end marker within $readTimeout, after ${reads(reads)} of log show$detail$why",
                read.denials,
            )
        }

        /**
         * Bounded settle after both markers appear on a read of at least [settleMinDenials] denials: pauses
         * [settlePause], doubling up to [settleMaxPause], and re-reads until two reads in a row return the same denials,
         * staying strictly within [settleTimeout] and [readDeadline]. Always returns the read with the most denials seen; if a re-read fails or is unrunnable,
         * stops settling and returns the best read already obtained rather than discarding it.
         */
        private fun settle(
            first: LogShowRead,
            readDeadline: Long,
        ): LogShowRead {
            val settleDeadline = minOf(readDeadline, System.nanoTime() + settleTimeout.inWholeNanoseconds)
            val callReserve = minOf(MIN_CALL.inWholeNanoseconds, (settleTimeout / 2).inWholeNanoseconds).coerceAtLeast(1L)
            var previous = first
            var longest = first
            var pause = settlePause
            while (true) {
                val remainingBeforeSleep = settleDeadline - System.nanoTime()
                val maxWait = remainingBeforeSleep - callReserve
                if (maxWait <= 0) return longest
                TimeUnit.NANOSECONDS.sleep(minOf(pause.inWholeNanoseconds, maxWait))
                val left = settleDeadline - System.nanoTime()
                if (left <= 0) return longest
                when (val next = show(minOf(left, MAX_CALL.inWholeNanoseconds))) {
                    is Shown.Read -> {
                        if (next.read.total() >= longest.total()) longest = next.read
                        if (next.read.denials == previous.denials) return longest
                        previous = next.read
                    }
                    is Shown.Failed, is Shown.Unrunnable -> return longest
                }
                pause = minOf(pause * 2, settleMaxPause)
            }
        }

        private fun LogShowRead.total(): Int = denials.size + overflow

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
                val read = Files.newBufferedReader(out).use { LogShowRead.parse(it.lineSequence(), tag) }
                if (read.total() >= best.total()) best = read
                return Shown.Read(read)
            } finally {
                runCatching { Files.deleteIfExists(out) }
                runCatching { Files.deleteIfExists(err) }
            }
        }

        /** A denial of the [marker] file tagged `<tag>:<name>`, under a profile of its own, started and not waited for. */
        private fun mark(name: String): StartedMarker? {
            val profile =
                "(version 1) (allow default) (deny file-read-data (literal ${SeatbeltRender.string(marker.toString())}) " +
                    "(with message ${SeatbeltRender.string("$tag:$name")}))"
            val stderr = runCatching { Files.createTempFile("loop-seatbelt-marker-", ".err") }.getOrNull() ?: return null
            return runCatching {
                val process =
                    ProcessBuilder(sandboxExec.toString(), "-p", profile, "/bin/cat", marker.toString())
                        .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(stderr.toFile())
                        .start()
                StartedMarker(process, stderr)
            }.onFailure {
                runCatching { Files.deleteIfExists(stderr) }
            }.getOrNull()
        }

        override fun close() {
            val marker = start ?: return
            if (marker.process.isAlive) marker.process.destroyForcibly()
            runCatching { Files.deleteIfExists(marker.stderr) }
        }
    }

    private data class StartedMarker(
        val process: Process,
        val stderr: Path,
    )

    private data class MarkerStatus(
        val problem: String? = null,
        val exitCode: Int? = null,
        val stderr: String = "",
    ) {
        fun describe(label: String): String {
            val exit = exitCode ?: return ""
            if (exit == 1 && "Operation not permitted" in stderr) return ", $label was denied as expected"
            return if (stderr.isEmpty()) ", $label exited with $exit" else ", $label exited with $exit: $stderr"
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

        /** How long [DenialReader.finish] waits for the start marker once the end marker has already appeared. */
        val MISSING_START_GRACE: Duration = 30.seconds

        /** How long a start or end marker process may take before being stopped. */
        val MARK_TIMEOUT: Duration = 20.seconds

        /** Initial pause before re-reading once both markers appear. */
        val SETTLE_PAUSE: Duration = 1.seconds

        /** Longest pause between settle re-reads. */
        val SETTLE_MAX_PAUSE: Duration = 4.seconds

        /** Longest total settle window after both markers appear. */
        val SETTLE_TIMEOUT: Duration = 10.seconds

        /** Minimum denial count on the first complete marker read that triggers the settle re-read: none, so always (gh:334). */
        const val SETTLE_MIN_DENIALS: Int = 0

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
            val seenEvents = HashSet<RawEvent>()
            val markers = LinkedHashSet<String>()
            var overflow = 0
            for (line in lines) {
                val event = parseEvent(line) ?: continue
                // `log show` sometimes emits the exact same event twice right after the process ends.
                if (event.timestamp != null && event.threadId != null && !seenEvents.add(event)) continue
                when (val entry = SeatbeltLogLine.parse(event.message, tag)) {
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

        private data class RawEvent(
            val timestamp: String?,
            val threadId: String?,
            val message: String,
        )

        /** One `ndjson` event's timestamp, thread id and `eventMessage`, null for the closing count or a non-event. */
        private fun parseEvent(line: String): RawEvent? {
            if (!line.startsWith("{")) return null
            val event = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
            val message = (event["eventMessage"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val timestamp = (event["timestamp"] as? JsonPrimitive)?.content
            val threadId = (event["threadID"] as? JsonPrimitive)?.content
            return RawEvent(timestamp, threadId, message)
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
