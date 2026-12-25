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
import loop.core.verify.CheckRunner
import loop.core.workflow.CheckConfig
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Runs the attempt's configured `ios_ui_test` check on behalf of a sandboxed agent during its turn via
 * `ToolBroker` (`run_ui_tests`).
 *
 * Guarantees:
 * - Single-flight per attempt.
 * - Answers immediately when the run finishes within [waitWindow] (default 120 s, under `BrokerSocket.SERVE_TIMEOUT`);
 *   for longer cold builds, returns `status: running` so a subsequent `run_ui_tests` call picks up the result without
 *   hitting the broker socket timeout.
 * - Stopped when the turn ends ([stopRuns]) or the attempt ends ([forget]), waited for at most [stopWait], so no
 *   simulator build or test run continues while Loop applies turn requests or runs verification. A call that was already
 *   on its way when the turn or the attempt ended starts nothing.
 */
class BrokerUiTests(
    private val envForAttempt: () -> Map<String, String> = { emptyMap() },
    private val waitWindow: Duration = DEFAULT_WAIT_WINDOW,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val stopWait: Duration = STOP_WAIT,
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

    private val lock = Any()
    private val inFlight = HashMap<AttemptId, InFlight>()
    private val betweenTurns = HashSet<AttemptId>()

    /** The attempts that ended, which never start a run again, kept [AttemptLedgers.FORGOTTEN_KEEP] after it. */
    private val ended = LinkedHashMap<AttemptId, TimeMark>()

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

        val active: InFlight =
            synchronized(lock) {
                if (grant.attemptId in betweenTurns || grant.attemptId in ended) {
                    return errorAnswer("turn_ended", "The turn has ended; call run_ui_tests during an active turn.")
                }
                val existing = inFlight[grant.attemptId]
                when {
                    existing == null -> start(grant.attemptId, runner, check, workspace, onlyTesting, redactor)
                    existing.filters == onlyTesting -> existing
                    // An uncollected result of other filters says nothing about these ones: it is dropped for a new run.
                    existing.result.isCompleted -> start(grant.attemptId, runner, check, workspace, onlyTesting, redactor)
                    else ->
                        return errorAnswer(
                            "already_running",
                            "A run_ui_tests call is already in progress for this attempt. Call again with the same filters to poll it.",
                        )
                }
            }

        val answer = withTimeoutOrNull(waitWindow) { active.result.await() }
        if (answer != null) {
            synchronized(lock) { inFlight.remove(grant.attemptId, active) }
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

    /** Starts a run and records it as the attempt's only one. Called under [lock]. */
    private fun start(
        attemptId: AttemptId,
        runner: CheckRunner,
        check: CheckConfig.IosUiTest,
        workspace: Path,
        onlyTesting: List<String>,
        redactor: Redactor,
    ): InFlight {
        val effectiveCheck = if (onlyTesting.isNotEmpty()) check.copy(onlyTesting = onlyTesting) else check
        val deferred = CompletableDeferred<Answer>()
        val job =
            scope.launch {
                val outcome =
                    try {
                        formatResult(runner.run(effectiveCheck, workspace, envForAttempt(), CheckProcess.CHECK), redactor)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errorAnswer("failed", redactor.redact(e.message ?: e::class.simpleName ?: "unknown error"))
                    }
                deferred.complete(outcome)
            }
        // Also answers for a run cancelled before its first instruction, whose body never ran.
        job.invokeOnCompletion { deferred.complete(errorAnswer("stopped", "UI test run was stopped because the turn ended.")) }
        return InFlight(onlyTesting, job, deferred).also { inFlight[attemptId] = it }
    }

    /** Stops any running UI test for [attemptId] and blocks new runs until [resumeRuns]. */
    suspend fun stopRuns(attemptId: AttemptId) {
        val running =
            synchronized(lock) {
                betweenTurns += attemptId
                inFlight.remove(attemptId)
            } ?: return
        running.job.cancel(CancellationException("turn ended"))
        withTimeoutOrNull(stopWait) { running.job.join() }
    }

    /** Allows [attemptId] to run UI tests again when its next turn starts. An ended attempt stays blocked. */
    fun resumeRuns(attemptId: AttemptId) {
        synchronized(lock) { betweenTurns -= attemptId }
    }

    /** Drops the state of [attemptId] once its attempt ends, and refuses every later run of it. */
    fun forget(attemptId: AttemptId) {
        val running =
            synchronized(lock) {
                betweenTurns -= attemptId
                ended[attemptId] = TimeSource.Monotonic.markNow()
                ended.values.removeIf { it.elapsedNow() > AttemptLedgers.FORGOTTEN_KEEP }
                inFlight.remove(attemptId)
            }
        running?.job?.cancel(CancellationException("attempt ended"))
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
        // Redacted whole, before the cuts: half a secret matches no pattern.
        val output =
            redactor
                .redact(result.output)
                .lines()
                .takeLast(MAX_SUMMARY_LINES)
                .joinToString("\n")
        val reason = result.couldNotRun?.let(redactor::redact)
        val summary = listOfNotNull(reason, output.takeIf { it.isNotBlank() }).joinToString("\n").take(MAX_SUMMARY_CHARS)
        val fields =
            buildMap {
                put("status", JsonPrimitive(status))
                // An exit code 0 beside an error would read as a pass.
                result.exitCode?.takeIf { result.couldNotRun == null }?.let { put("exit_code", JsonPrimitive(it)) }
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

        /** How long the end of a turn waits for a stopped run, whose simulator may still be on its way out. */
        private val STOP_WAIT: Duration = 10.seconds
        private const val MAX_SUMMARY_LINES = 30
        private const val MAX_SUMMARY_CHARS = 4_000
    }
}
