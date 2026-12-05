package loop.core.approvals

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import loop.api.AttemptId
import loop.core.trackers.NamespacedId
import loop.core.verify.CheckProcess
import loop.core.workflow.CheckConfig
import java.util.concurrent.ConcurrentHashMap

/** What became of one approved command (m5-31). */
sealed interface ApprovedOutcome {
    /** Loop did not run it, for [reason], one sentence without its final period. */
    data class Refused(
        val reason: String,
    ) : ApprovedOutcome

    /**
     * Loop ran it: its [exitCode] when it ended by itself, [timedOut] when Loop stopped it at its timeout, after
     * [durationMs], with the tail of its [output], [outputCut] when its head was dropped, and the [startError] that kept
     * it from starting.
     */
    data class Ran(
        val exitCode: Int?,
        val timedOut: Boolean,
        val durationMs: Long,
        val output: String,
        val outputCut: Boolean,
        val startError: String? = null,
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
    /** Runs [command] for [attempt], approved by a human; a refusal when it is not one of the attempt's commands. */
    suspend fun run(
        attempt: ApprovalAttempt,
        command: String,
    ): ApprovedOutcome {
        val entry =
            attempt.commands.firstOrNull { it.run == command }
                ?: return ApprovedOutcome.Refused("\"$command\" is not a command of the attempt's approvals.commands")
        val workspace = attempt.workspace ?: return ApprovedOutcome.Refused("the attempt has no workspace yet")
        val checks = attempt.checks() ?: return ApprovedOutcome.Refused("this Loop runs no command for an attempt")
        val result = checks.run(CheckConfig.Command(entry.run, entry.timeoutMs), workspace, env(attempt), CheckProcess.CHECK)
        val output = result.output
        val cut = output.length > OUTPUT_MAX
        return ApprovedOutcome.Ran(
            exitCode = result.exitCode,
            timedOut = result.timedOut,
            durationMs = result.durationMs,
            output = if (cut) output.takeLast(OUTPUT_MAX) else output,
            outputCut = cut || result.outputTruncated,
            startError = result.startError,
        )
    }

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
    }
}

/**
 * The runs of approved commands of one `loop run` (m5-31): each request's command starts once, in [scope], the first
 * time the agent polls it once approved, so a command longer than one tool call never holds the broker. The poll that
 * starts it and those that come while it runs are told it runs; the next ones get its outcome, kept in memory while
 * its attempt lives. [forget] stops the runs of an ended attempt and drops what they gave.
 */
class ApprovedRuns(
    private val command: ApprovedCommand,
    private val scope: CoroutineScope,
) {
    private class Run(
        val attemptId: AttemptId,
        val outcome: Deferred<ApprovedOutcome>,
    )

    private val runs = ConcurrentHashMap<String, Run>()

    /**
     * The run of [request]'s command for [attempt], started now when it was not, then [finished] told its outcome once
     * it ended. Null when no run of it is known and [start] is false.
     */
    fun of(
        attempt: ApprovalAttempt,
        request: ApprovalRequest,
        start: Boolean,
        finished: suspend (ApprovedOutcome) -> Unit,
    ): Deferred<ApprovedOutcome>? {
        if (!start) return runs[request.id]?.outcome
        return runs
            .computeIfAbsent(request.id) {
                val outcome =
                    scope.async {
                        val outcome =
                            try {
                                command.run(attempt, request.action)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                ApprovedOutcome.Refused("Loop could not run it: ${e.message ?: e::class.simpleName}")
                            }
                        finished(outcome)
                        outcome
                    }
                Run(attempt.attemptId, outcome)
            }.outcome
    }

    /** Stops the runs of [attemptId] still going and drops what its runs gave: its attempt ended. */
    fun forget(attemptId: AttemptId) {
        runs.entries.removeIf { (_, run) ->
            (run.attemptId == attemptId).also { mine -> if (mine) run.outcome.cancel() }
        }
    }
}
