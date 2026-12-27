package loop.runner.process

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import loop.api.IncompleteDenialsException
import loop.api.RunnerEvent.Output.Stream
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What to start: [argv] run in [cwd] with exactly [environment] (nothing is inherited from
 * the host, see [hostEnvironment]), [stdin] written then closed. With [stdinLines] (m3-07),
 * stdin stays open after [stdin]: each text received from the channel is written and flushed
 * as it comes, and stdin is closed once the channel is closed. With [sandbox] (m5-18), the command starts wrapped in the
 * attempt's sandbox under its profile, see [ProcessGroupLauncher]. With [kill], the caller can kill the process and still
 * get its end, which a cancelled collection cannot.
 */
data class LaunchSpec(
    val argv: List<String>,
    val cwd: Path,
    val environment: Map<String, String>,
    val stdin: String = "",
    val stdinLines: ReceiveChannel<String>? = null,
    val sandbox: SandboxLaunch? = null,
    val kill: KillSwitch? = null,
)

/**
 * Kills one launched process without cancelling its collection, so what the sandbox denied it still comes on
 * [ProcessEvent.Exited]. One switch serves one [ProcessGroupLauncher.launch]. Every call may come from any thread, at any
 * time and more than once: before the start nothing is started, and after the end nothing happens.
 */
class KillSwitch {
    internal val asked = CompletableDeferred<Unit>()
    internal val readEnded = CompletableDeferred<Unit>()
    internal val ended = CompletableDeferred<Unit>()

    /** The process itself exited, or was never started; the cleanup of its group may still run, see [ended]. */
    internal val exited = CompletableDeferred<Unit>()

    /** Whether a launcher heard of this switch: a kill before that must cancel the collection. */
    @Volatile internal var attached = false

    /** Asks for the kill, SIGTERM then SIGKILL to the group as after a cancel, and returns at once. */
    fun kill() {
        asked.complete(Unit)
    }

    /** Ends the wait for the sandbox's denials: those read until now come on [ProcessEvent.Exited], incomplete. */
    fun endRead() {
        readEnded.complete(Unit)
    }

    /**
     * Waits until the process is gone and its group cleaned up, however it ended, or was never started. Its denials may
     * still be read then, so [ProcessEvent.Exited] can come later. The kill has its own bounds: what survives SIGKILL is
     * reported as a `loop:` line and not waited for.
     */
    internal suspend fun awaitGone() = ended.await()

    /** The process is gone, or was never started. */
    internal fun gone() {
        exited.complete(Unit)
        ended.complete(Unit)
    }
}

/** The attempt's [sandbox] and the [profile] its process runs under (m5-18), both from the core. */
data class SandboxLaunch(
    val sandbox: Sandbox,
    val profile: SandboxProfile,
)

/** What a launched process did, in order. */
sealed interface ProcessEvent {
    /** The process started with [pid], which is also its session and process group id. */
    data class Started(
        val pid: Long,
    ) : ProcessEvent

    /** The process could not be started; nothing follows. */
    data class SpawnFailed(
        val message: String,
    ) : ProcessEvent

    /** One line on [stream]. Problems met while cleaning up arrive as `loop:` lines on stderr. */
    data class Line(
        val stream: Stream,
        val text: String,
    ) : ProcessEvent

    /**
     * The process exited with [exitCode], its group is cleaned up and every line it wrote came before this; the sandbox's
     * denials are read only now, which can take a minute, then [Exited] comes. Only a launch with [LaunchSpec.kill]
     * gives it, to a caller that must not wait for the denials.
     */
    data class Ended(
        val exitCode: Int,
    ) : ProcessEvent

