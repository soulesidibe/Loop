package loop.cli

import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Path

/** The exit code of a refusal for a live run, or for a run file or folder that cannot be read (m1-12, r1-04). */
internal const val EXIT_LIVE_RUN: Int = 2

/**
 * The runs under a `LOOP_HOME` that block a change of the installed build (m1-12, r1-04): `loop install` refuses while
 * any is found, and `loop status --live-runs` reports them for `install.sh`. The run file lock is the only signal, so
 * open attempts in the store never block.
 */
internal sealed interface LiveRunScan {
    /** The run folder [dir] cannot be listed, so a run may be live in it. */
    data class FolderUnreadable(
        val dir: Path,
    ) : LiveRunScan {
        /** Its refusal, without the final period; [then] says what to do after checking it, empty for nothing. */
        fun message(then: String): String = "cannot read the run folder $dir, a run may be in progress. Check it$then"
    }

    /** Every run file was looked at; [blocking] is empty when none is live and all could be read. */
    data class Done(
        val blocking: List<BlockingRun>,
    ) : LiveRunScan
}

/** One run file that blocks: a [Live] run, or a run file that cannot be read, so a run may be in progress. */
internal sealed interface BlockingRun {
    /** Its refusal line; [then] says what to do after stopping or checking it, empty for nothing. */
    fun message(then: String): String =
        when (this) {
            is Live ->
                "a run is in progress for project $project (pid ${record.pid}), workflow ${record.workflow}. " +
                    "Run loop stop ${record.workflow} first$then."
            is Unreadable -> "cannot read the run file $runFile, a run may be in progress. Check it$then."
        }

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
            return LiveRunScan.FolderUnreadable(RunFiles.dirOf(loopHome))
        } catch (e: UncheckedIOException) {
            return LiveRunScan.FolderUnreadable(RunFiles.dirOf(loopHome))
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

/**
 * Whether a run of any project under [loopHome] is live by its run file (op-17), looked at with no lock and no change.
 * A run file that does not read is read once more, as a run may be writing its record, then counts as no run, so a
 * corrupt run file never keeps a reader waiting. A run folder that cannot be listed counts as no run either.
 */
internal fun anyRunLive(loopHome: Path): Boolean =
    try {
        RunFiles.all(loopHome).any { it.peek() is RunFiles.Peek.Live }
    } catch (e: IOException) {
        false
    } catch (e: UncheckedIOException) {
        false
    }
