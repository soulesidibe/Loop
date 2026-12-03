package loop.sandbox.seatbelt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.SandboxDenial
import loop.api.SandboxException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Where a [SeatbeltSandbox] reads the denials of one process: [open] before it starts, the reader after its end. */
internal fun interface DenialLog {
    /**
     * A reader of the denials whose rules carry [tag], live before this returns. [marker] is a file that exists, which a
     * reader may deny itself to mark a point in the log. Throws [SandboxException] when the log cannot be read.
     */
    fun open(
        tag: String,
        marker: Path,
    ): DenialReader
}

/** The denials of one process, collected from the start of the process. */
internal interface DenialReader {
    /** Every denial collected once the process ended, in order. Throws [SandboxException] when they are not all known. */
    fun finish(): List<SandboxDenial>

    /** Stops collecting; never throws, a no op the second time. */
    fun close()
}

/**
 * The denials Seatbelt writes to the unified log (m5-38, open question 4). A real `sandbox-exec` run showed one line per
 * denial from the kernel, sender `Sandbox`: `Sandbox: <process>(<pid>) deny(1) <operation> <target>`, followed by
 * `\n<tag>` when the rule that denied carries `(with message "<tag>")`, as every deny rule of [SeatbeltRender] does. So
 * a `log stream` filtered by the tag sees the denials of the wrapped process and of every child, and no other sandbox's.
 *
 * `log stream` is started when the command is wrapped, and kept until the process ended: `log show` after the end must
 * read the whole store since the start, which took 9 seconds over 4 hours on macOS 27. Two markers bound the run: before
 * the start, a denial of the [marker] file tagged `<tag>:start`, repeated until the stream shows it, proves the stream
 * live; after the end, one tagged `<tag>:end` proves the stream caught up, since the log keeps the order of the kernel's
 * lines. A stream that shows neither in time fails, so a lost denial is never read as none. Each wait ends as soon as
 * its marker shows, half a second on an idle Mac. The start allows 30 seconds: a slow log is the likely cause of the wrap
 * that failed with a wait of 5 seconds on the x64 CI runner, just after the probe booted a simulator. The end allows
 * [END_TIMEOUT], 3 minutes: on that runner under load, `log stream` showed no end marker within 30 seconds, and each
 * mark took about 10 seconds. A wait marks again until its bound, a lost mark being made up by the next, each time a
 * little later, from half a second up to 4 seconds, so a loaded machine is not loaded more.
 */
