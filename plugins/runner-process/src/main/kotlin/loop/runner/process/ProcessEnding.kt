package loop.runner.process

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How a runner ends one long lived process, so that what the sandbox denied it is not lost with it: the process first,
 * [exit] or [kill], then the read of its denials, [drain], each with a limit of its own.
 *
 * [events] is the unlimited queue the process's collector, [job], sends every event to, after [observe]. The spec of the
 * launch carries [switch]. Without a sandbox there is nothing to read, so a kill cancels the collector, as it does when no
 * [ProcessGroupLauncher] collects the launch.
 */
class ProcessEnding(
    private val events: ReceiveChannel<ProcessEvent>,
    private val sandboxed: Boolean,
    /** How long the denials may take once the process is gone. */
    private val readLimit: Duration = READ_LIMIT,
) {
    val switch = KillSwitch()

    /** The collector of the launch, null until it is started. */
    var job: Job? = null

    @Volatile private var started = false

    @Volatile private var settled = false

    private var goneSince: TimeMark? = null
    private val read = mutableListOf<ProcessEvent>()

    /** The end of the process with its denials, once the launch gave it, whoever took it from the queue; see [drain]. */
    @Volatile var exited: ProcessEvent.Exited? = null
        private set

    /** True once [drain] found that the launch itself failed, so whether the process is gone is unknown. */
    var failed = false
        private set

    /** Whether the process may have denials that no one reported yet. Final after [drain]: its start can be heard late. */
    val unsettled: Boolean get() = open && started

    /** Whether the launch, even one whose start was not heard yet, may leave denials that no one reported. */
    internal val open: Boolean get() = sandboxed && !settled

    /** Hears each [event] of the launch, in its collector. */
    fun observe(event: ProcessEvent) {
        when (event) {
            is ProcessEvent.Started -> started = true
            is ProcessEvent.Exited -> exited = event
            else -> Unit
        }
    }

    /** The denials of the process were reported. */
    fun settle() {
        settled = true
    }

    /**
     * Gives the process, its stdin closed by the caller, [grace] to exit by itself, then kills it. True when it exited in
     * time, however long the cleanup of its group and its denials then take.
     */
    suspend fun exit(grace: Duration): Boolean {
        val exited = withTimeoutOrNull(grace) { await(switch.exited) } != null
        if (exited) {
            await(switch.ended)
            markGone()
        } else {
            kill()
        }
        return exited
    }

    /**
     * Kills the process and returns once it is gone; its denials are still being read then. The launcher bounds the kill, so
     * this has no limit of its own: a cancel would wait for the same kill, and lose the denials.
     */
    suspend fun kill() {
        if (sandboxed && switch.attached) {
            switch.kill()
            await(switch.ended)
        } else {
            job?.cancelAndJoin()
        }
        markGone()
    }

    /**
     * After [exit] or [kill], every event left in the queue. [exited] is known then, once the sandbox handed back the
     * denials, or those it had read [readLimit] after the process was gone. Safe to call again, after a cancel for
     * example: it returns the same events.
     */
    suspend fun drain(): List<ProcessEvent> {
        val left = readLimit - (goneSince?.elapsedNow() ?: Duration.ZERO)
        if (withTimeoutOrNull(left.coerceAtLeast(Duration.ZERO)) { job?.join() ?: Unit } == null) {
            switch.endRead()
            withTimeoutOrNull(PARTIAL_LIMIT) { job?.join() }
        }
        job?.cancelAndJoin()
        while (true) {
            val next = events.tryReceive()
            if (next.isClosed) failed = next.exceptionOrNull() != null
            read += next.getOrNull() ?: break
        }
        return read.toList()
    }

    /** Waits for [signal] of the switch, or for the end of the launch. */
    private suspend fun await(signal: Deferred<Unit>) {
        val job = job ?: return
        select {
            signal.onAwait {}
            job.onJoin {}
        }
    }

    private fun markGone() {
        if (goneSince == null) goneSince = TimeSource.Monotonic.markNow()
    }

    companion object {
        /**
         * How long the denials of an ended process may take. A read of the unified log took 4 to 17 seconds on a loaded
         * machine, the longest after 1,000 denials.
         */
        val READ_LIMIT: Duration = 60.seconds

        /** Above the launcher's own wait for what an interrupted sandbox had read. */
        private val PARTIAL_LIMIT = 10.seconds
    }
}

/**
 * The ended processes of a session whose denials no turn reported yet, each with the ids [I] of the turn that ended it:
 * a cancelled turn has no one to report to, so the stop of the session does. A turn that reports them itself calls
 * [reported] only once they reached its collector, not while it holds them back for its start event.
 */
class UnreportedEndings<I : Any> {
    private val endings = LinkedHashMap<ProcessEnding, I>()

    /**
     * Keeps [ending] for the stop, unless its denials are reported already or it runs in no sandbox. Its start may not be
     * heard yet, so [ProcessEnding.unsettled] is asked only at the stop.
     */
    @Synchronized
    fun add(
        ending: ProcessEnding,
        ids: I,
    ) {
        if (ending.open) endings.putIfAbsent(ending, ids)
    }

    /** The denials of [ending] were reported. */
    @Synchronized
    fun reported(ending: ProcessEnding) {
        ending.settle()
        endings -= ending
    }

    /** The denials of each of [ended] were reported; [ended] is then empty. */
    fun reported(ended: MutableList<ProcessEnding>) {
        ended.forEach(::reported)
        ended.clear()
    }

    /** Every kept ending, in order, no longer kept. */
    @Synchronized
    fun take(): List<Pair<ProcessEnding, I>> = endings.toList().also { endings.clear() }
}
