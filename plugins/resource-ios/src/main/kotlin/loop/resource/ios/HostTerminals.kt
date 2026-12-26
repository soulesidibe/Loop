package loop.resource.ios

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.listDirectoryEntries

/**
 * The terminals open on this Mac when a run starts, which its simulator may not open. macOS gives the number of a closed
 * terminal to the next one, so `xcodebuild` could get a closed one of [listed] for the output of the app, which then could
 * not start. Until [close], this takes each number of [listed] that becomes free.
 */
internal class HostTerminals private constructor(
    val listed: List<Path>,
) : Closeable {
    private val taken = mutableListOf<InputStream>()

    private val watcher =
        thread(isDaemon = true, name = "loop-ios-terminals") {
            try {
                while (true) {
                    try {
                        // The next terminal gets the lowest free number, so one below a listed one may have to be taken first.
                        while (taken.size < MAX_TAKEN && listed.any { !it.exists() }) taken += MAKER.inputStream()
                    } catch (_: IOException) {
                        // No terminal is left to take now, so xcodebuild gets none either. One can close later.
                    }
                    Thread.sleep(POLL_MS)
                }
            } catch (_: InterruptedException) {
                // Closed.
            }
        }

    override fun close() {
        watcher.interrupt()
        watcher.join()
        taken.forEach { runCatching { it.close() } }
    }

    companion object {
        private val MAKER = Path.of("/dev/ptmx")
        private const val POLL_MS = 50L
        private const val MAX_TAKEN = 64

        fun open(): HostTerminals =
            HostTerminals(
                Path
                    .of("/dev")
                    .listDirectoryEntries("ttys[0-9][0-9][0-9]*")
                    .filter(Files::exists)
                    .sorted(),
            )
    }
}
