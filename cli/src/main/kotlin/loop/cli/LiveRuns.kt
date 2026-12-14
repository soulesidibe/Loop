package loop.cli

import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Path

/**
 * The runs under a `LOOP_HOME` that block a change of the installed build (m1-12, r1-04): `loop install` refuses while
 * any is found, and `loop status --live-runs` reports them for `install.sh`. The run file lock is the only signal, so
 * open attempts in the store never block.
 */
internal sealed interface LiveRunScan {
    /** The run folder [dir] cannot be listed, so a run may be live in it. */
    data class FolderUnreadable(
        val dir: Path,
        val error: Throwable,
    ) : LiveRunScan

    /** Every run file was looked at; [blocking] is empty when none is live and all could be read. */
    data class Done(
        val blocking: List<BlockingRun>,
    ) : LiveRunScan
}

/** One run file that blocks: a [Live] run, or a run file that cannot be read, so a run may be in progress. */
internal sealed interface BlockingRun {
    data class Live(
        val project: String,
        val record: RunRecord,
    ) : BlockingRun

    data class Unreadable(
        val runFile: Path,
    ) : BlockingRun
}

/**
 * Probes the run file of every project under [loopHome]. A stale run file is removed when [removeStale] is true, as
 * `loop stop` does, and left in place otherwise, so `loop status --live-runs` stays read only.
 */
internal fun scanLiveRuns(
    loopHome: Path,
    removeStale: Boolean,
): LiveRunScan {
    val runs =
        try {
            RunFiles.all(loopHome)
        } catch (e: IOException) {
            return LiveRunScan.FolderUnreadable(RunFiles.dirOf(loopHome), e)
        } catch (e: UncheckedIOException) {
            return LiveRunScan.FolderUnreadable(RunFiles.dirOf(loopHome), e.cause ?: e)
        }
    val blocking =
        runs.mapNotNull { files ->
            val probe =
                try {
                    files.probe(removeStale)
                } catch (e: IOException) {
                    RunFiles.Probe.Unreadable(e)
                }
            when (probe) {
                is RunFiles.Probe.Live ->
                    BlockingRun.Live(
                        files.runFile.fileName
                            .toString()
                            .removeSuffix(".json"),
                        probe.record,
                    )
                is RunFiles.Probe.Unreadable -> BlockingRun.Unreadable(files.runFile)
                RunFiles.Probe.Nothing, is RunFiles.Probe.Stale -> null
            }
        }
    return LiveRunScan.Done(blocking)
}
