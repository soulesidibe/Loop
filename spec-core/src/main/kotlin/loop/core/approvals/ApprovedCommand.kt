package loop.core.approvals

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import loop.api.AttemptId
import loop.core.broker.AttemptLedgers
import loop.core.trackers.NamespacedId
import loop.core.verify.CheckProcess
import loop.core.workflow.CheckConfig
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Why Loop stopped an approved command before it ended (m5-31): the agent's turn ended, or its attempt did. */
enum class RunStop(
    val wire: String,
) {
    TurnEnded("turn_ended"),
    AttemptEnded("attempt_ended"),
}

/** What became of one approved command (m5-31). */
sealed interface ApprovedOutcome {
    /** Loop did not start it, for [reason], one sentence without its final period. The request can be asked again. */
    data class Refused(
        val reason: String,
    ) : ApprovedOutcome

    /**
     * Loop ran it: its [exitCode] when it ended by itself, [timedOut] when Loop stopped it at its timeout, after
     * [durationMs], with the tail of its [output], and [outputCut] when its head was dropped.
     */
    data class Ran(
        val exitCode: Int?,
        val timedOut: Boolean,
        val durationMs: Long,
        val output: String,
        val outputCut: Boolean,
    ) : ApprovedOutcome

    /**
     * Loop stopped it before it ended, at [why], after [durationMs]. [joined] is false when its run had not ended
     * [ApprovedRuns.STOP_WAIT] after the stop, so its processes may have outlived it.
     */
    data class Stopped(
        val why: RunStop,
        val durationMs: Long,
        val joined: Boolean,
    ) : ApprovedOutcome
}

/**
 * Runs a command a human approved in the middle of a run (m5-31, story 162): Loop runs it host side, never the agent's
 * own process, since a Seatbelt profile cannot widen a running process. It runs through the attempt's check runner
 * ([ApprovalAttempt.checks], the one its verification uses), so in the attempt's workspace, in the check profile of
 * m5-23 when the workflow has a sandbox, with the agent env policy and the attempt's ids only, and with the timeout of
 * its `approvals.commands` entry, past which it is stopped. Only a command of the attempt's own `approvals.commands`
 * runs, compared as written: any other is refused, whatever the store says was approved.
 */
class ApprovedCommand {
    /** Why [command] cannot run for [attempt], checked before its run starts; null when it can. */
    fun refusal(
        attempt: ApprovalAttempt,
        command: String,
    ): String? =
        when {
            attempt.commands.none { it.run == command } -> notListed(command)
            attempt.workspace == null -> NO_WORKSPACE
            attempt.checks() == null -> NO_CHECKS
            else -> null
        }

    /** Runs [command] for [attempt], approved by a human; a refusal when it cannot run or could not start. */
    suspend fun run(
        attempt: ApprovalAttempt,
        command: String,
    ): ApprovedOutcome {
        val entry = attempt.commands.firstOrNull { it.run == command } ?: return ApprovedOutcome.Refused(notListed(command))
        val workspace = attempt.workspace ?: return ApprovedOutcome.Refused(NO_WORKSPACE)
        val checks = attempt.checks() ?: return ApprovedOutcome.Refused(NO_CHECKS)
        val result = checks.run(CheckConfig.Command(entry.run, entry.timeoutMs), workspace, env(attempt), CheckProcess.CHECK)
        result.startError?.let { return ApprovedOutcome.Refused("Loop could not start it in your workspace: ${it.trimEnd('.')}") }
        val output = result.output
        val cut = output.length > OUTPUT_MAX
        return ApprovedOutcome.Ran(
            exitCode = result.exitCode,
            timedOut = result.timedOut,
            durationMs = result.durationMs,
            output = if (cut) output.takeLast(OUTPUT_MAX) else output,
            outputCut = cut || result.outputTruncated,
        )
    }

    private fun notListed(command: String) = "\"$command\" is not a command of the attempt's approvals.commands"

    /** The Loop variables of the command, those of a check: the issue and attempt ids, never the tool config. */
    private fun env(attempt: ApprovalAttempt): Map<String, String> =
        listOfNotNull(
            "LOOP_ISSUE_ID" to NamespacedId.nativeOf(attempt.issueId),
            "LOOP_ISSUE_IDENTIFIER" to attempt.identifier,
            NamespacedId.trackerOf(attempt.issueId)?.let { "LOOP_TRACKER_ID" to it },
            "LOOP_PROJECT_ID" to attempt.projectId.value,
            "LOOP_RUN_ID" to attempt.runId.value,
            "LOOP_ATTEMPT_ID" to attempt.attemptId.value,
        ).toMap()

    companion object {
        /** The characters of output the agent gets back, the last ones. */
        const val OUTPUT_MAX = 8000

        private const val NO_WORKSPACE = "the attempt has no workspace yet"
        private const val NO_CHECKS = "this Loop runs no command for an attempt"
    }
}

