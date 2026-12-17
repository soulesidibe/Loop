package loop.cli

import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.core.machine.MachineConfig
import loop.core.machine.MachineLimits
import loop.core.operator.MachineProject
import loop.core.trackers.TrackersConfig
import loop.store.SqliteEventStore
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.cancellation.CancellationException

/**
 * Opens the machine store under [loopHome] as a reader that can never write (op-17), for the machine wide views, which
 * read no `WORKFLOW.md`: a bare issue id is the `default` tracker's. A failure's message is the sentence `cannot open
 * the store at <file>: <reason>`.
 */
internal fun machineReadOnlyStore(loopHome: Path): Result<SqliteEventStore> {
    val file = loopHome.resolve(SqliteEventStore.FILE_NAME)
    return SqliteEventStore
        .openReadOnly(loopHome, Redactor.NONE, issueIdForms(TrackersConfig.DEFAULT_ID))
        .fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(IllegalStateException("cannot open the store at $file: ${it.sentence()}", it)) },
        )
}

/**
 * Every project of the Loop home [loopHome] (op-17), in id order: each project the [store] holds a row of, and each
 * whose run file is under `runs/`, so a run that recorded nothing yet is counted too. Each with the run its run file
 * names as live, the `WORKFLOW.md` of that run, whether a drain was asked of it, and why its run file could not be read.
 */
internal suspend fun machineProjects(
    loopHome: Path,
    store: SqliteEventStore,
): Result<List<MachineProject>> {
    val stored = store.projectIds().getOrElse { return Result.failure(it) }
    val withRunFiles =
        try {
            RunFiles.all(loopHome).map {
                ProjectId(
                    it.runFile.fileName
                        .toString()
                        .removeSuffix(".json"),
                )
            }
        } catch (e: IOException) {
            emptyList()
        } catch (e: UncheckedIOException) {
            emptyList()
        }
    val ids = (stored + withRunFiles).distinct().sortedBy { it.value }
    return Result.success(ids.map { machineProject(loopHome, it) })
}

/** The project [id] of [loopHome] as its run file shows it now (op-17). */
private fun machineProject(
    loopHome: Path,
    id: ProjectId,
): MachineProject {
    val files = RunFiles(loopHome, id)
    val peek =
        try {
            files.peek()
        } catch (e: IOException) {
            RunFiles.Peek.Unreadable(e)
        }
    return when (peek) {
        is RunFiles.Peek.Live ->
            MachineProject(id, RunId(peek.record.runId), peek.record.workflow, files.drainRequested(peek.record.runId))
        is RunFiles.Peek.Gone -> MachineProject(id, null, peek.record.workflow)
        is RunFiles.Peek.Unreadable ->
            MachineProject(id, null, runFileError = "cannot read the run file at ${files.runFile}: ${peek.error.sentence()}")
        RunFiles.Peek.Nothing -> MachineProject(id, null)
    }
}

/**
 * The machine's limits read from `<LOOP_HOME>/config.yaml`, null without a machine config, and why the config did not
 * read when it did not: the limits are then the defaults, as in `loop status`. It never throws.
 */
internal fun readMachineLimits(loopHome: Path): Pair<MachineLimits?, String?> {
    val file = MachineConfig.file(loopHome)
    val unread = { error: Throwable -> MachineLimits() to "cannot read $file: ${error.sentence()}, the default limits are used" }
    return try {
        if (!Files.exists(file)) return null to null
        MachineConfig.read(loopHome).fold(onSuccess = { (it ?: MachineLimits()) to null }, onFailure = unread)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        unread(e)
    }
}