    /**
     * The process exited with [exitCode] and its group is cleaned up; always the last event. [denials] are what the
     * sandbox denied the process, in order (m5-18), always empty without a sandbox. [incomplete] says when the launcher
     * or sandbox detected a gap (denials past the cap, a missing or failed marker, an unreadable log, or a timeout),
     * null when none was detected; a runner reports it as `RunnerEvent.SandboxDenialsIncomplete`. For a log backed
     * provider such as Seatbelt, a null [incomplete] still means a best effort lower bound, not proof that nothing was
     * missed under load.
     */
    data class Exited(
        val exitCode: Int,
        val denials: List<SandboxDenial> = emptyList(),
        val incomplete: IncompleteDenials? = null,
    ) : ProcessEvent
}

/**
 * The sandbox's denials of a process are not all known (m5-18): [dropped] denials past the launcher's cap were left out,
 * or null when how many are missing is unknown: the sandbox could not hand them back at all, failing or not answering in
 * time, or handed back only those it read (m5-38). [reason] says which.
 */
data class IncompleteDenials(
    val dropped: Int?,
    val reason: String,
)

/**
 * Starts processes in their own process group and cleans the group up after them.
 *
 * Process group: the process runs in its own session, started through `perl` (required on
 * PATH) calling `setsid`, so its process group id is its pid and it has no controlling
 * terminal. Every process it starts, children and grandchildren through other scripts
 * alike, stays in that group unless it leaves on purpose (for example with `setsid` itself).
 *
 * If perl cannot be started the flow emits [ProcessEvent.SpawnFailed]; if setsid or exec
 * fails the launcher exits 127 with a `loop:` line on stderr.
 *
 * End of a process: once it exits, with any exit code, background work it left always gets
 * SIGTERM through the group, and output is read for at most [drainTimeout] more, so a
 * process that keeps stdout open cannot hold the flow open. Cancelling the collection sends
 * SIGTERM to the group. In both cases a group still alive after [gracePeriod] gets SIGKILL.
 * Descendants seen in periodic snapshots are killed too, a second net for processes that
 * left the group. A signal that cannot be sent, or processes still alive after SIGKILL, are
 * reported as `loop:` lines on stderr before [ProcessEvent.Exited], or through [warn] after
 * a cancel, when no event can be emitted any more.
 *
 * A caller applies its own timeouts by cancelling the collection: the group is killed the
 * same way. [LaunchSpec.kill] kills it the same way too, but the collection goes on: the last output, the denials and
 * [ProcessEvent.Exited] still come, with the exit code [SURVIVED] for a process that not even SIGKILL ended. Such a launch
 * also says [ProcessEvent.Ended] before it reads the denials.
 *
 * Lines (bl-128): a line of stdout or stderr longer than [maxLineBytes] bytes, [MAX_LINE_BYTES]
 * by default, the protocol limit of the Codex app server, is dropped, never held whole in
 * memory: a `loop:` line on stderr names its stream and its size in its place, and reading
 * goes on with the next line.
 *
 * Sandbox (m5-18): with [LaunchSpec.sandbox], the command is wrapped by the sandbox under its profile before the start,
 * so the setsid launcher execs the wrapped command: the sandboxed process starts in a new session with no controlling
 * terminal, and every child inherits the sandbox. Once the process exited and its group was cleaned up, the sandbox's
 * denials come back on [ProcessEvent.Exited], at most [maxDenials] of them, waited for at most [denialsTimeout]. Past the
 * cap, the rest are counted, and a sandbox that fails or does not answer in time leaves them unknown: either way
 * [ProcessEvent.Exited.incomplete] says so, after a `loop:` line on stderr. A sandbox that cannot apply its profile fails
 * the start with [ProcessEvent.SpawnFailed] naming its kind. Any failure of the sandbox is caught, an `Error` included,
 * but a cancellation. A cancelled collection emits nothing more, so its denials are not asked for. Whatever happens after
 * the wrap, a failed start and a cancellation included, the launcher then calls [SandboxedCommand.release] (m5-38).
 *
 * Containers: Loop needs an init that reaps orphans (`docker run --init`, tini), otherwise
 * zombie members keep the group probe true until [gracePeriod] ends.
 */