/**
 * The runs of approved commands of one `loop run` (m5-31): each request's command starts once, in [scope], the first
 * time the agent polls it once approved, so a command longer than one tool call never holds the broker. The poll that
 * starts it and those that come while it runs are told it runs; the next ones get its outcome, kept in memory while
 * its attempt lives.
 *
 * A command runs only while its attempt's turn does: [stop] stops the attempt's runs still going and waits for them, at
 * most [stopWait], so no process of theirs writes in the workspace while Loop applies the turn's requests, verifies or
 * delivers, and no run of the attempt starts until [resume], at its next turn. [forget] drops what an ended attempt's
 * runs gave; it never starts a run again.
 */
class ApprovedRuns(
    private val command: ApprovedCommand,
    private val scope: CoroutineScope,
    private val stopWait: Duration = STOP_WAIT,
) {
    /** One run of a request's command: its attempt, its [outcome] once it ended or was stopped. */
    class Run internal constructor(
        val attemptId: AttemptId,
        private val ended: suspend (ApprovedOutcome) -> Unit,
    ) {
        /** What the run gave, set once: by its own end or by a stop, whichever comes first. */
        val outcome = CompletableDeferred<ApprovedOutcome>()

        internal val started: TimeMark = TimeSource.Monotonic.markNow()

        internal var job: Job? = null

        /** Sets [value] as the outcome and has it recorded, unless an outcome was set already. */
        internal suspend fun settle(value: ApprovedOutcome) {
            if (outcome.complete(value)) ended(value)
        }
    }

    private val lock = Any()

    /** The runs by request id; guarded by [lock], as are the two holds below. */
    private val runs = HashMap<String, Run>()

    /** The attempts between two turns, which start no run until [resume]. */
    private val betweenTurns = HashSet<AttemptId>()

    /** The attempts that ended, which never start a run again, kept [AttemptLedgers.FORGOTTEN_KEEP] after it. */
    private val ended = LinkedHashMap<AttemptId, TimeMark>()

    /** Why [action] cannot run for [attempt], before its run starts; null when it can. */
    fun refusal(
        attempt: ApprovalAttempt,
        action: String,
    ): String? = command.refusal(attempt, action)

    /** The run of [requestId], null when none was started in this `loop run`. */
    fun of(requestId: String): Run? = synchronized(lock) { runs[requestId] }

    /**
     * The run of [request]'s command for [attempt], started now when it was not, [ended] told its outcome once it is
     * set. Null when the attempt is between two turns or ended: then nothing starts.
     */
    fun start(
        attempt: ApprovalAttempt,
        request: ApprovalRequest,
        ended: suspend (ApprovedOutcome) -> Unit,
    ): Run? =
        synchronized(lock) {
            runs[request.id]?.let { return it }
            if (attempt.attemptId in betweenTurns || attempt.attemptId in this.ended) return null
            val run = Run(attempt.attemptId, ended)
            run.job =
                scope.launch {
                    val outcome =
                        try {
                            command.run(attempt, request.action)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ApprovedOutcome.Refused("Loop could not run it: ${e.message ?: e::class.simpleName}")
                        }
                    // A stop that lands now waits for this record instead of cutting it.
                    withContext(NonCancellable) { run.settle(outcome) }
                }
            runs[request.id] = run
            run
        }

    /**
     * Stops the runs of [attemptId] still going, for [why], and waits until each ended, at most [stopWait] for them
     * all; each one's outcome is then [ApprovedOutcome.Stopped], told whether it ended in time. From the call on, the
     * attempt starts no run: until [resume] after a turn's end, never again after its attempt's end.
     */
    suspend fun stop(
        attemptId: AttemptId,
        why: RunStop,
    ) {
        val going =
            synchronized(lock) {
                if (why == RunStop.AttemptEnded) ended[attemptId] = TimeSource.Monotonic.markNow() else betweenTurns += attemptId
                runs.values.filter { it.attemptId == attemptId && it.job?.isCompleted == false }
            }
        if (going.isEmpty()) return
        going.forEach { it.job?.cancel() }
        val deadline = TimeSource.Monotonic.markNow() + stopWait
        for (run in going) {
            val left = -deadline.elapsedNow()
            val joined = left.isPositive() && withTimeoutOrNull(left) { run.job?.join() } != null
            run.settle(ApprovedOutcome.Stopped(why, run.started.elapsedNow().inWholeMilliseconds, joined))
        }
    }

    /** Lets the runs of [attemptId] start again: its next turn starts. An ended attempt stays held. */
    fun resume(attemptId: AttemptId) {
        synchronized(lock) { betweenTurns -= attemptId }
    }

    /** Drops what the runs of [attemptId] gave, once [stop] ran for its end: its attempt ended. */
    fun forget(attemptId: AttemptId) {
        synchronized(lock) {
            runs.values.removeIf { it.attemptId == attemptId }
            betweenTurns -= attemptId
            ended.putIfAbsent(attemptId, TimeSource.Monotonic.markNow())
            ended.values.removeIf { it.elapsedNow() > AttemptLedgers.FORGOTTEN_KEEP }
        }
    }

    companion object {
        /**
         * The longest a stop waits for the runs it stopped: the stop of a process group takes up to 2 seconds before its
         * kill, and the release of a sandboxed command a little more.
         */
        val STOP_WAIT: Duration = 10.seconds
    }
}
