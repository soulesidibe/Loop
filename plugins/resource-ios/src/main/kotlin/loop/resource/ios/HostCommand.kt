package loop.resource.ios

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs one short command of the staging, such as `codesign` or `plutil`, on files that agent code wrote. The command and
 * its children never outlive the call, a cancelled one included, and no output of it can fill the memory of `loop run`.
 */
internal object HostCommand {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val READER_WAIT_MS = 1_000L

    /** What a command that ended wrote, and its exit code. */
    class Ended(
        val exitCode: Int,
        val out: String,
        private val err: String,
    ) {
        /** Its last words: what it wrote to stderr, else to stdout. */
        val reason: String get() = err.trim().ifEmpty { out.trim() }
    }

    /** Runs [argv] with [stdin], and [environment] as its whole environment. Throws an [IOException] past [timeout] or [maxBytes]. */
    fun run(
        argv: List<String>,
        cwd: Path? = null,
        environment: Map<String, String> = emptyMap(),
        timeout: Duration = 60.seconds,
        stdin: ByteArray = ByteArray(0),
        maxBytes: Int = MAX_BYTES,
    ): Ended {
        val name = argv.first().substringAfterLast('/')
        val builder = ProcessBuilder(argv).directory(cwd?.toFile())
        builder.environment().apply {
            clear()
            putAll(environment)
        }
        val process = builder.start()
        try {
            val out = Capture(process, process.inputStream, name, maxBytes)
            val err = Capture(process, process.errorStream, name, maxBytes)
            // In the background: a command that does not read all of it would hold this thread past the timeout.
            background { process.outputStream.use { it.write(stdin) } }
            if (!process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) throw IOException("$name timed out after $timeout")
            return Ended(out = out.text(), err = err.text(), exitCode = process.exitValue())
        } finally {
            if (process.isAlive) process.stopAll()
        }
    }

    private fun Process.stopAll() {
        descendants().forEach { it.destroyForcibly() }
        destroyForcibly()
    }

    private fun background(block: () -> Unit): Thread =
        Thread { runCatching(block) }.apply {
            isDaemon = true
            start()
        }

    /** Reads one [stream] of [process] in the background, and stops the process once it wrote more than [maxBytes]. */
    private class Capture(
        process: Process,
        stream: InputStream,
        private val name: String,
        private val maxBytes: Int,
    ) {
        private val bytes = ByteArrayOutputStream()

        @Volatile
        private var tooLarge = false

        private val thread =
            background {
                stream.use {
                    val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = it.read(chunk)
                        if (read < 0) break
                        if (bytes.size() + read > maxBytes) {
                            tooLarge = true
                            process.stopAll()
                            break
                        }
                        bytes.write(chunk, 0, read)
                    }
                }
            }

        fun text(): String {
            thread.join(READER_WAIT_MS)
            if (tooLarge) throw IOException("$name wrote more than $maxBytes bytes")
            if (thread.isAlive) throw IOException("the output of $name did not end")
            return bytes.toString(Charsets.UTF_8)
        }
    }
}