class ProcessGroupLauncher(
    private val gracePeriod: Duration = 2.seconds,
    private val drainTimeout: Duration = 500.milliseconds,
    private val signaller: GroupSignaller = ShellGroupSignaller,
    private val warn: (String) -> Unit = { line -> System.err.println(line) },
    /** Starts the built process; a seam for tests. */
    private val start: (ProcessBuilder) -> Process = { it.start() },
    private val maxLineBytes: Int = MAX_LINE_BYTES,
    /** The longest wait for a sandbox's denials once the process ended (m5-18). */
    private val denialsTimeout: Duration = DENIALS_TIMEOUT,
    /** The most denials one process hands back (m5-18); the rest are counted, not kept. */
    private val maxDenials: Int = MAX_DENIALS,
) {
    /** A cold flow: collecting it starts the process, cancelling the collection kills its group. */
    fun launch(spec: LaunchSpec): Flow<ProcessEvent> =
        channelFlow {
            spec.kill?.attached = true
            val wrapped =
                try {
                    spec.sandbox?.let { (sandbox, profile) -> sandbox.wrap(SandboxCommand(spec.argv, spec.cwd, spec.environment), profile) }
                } catch (e: CancellationException) {
                    spec.kill?.gone()
                    throw e
                } catch (e: Throwable) {
                    spec.kill?.gone()
                    send(
                        ProcessEvent.SpawnFailed(
                            "the ${spec.sandbox?.sandbox?.kind} sandbox cannot wrap the command: ${e.message ?: e::class.simpleName}",
                        ),
                    )
                    return@channelFlow
                }
            // The sandbox may hold a reader of the process's denials: freed whatever happens from here (m5-38).
            try {
                val builder =
                    ProcessBuilder(listOf("perl", "-MPOSIX=setsid", "-e", LAUNCHER) + (wrapped?.argv ?: spec.argv))
                        .directory(spec.cwd.toFile())
                builder.environment().apply {
                    clear()
                    putAll(wrapped?.environment ?: spec.environment)
                }

                // An already cancelled collection, or one already asked to kill, never spawns a process.
                ensureActive()
                if (spec.kill?.asked?.isCompleted == true) return@channelFlow
                // A quick blocking call on the collector's dispatcher, so nothing suspends between the
                // start and the try that stops the group. The next cancellable point is inside that try.
                val process =
                    try {
                        start(builder)
                    } catch (e: IOException) {
                        send(ProcessEvent.SpawnFailed("loop requires perl on PATH: ${e.message}"))
                        return@channelFlow
                    }
                // The launcher execs the command in place after setsid, so the session and group ids are the pid.
                val pgid = process.pid()

                // Readers live outside the flow's scope: a blocking read on a pipe held by an
                // orphaned process cannot be interrupted, so the flow must be able to stop waiting.
                val readers = CoroutineScope(Dispatchers.IO + Job())
                val seen: MutableSet<ProcessHandle> = ConcurrentHashMap.newKeySet()
                // Unbounded so the readers never wait on a slow collector; closed when the flow stops reading.
                val lines = Channel<ProcessEvent.Line>(Channel.UNLIMITED)
                val dropped = AtomicInteger()
                // Problems met while killing the group, in order and without repeats.
                val problems = LinkedHashSet<String>()
                var cleanedUp = false
                var reported = false
                var killed = false
                var killer: Job? = null

                // A process that survived the SIGKILL of [killer] gets no second kill, which would only wait and report again.
                suspend fun cleanUp() {
                    if (killed && process.isAlive) process.destroy() else killTree(process, pgid, seen, problems)
                }
                try {
                    send(ProcessEvent.Started(pgid))
                    val forwarder = launch { for (line in lines) send(line) }
                    readers.launch { writeStdin(process, spec.stdin, spec.stdinLines) }
                    val stdout = readers.launch { drain(process.inputStream, Stream.Stdout, lines, dropped) }
                    val stderr = readers.launch { drain(process.errorStream, Stream.Stderr, lines, dropped) }
                    readers.launch { trackDescendants(process, seen) }
                    killer =
                        spec.kill?.let { kill ->
                            launch {
                                kill.asked.await()
                                withContext(NonCancellable) {
                                    killTree(process, pgid, seen, problems, keepOutput = true)
                                    killed = true
                                }
                            }
                        }
                    val exitCode = awaitExit(process, killer)
                    spec.kill?.exited?.complete(Unit)
                    // A kill under way ends first, it cannot be cancelled: two at once would both write the problems.
                    killer?.cancelAndJoin()
                    // Background work left by the process ends with it. Signalled before the drain so
                    // the pipes it holds close and the drain rarely needs its timeout.
                    val term = if (killed && process.isAlive) null else signalGroup(pgid, SIGTERM)
                    if (term is GroupSignalResult.Failed) problems += cannotSignal(pgid, term)
                    // The drain timeout starts once the process has exited.
                    val drained = withTimeoutOrNull(drainTimeout) { joinAll(stdout, stderr) } != null
                    lines.close()
                    forwarder.join()
                    if (!drained) {
                        val message = "loop: output drain timed out after $drainTimeout, ${dropped.get()} lines dropped so far"
                        send(ProcessEvent.Line(Stream.Stderr, message))
                    }
                    // Killed before the exit is reported, so what went wrong still reaches the collector.
                    cleanUp()
                    cleanedUp = true
                    spec.kill?.ended?.complete(Unit)
                    problems.forEach { send(ProcessEvent.Line(Stream.Stderr, it)) }
                    if (spec.kill != null) send(ProcessEvent.Ended(exitCode))
                    val handed =
                        if (wrapped != null &&
                            spec.sandbox != null
                        ) {
                            denialsOf(spec.sandbox.sandbox.kind, wrapped, readers, spec.kill)
                        } else {
                            null
                        }
                    handed?.incomplete?.let { send(ProcessEvent.Line(Stream.Stderr, "loop: ${it.reason}")) }
                    reported = true
                    send(ProcessEvent.Exited(exitCode, handed?.denials.orEmpty(), handed?.incomplete))
                } finally {
                    // A cancel during a kill: it ends first here too.
                    withContext(NonCancellable) { killer?.cancelAndJoin() }
                    if (!cleanedUp) cleanUp()
                    // Cancelled before the problems were emitted: the collector is gone, so they go to the log.
                    if (!reported) problems.forEach(warn)
                    readers.cancel()
                }
            } finally {
                spec.kill?.gone()
                wrapped?.let { runCatching { it.release() } }
            }
        }

    /** The exit code of [process], or [SURVIVED] when it is still alive once [killer] gave up on it. */
    private suspend fun awaitExit(
        process: Process,
        killer: Job?,
    ): Int {
        if (killer == null) return runInterruptible(Dispatchers.IO) { process.waitFor() }
        return coroutineScope {
            val exit = async(Dispatchers.IO) { runInterruptible { process.waitFor() } }
            val code =
                select {
                    exit.onAwait { it }
                    killer.onJoin { null }
                } ?: withTimeoutOrNull(KILL_SETTLE_MS) { exit.await() }
            exit.cancel()
            code ?: SURVIVED
        }
    }

    /** The denials a [wrapped] command handed back, with what of them is lost. */
    private data class Handed(
        val denials: List<SandboxDenial>,
        val incomplete: IncompleteDenials?,
    )

    /**
     * What the sandbox of [kind] denied the ended process, at most [maxDenials], asked for in [scope], which outlives the
     * wait. At [denialsTimeout], or when [kill] ends the read, the sandbox is interrupted, and what it had read by then is
     * kept, waited for at most [PARTIAL_WAIT], so a sandbox that ignores the interrupt cannot hold the flow.
     */
    private suspend fun denialsOf(
        kind: String,
        wrapped: SandboxedCommand,
        scope: CoroutineScope,
        kill: KillSwitch?,
    ): Handed {
        // Apart from the job, whose cancel would drop what an interrupted sandbox still hands back.
        val answer = CompletableDeferred<Result<List<SandboxDenial>>>()
        val asked = scope.launch { runInterruptible { answer.complete(runCatching { wrapped.denials() }) } }
        // Ended before the read began: nothing to wait for.
        asked.invokeOnCompletion { answer.complete(Result.failure(CancellationException("the denials were not read"))) }
        val result =
            withTimeoutOrNull(denialsTimeout) {
                select {
                    answer.onAwait { it }
                    kill?.readEnded?.onAwait { null }
                }
            }
        if (result == null) {
            asked.cancel()
            val late = withTimeoutOrNull(PARTIAL_WAIT) { answer.await() }
            val partial = late?.getOrElse { (it as? IncompleteDenialsException)?.denials }.orEmpty()
            val what = if (partial.isEmpty()) "did not hand back its denials" else "handed back only some of its denials"
            val limit = if (kill?.readEnded?.isCompleted == true) "before Loop stopped waiting" else "within $denialsTimeout"
            return Handed(partial.take(maxDenials), IncompleteDenials(null, "the $kind sandbox $what $limit"))
        }
        val denials =
            result.getOrElse { e ->
                if (e is CancellationException) throw e
                if (e is IncompleteDenialsException) {
                    // Those it read are kept, the cap still applies, and how many are missing is unknown.
                    val reason = "the $kind sandbox read only some of its denials: ${e.message}"
                    return Handed(e.denials.take(maxDenials), IncompleteDenials(null, reason))
                }
                return Handed(emptyList(), IncompleteDenials(null, "the $kind sandbox could not hand back its denials: ${e.message ?: e}"))
            }
        if (denials.size <= maxDenials) return Handed(denials, null)
        val reason = "the sandbox handed back ${denials.size} denials, more than the $maxDenials kept"
        return Handed(denials.take(maxDenials), IncompleteDenials(denials.size - maxDenials, reason))
    }

    private suspend fun writeStdin(
        process: Process,
        stdin: String,
        more: ReceiveChannel<String>?,
    ) {
        try {
            process.outputStream.use { out ->
                out.write(stdin.toByteArray(Charsets.UTF_8))
                out.flush()
                more?.let { texts ->
                    for (text in texts) {
                        out.write(text.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                }
            }
        } catch (ignored: IOException) {
            // The process exited or closed stdin before reading all of it. Its exit code tells the outcome.
        }
    }

    /**
     * Reads [input] to its end; lines read after [lines] is closed are counted in [dropped]. A line longer than
     * [maxLineBytes] is replaced by a `loop:` line on stderr.
     */
    private fun drain(
        input: InputStream,
        stream: Stream,
        lines: SendChannel<ProcessEvent.Line>,
        dropped: AtomicInteger,
    ) {
        try {
            input.use {
                val reader = BoundedLineReader(it, maxLineBytes)
                while (true) {
                    val line =
                        when (val read = reader.next() ?: break) {
                            is BoundedLineReader.Read.Line -> ProcessEvent.Line(stream, read.text)
                            is BoundedLineReader.Read.TooLong -> ProcessEvent.Line(Stream.Stderr, tooLong(stream, read.bytes))
                        }
                    if (lines.trySend(line).isClosed) dropped.incrementAndGet()
                }
            }
        } catch (ignored: IOException) {
            // The stream was closed while the process was being killed.
        }
    }

    /**
     * Records the process's descendants every [SNAPSHOT_MS] while it runs: once the process or
     * an intermediate process exits, its children are reparented and no longer listed.
     * Best effort, a child spawned and orphaned between two snapshots is missed. The process
     * group is the main net, this one only matters for processes that left the group.
     */
    private suspend fun trackDescendants(
        process: Process,
        seen: MutableSet<ProcessHandle>,
    ) {
        while (process.isAlive) {
            process.toHandle().descendants().forEach { seen += it }
            delay(SNAPSHOT_MS)
        }
    }

    /**
     * Kills the process group [pgid] and the descendants seen in snapshots: SIGTERM first,
     * then SIGKILL when something is still alive after [gracePeriod]. Returns at once when
     * the group is known to be empty and nothing else is alive. A signal that could not be
     * sent never counts as an empty group. Problems are added to [problems]. With [keepOutput], what the process writes
     * on SIGTERM can still be read: [Process.destroy] would close its streams.
     */
    private suspend fun killTree(
        process: Process,
        pgid: Long,
        seen: Set<ProcessHandle>,
        problems: MutableSet<String>,
        keepOutput: Boolean = false,
    ) {
        withContext(NonCancellable) {
            // Snapshot before the root dies, once it is gone its children are reparented and no longer listed.
            val descendants = (process.toHandle().descendants().toList() + seen).distinct()
            val term = signalGroup(pgid, SIGTERM)
            if (term is GroupSignalResult.Failed) problems += cannotSignal(pgid, term)
            if (term == GroupSignalResult.Empty && !process.isAlive && descendants.none { it.isAlive }) {
                return@withContext
            }
            descendants.forEach { it.destroy() }
            if (keepOutput) process.toHandle().destroy() else process.destroy()
            val settled =
                withTimeoutOrNull(gracePeriod) {
                    while (process.isAlive || descendants.any { it.isAlive } || !groupEmpty(pgid)) delay(POLL_MS)
                } != null
            if (settled) return@withContext
            sendKill(pgid, problems)
            descendants.filter { it.isAlive }.forEach { it.destroyForcibly() }
            if (process.isAlive) process.destroyForcibly()
            reportSurvivors(process, pgid, descendants, problems)
        }
    }

    /** SIGKILL to the group, retried once when it could not be sent. */
    private suspend fun sendKill(
        pgid: Long,
        problems: MutableSet<String>,
    ) {
        repeat(KILL_ATTEMPTS) { attempt ->
            val kill = signalGroup(pgid, SIGKILL)
            if (kill !is GroupSignalResult.Failed) return
            problems += cannotSignal(pgid, kill)
            if (attempt < KILL_ATTEMPTS - 1) delay(POLL_MS)
        }
    }

    /** Waits briefly for SIGKILL to take effect, then reports the group and the pids still alive. */
    private suspend fun reportSurvivors(
        process: Process,
        pgid: Long,
        descendants: List<ProcessHandle>,
        problems: MutableSet<String>,
    ) {
        val gone =
            withTimeoutOrNull(KILL_SETTLE_MS) {
                while (process.isAlive || descendants.any { it.isAlive } || !groupEmpty(pgid)) delay(POLL_MS)
            } != null
        if (gone) return
        val pids = (listOf(process.toHandle()) + descendants).filter { it.isAlive }.map { it.pid() }
        problems += "loop: processes still alive after SIGKILL in process group $pgid, known pids: $pids"
    }

    /** True only when the probe says the group has no member; a failed probe counts as not empty. */
    private suspend fun groupEmpty(pgid: Long): Boolean = signalGroup(pgid, SIGNAL_PROBE) == GroupSignalResult.Empty

    private suspend fun signalGroup(
        pgid: Long,
        signal: String,
    ): GroupSignalResult = withContext(Dispatchers.IO) { signaller.signal(pgid, signal) }

    private fun tooLong(
        stream: Stream,
        bytes: Long,
    ): String {
        val name = if (stream == Stream.Stdout) "stdout" else "stderr"
        return "loop: a $name line of $bytes bytes was dropped, longer than the maximum of $maxLineBytes bytes"
    }

    private fun cannotSignal(
        pgid: Long,
        failed: GroupSignalResult.Failed,
    ): String = "loop: could not signal process group $pgid: ${failed.message}"

    companion object {
        /** The longest line kept by default, 10 MB, the max line size of spec 10.1 for the Codex app server. */
        const val MAX_LINE_BYTES: Int = 10 * 1024 * 1024

        /** The most denials kept for one process by default; the audit names a process with more as incomplete. */
        const val MAX_DENIALS: Int = 1000

        /**
         * The longest wait for a sandbox's denials by default, a guard against a provider that ignores the interrupt: above
         * the Seatbelt provider's own bound, 2 minutes of reads of the unified log of a loaded machine (m5-38), so the provider
         * decides when its denials are unknown.
         */
        val DENIALS_TIMEOUT: Duration = 4.minutes

        /** The exit code of a process that is still alive after SIGKILL, so has none: 128 and the number of SIGKILL. */
        const val SURVIVED: Int = 137

        /** How long an interrupted sandbox gets to hand back the denials it had read. */
        private val PARTIAL_WAIT = 3.seconds

        private const val POLL_MS = 100L
        private const val SNAPSHOT_MS = 200L
        private const val KILL_SETTLE_MS = 500L
        private const val KILL_ATTEMPTS = 2
        private const val SIGTERM = "TERM"
        private const val SIGKILL = "KILL"
        private const val SIGNAL_PROBE = "0"

        /**
         * Perl script that makes the process a session and process group leader, then execs
         * its arguments in place, so the pid, the session id and the group id are the same.
         * Exits 127 with a `loop:` line on stderr if setsid or exec fails.
         */
        private const val LAUNCHER =
            "defined(setsid()) or do { print STDERR \"loop: setsid failed: \$!\\n\"; POSIX::_exit(127) }; " +
                "exec { \$ARGV[0] } @ARGV; " +
                "print STDERR \"loop: exec failed: \$!\\n\"; POSIX::_exit(127)"
    }
}

/** What sending a signal to a process group found. */
sealed interface GroupSignalResult {
    /** The group had at least one member. */
    data object Members : GroupSignalResult

    /** The group has no member left (ESRCH). */
    data object Empty : GroupSignalResult

    /** The signal could not be sent, so the group's state is unknown. */
    data class Failed(
        val message: String,
    ) : GroupSignalResult
}

/** Sends a signal (`TERM`, `KILL`, or `0` to probe) to every process of a group. Blocking. */
fun interface GroupSignaller {
    fun signal(
        pgid: Long,
        signal: String,
    ): GroupSignalResult
}

/**
 * Signals a group with the POSIX `kill` builtin, the same in dash and bash. Exit 0 means the
 * group had members; a nonzero exit with "No such process" on stderr means it is empty; any
 * other outcome is a failure, one that takes longer than [LIMIT] included. The C locale keeps that message in English.
 */
object ShellGroupSignaller : GroupSignaller {
    /** Above the minute and more one `sh` can take on a very loaded machine: a guard against one that never ends. */
    private val LIMIT = 2.minutes

    /** Sends signal `$1` to process group `$2`. */
    private const val KILL_GROUP = "kill -s \"\$1\" -- \"-\$2\""
    private const val NO_SUCH_PROCESS = "No such process"

    override fun signal(
        pgid: Long,
        signal: String,
    ): GroupSignalResult = signal(pgid, signal, "sh", LIMIT)

    internal fun signal(
        pgid: Long,
        signal: String,
        shell: String,
        limit: Duration,
    ): GroupSignalResult =
        try {
            val builder =
                ProcessBuilder(shell, "-c", KILL_GROUP, "sh", signal, pgid.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            builder.environment()["LC_ALL"] = "C"
            val kill = builder.start()
            kill.outputStream.close()
            // Its one line fits the pipe, so it is read after the end.
            if (kill.waitFor(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                val stderr =
                    kill.errorStream
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                        .trim()
                val exitCode = kill.exitValue()
                when {
                    exitCode == 0 -> GroupSignalResult.Members
                    NO_SUCH_PROCESS in stderr -> GroupSignalResult.Empty
                    else -> GroupSignalResult.Failed("kill exited $exitCode: $stderr")
                }
            } else {
                kill.destroyForcibly()
                GroupSignalResult.Failed("the kill command did not end within $limit")
            }
        } catch (e: IOException) {
            GroupSignalResult.Failed(e.message ?: "cannot start sh")
        }
}