internal class UnifiedLog(
    private val logCommand: Path = Path.of("/usr/bin/log"),
    private val sandboxExec: Path = SeatbeltSandbox.SANDBOX_EXEC,
    private val startTimeout: Duration = 30.seconds,
    private val endTimeout: Duration = END_TIMEOUT,
) : DenialLog {
    override fun open(
        tag: String,
        marker: Path,
    ): DenialReader {
        val predicate = "sender == \"Sandbox\" AND eventMessage CONTAINS \"$tag\""
        val process =
            try {
                ProcessBuilder(logCommand.toString(), "stream", "--style", "ndjson", "--predicate", predicate).start()
            } catch (e: Exception) {
                throw SandboxException("cannot start $logCommand stream to read its denials: ${e.message}", e)
            }
        process.outputStream.close()
        val reader = StreamReader(process, tag, marker)
        try {
            if (!reader.await(START, startTimeout)) {
                throw SandboxException("the unified log did not show its start marker within $startTimeout${reader.problem()}")
            }
        } catch (e: Throwable) {
            reader.close()
            throw e
        }
        return reader
    }

    /** The lines of one `log stream` process, kept as denials until [finish]. */
    private inner class StreamReader(
        private val process: Process,
        private val tag: String,
        private val marker: Path,
    ) : DenialReader {
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private val denials = ArrayList<SandboxDenial>()
        private val markers = HashSet<String>()
        private var overflow = 0
        private var ended = false
        private var marks = 0

        @Volatile private var lines = 0

        @Volatile private var stderr = ""

        init {
            live += process
            daemon("loop-seatbelt-log") { read(process.inputStream) }
            daemon("loop-seatbelt-log-err") {
                stderr =
                    process.errorStream
                        .readAllBytes()
                        .decodeToString()
                        .trim()
                        .takeLast(MAX_SAID)
            }
        }

        private fun read(input: InputStream) {
            try {
                input.bufferedReader().forEachLine { line ->
                    lines++
                    message(line)?.let(::take)
                }
            } catch (_: Exception) {
                // The stream was closed: what it read is kept, and [await] reports the end.
            } finally {
                lock.withLock {
                    ended = true
                    changed.signalAll()
                }
            }
        }

        private fun take(eventMessage: String) {
            when (val entry = SeatbeltLogLine.parse(eventMessage, tag)) {
                null -> {}
                is SeatbeltLogLine.Marker ->
                    lock.withLock {
                        markers += entry.name
                        changed.signalAll()
                    }
                is SeatbeltLogLine.Denied ->
                    lock.withLock {
                        if (entry.repeated && entry.denial in denials) return
                        if (denials.size < MAX_KEPT) denials += entry.denial else overflow++
                    }
            }
        }

        /**
         * Marks [name] in the log, again and again, each pause twice the last from [RETRY] up to [MAX_RETRY], until the
         * stream shows it, the stream ends or [timeout].
         */
        fun await(
            name: String,
            timeout: Duration,
        ): Boolean {
            val deadline = System.nanoTime() + timeout.inWholeNanoseconds
            var pause = RETRY
            while (System.nanoTime() < deadline) {
                lock.withLock {
                    if (name in markers) return true
                    if (ended) return false
                }
                mark(name)
                marks++
                lock.withLock {
                    val wait = minOf(pause.inWholeNanoseconds, deadline - System.nanoTime())
                    if (name !in markers && !ended && wait > 0) changed.awaitNanos(wait)
                }
                pause = minOf(pause * 2, MAX_RETRY)
            }
            return lock.withLock { name in markers }
        }

        /** A denial of the [marker] file tagged `<tag>:<name>`, under a profile of its own. */
        private fun mark(name: String) {
            val profile =
                "(version 1)(allow default)(deny file-read-data (literal ${SeatbeltRender.string(marker.toString())}) " +
                    "(with message ${SeatbeltRender.string("$tag:$name")}))"
            runCatching {
                val cat =
                    ProcessBuilder(sandboxExec.toString(), "-p", profile, "/bin/cat", marker.toString())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                if (!cat.waitFor(MARK_SECONDS, TimeUnit.SECONDS)) cat.destroyForcibly()
            }
        }

        override fun finish(): List<SandboxDenial> {
            try {
                if (!await(END, endTimeout)) {
                    throw SandboxException("the unified log did not show its end marker within $endTimeout${problem()}")
                }
                lock.withLock {
                    if (overflow > 0) {
                        throw SandboxException("Seatbelt denied the process ${denials.size + overflow} times, more than the $MAX_KEPT read")
                    }
                    return denials.toList()
                }
            } finally {
                close()
            }
        }

        override fun close() {
            process.destroy()
            if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
            live -= process
        }

        /**
         * For a failure message: how many marks were tried, how many lines the stream printed, a header line included,
         * and what it said on stderr or its exit, if any.
         */
        fun problem(): String {
            val said = stderr.ifEmpty { if (!process.isAlive) "log exited with ${process.exitValue()}" else "" }
            val counted = ", after $marks marks, log stream printed $lines line${if (lines == 1) "" else "s"}"
            return if (said.isEmpty()) counted else "$counted: $said"
        }
    }

    companion object {
        /** How long [DenialReader.finish] waits for the end marker by default. */
        val END_TIMEOUT: Duration = 3.minutes

        /**
         * Every `log stream` still running. A child process outlives the JVM, so one whose command was never released, a
         * wrap whose process never started for example, is stopped when the JVM exits.
         */
        private val live: MutableSet<Process> =
            ConcurrentHashMap.newKeySet<Process>().also { streams ->
                Runtime.getRuntime().addShutdownHook(Thread({ streams.forEach { it.destroyForcibly() } }, "loop-seatbelt-log-stop"))
            }
        private const val START = "start"
        private const val END = "end"
        private const val MAX_KEPT = 100_000
        private const val MAX_SAID = 300
        private const val MARK_SECONDS = 5L
        private val RETRY = 500.milliseconds
        private val MAX_RETRY = 4.seconds
        private val json = Json { ignoreUnknownKeys = true }

        /** The `eventMessage` of one `ndjson` line of `log stream`, null for its header or a line that is not an event. */
        private fun message(line: String): String? {
            if (!line.startsWith("{")) return null
            val event = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
            return (event["eventMessage"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }

        private fun daemon(
            name: String,
            body: () -> Unit,
        ) {
            Thread(body, name).apply { isDaemon = true }.start()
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
