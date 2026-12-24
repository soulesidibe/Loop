package loop.core.broker

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.AttemptId
import loop.api.Redactor
import loop.core.verify.CheckProcess
import loop.core.verify.CheckResult
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs the attempt's configured `ios_ui_test` check on behalf of a sandboxed agent during its turn via
 * `ToolBroker` (`run_ui_tests`).
 *
 * Guarantees:
 * - Single-flight per attempt.
 * - Answers immediately when the run finishes within [waitWindow] (default 120 s, under `BrokerSocket.SERVE_TIMEOUT`);
 *   for longer cold builds, returns `status: running` so a subsequent `run_ui_tests` call picks up the result without
 *   hitting the broker socket timeout.
 * - Stopped immediately when the turn ends ([stopRuns]) or the attempt ends ([forget]), so no simulator build or test
 *   run continues while Loop applies turn requests or runs verification.
 */
class BrokerUiTests(
    private val envForAttempt: () -> Map<String, String> = { emptyMap() },
    private val waitWindow: Duration = DEFAULT_WAIT_WINDOW,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    /** Structured JSON response returned to the agent over the broker. */
    data class Answer(
        val json: String,
        val error: String?,
    )

    private class InFlight(
        val filters: List<String>,
        val job: Job,
        val result: CompletableDeferred<Answer>,
    )

    private class AttemptSlot {
        @Volatile
        var blocked: Boolean = false

        @Volatile
        var inFlight: InFlight? = null
    }

    private val slots = ConcurrentHashMap<AttemptId, AttemptSlot>()

    suspend fun run(
        grant: AttemptGrant,
        onlyTesting: List<String>,
        redactor: Redactor,
    ): Answer {
        val check =
            grant.iosUiTestCheck
                ?: return errorAnswer("no_ios_ui_test", "This workflow has no ios_ui_test check configured.")
        val workspace =
            grant.workspace()
                ?: return errorAnswer("no_workspace", "The attempt workspace is not ready yet.")
        val runner =
            grant.checks()
                ?: return errorAnswer("no_check_runner", "No check runner is available for this attempt.")

        val slot = slots.computeIfAbsent(grant.attemptId) { AttemptSlot() }
        val active: InFlight =
            synchronized(slot) {
                if (slot.blocked) {
                    return errorAnswer("turn_ended", "The turn has ended; call run_ui_tests during an active turn.")
                }
                val existing = slot.inFlight
                if (existing != null) {
                    if (existing.result.isCompleted) {
                        slot.inFlight = null
                        existing
                    } else if (existing.filters != onlyTesting) {
                        return errorAnswer(
                            "already_running",
                            "A run_ui_tests call is already in progress for this attempt. Call again with the same filters to poll it.",
                        )
                    } else {
                        existing
                    }
                } else {
                    val effectiveCheck = if (onlyTesting.isNotEmpty()) check.copy(onlyTesting = onlyTesting) else check
                    val deferred = CompletableDeferred<Answer>()
                    val job =
                        scope.launch {
                            val outcome =
                                try {
                                    val checkResult = runner.run(effectiveCheck, workspace, envForAttempt(), CheckProcess.CHECK)
                                    formatResult(checkResult, redactor)
                                } catch (e: CancellationException) {
                                    errorAnswer("stopped", "UI test run was stopped because the turn ended.")
                                } catch (e: Exception) {
                                    errorAnswer("failed", redactor.redact(e.message ?: e::class.simpleName ?: "unknown error"))
                                }
                            deferred.complete(outcome)
                        }
                    InFlight(onlyTesting, job, deferred).also { slot.inFlight = it }
                }
            }

        val answer = withTimeoutOrNull(waitWindow) { active.result.await() }
        if (answer != null) {
            synchronized(slot) {
                if (slot.inFlight === active) slot.inFlight = null
            }
            return answer
        }
        return Answer(
            json =
                JsonObject(
                    mapOf(
                        "status" to JsonPrimitive("running"),
                        "summary" to JsonPrimitive("UI tests are still running. Call run_ui_tests again in a few seconds for the result."),
                    ),
                ).toString(),
            error = null,
        )
    }

    /** Stops any running UI test for [attemptId] and blocks new runs until [resumeRuns]. */
    suspend fun stopRuns(attemptId: AttemptId) {
        val slot = slots[attemptId] ?: return
        val running =
            synchronized(slot) {
                slot.blocked = true
                slot.inFlight.also { slot.inFlight = null }
            }
        if (running != null) {
            running.job.cancel(CancellationException("turn ended"))
            runCatching { running.job.join() }
        }
    }

    /** Allows [attemptId] to run UI tests again when its next turn starts. */
    fun resumeRuns(attemptId: AttemptId) {
        slots[attemptId]?.let { slot ->
            synchronized(slot) {
                slot.blocked = false
            }
        }
    }

    /** Drops state for [attemptId] once its attempt ends. */
    fun forget(attemptId: AttemptId) {
        slots.remove(attemptId)?.let { slot ->
            val running =
                synchronized(slot) {
                    slot.blocked = true
                    slot.inFlight.also { slot.inFlight = null }
                }
            running?.job?.cancel(CancellationException("attempt ended"))
        }
    }

    private fun formatResult(
        result: CheckResult,
        redactor: Redactor,
    ): Answer {
        val status =
            when {
                result.couldNotRun != null -> "error"
                result.exitCode == 0 -> "passed"
                else -> "failed"
            }
        val rawSummary =
            result.couldNotRun
                ?: result.output
                    .lines()
                    .takeLast(MAX_SUMMARY_LINES)
                    .joinToString("\n")
                    .take(MAX_SUMMARY_CHARS)
        val summary = redactor.redact(rawSummary)
        val fields =
            buildMap {
                put("status", JsonPrimitive(status))
                result.exitCode?.let { put("exit_code", JsonPrimitive(it)) }
                put("duration_ms", JsonPrimitive(result.durationMs))
                put("summary", JsonPrimitive(summary))
            }
        val json = JsonObject(fields).toString()
        val error = if (status == "error") "ui_test_error" else null
        return Answer(json, error)
    }

    private fun errorAnswer(
        code: String,
        message: String,
    ): Answer {
        val json =
            JsonObject(
                mapOf(
                    "status" to JsonPrimitive("error"),
                    "error" to JsonPrimitive(code),
                    "summary" to JsonPrimitive(message),
                ),
            ).toString()
        return Answer(json, code)
    }

    public companion object {
        /** Stays safely under `BrokerSocket.SERVE_TIMEOUT` (150 s). */
        public val DEFAULT_WAIT_WINDOW: Duration = 120.seconds
        private const val MAX_SUMMARY_LINES = 30
        private const val MAX_SUMMARY_CHARS = 4_000
    }
}
