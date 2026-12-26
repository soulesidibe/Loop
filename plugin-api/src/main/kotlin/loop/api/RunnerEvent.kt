package loop.api

import kotlin.time.Duration
import kotlin.time.Instant

/** An event a runner emits while it executes an attempt. */
public sealed interface RunnerEvent {
    /**
     * The agent session started; [threadId] and [turnId] compose [sessionId] as `<thread_id>-<turn_id>`.
     * [runtimeSessionId] is the agent runtime's own session id (for example Claude Code's), when it has one.
     */
    public data class SessionStarted(
        public val sessionId: SessionId,
        public val threadId: String,
        public val turnId: TurnId,
        public val runtimeSessionId: String? = null,
    ) : RunnerEvent

    /**
     * Turn [turn] (2..n) of an [AgentSession] started on the thread [threadId] of
     * [SessionStarted], with its own [turnId]; [sessionId] is `<thread_id>-<turn_id>`.
     * Turn 1 emits [SessionStarted] instead, so a thread has one `SessionStarted`.
     */
    public data class TurnStarted(
        public val sessionId: SessionId,
        public val threadId: String,
        public val turnId: TurnId,
        public val turn: Int,
    ) : RunnerEvent

    /** One line the agent process wrote on [stream]. */
    public data class Output(
        public val stream: Stream,
        public val line: String,
    ) : RunnerEvent {
        /** The process stream a line came from. */
        public enum class Stream {
            Stdout,
            Stderr,
        }
    }

    /**
     * Token usage of the agent session. The values are absolute totals for the attempt's agent
     * session so far, never deltas: a new report replaces the last one, it never adds to it.
     * [totalCostUsd] is null when the runtime does not report a cost.
     */
    public data class Usage(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val inputTokens: Long,
        public val outputTokens: Long,
        public val cacheReadInputTokens: Long,
        public val cacheCreationInputTokens: Long,
        public val totalCostUsd: Double?,
    ) : RunnerEvent

    /**
     * A running estimate of the session's tokens during a turn, before the turn's [Usage] (m1-38). The
     * values are absolute for the session so far, like [Usage]: the real totals of the earlier turns plus
     * what the runtime reported so far in this turn. The turn's [Usage] replaces it. Loop uses it only
     * for token thresholds: it never stops or parks anything. A runner that cannot estimate never emits it.
     */
    public data class UsageEstimate(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val inputTokens: Long,
        public val outputTokens: Long,
        public val cacheReadInputTokens: Long,
        public val cacheCreationInputTokens: Long,
    ) : RunnerEvent

    /**
     * The context occupancy of the main session during turn [turnId] (plan 8.3, m3-06), written `context_usage`.
     *
     * [occupancyTokens] is the input size of the latest model request of the main session, cached tokens included
     * (input, cache read and cache creation tokens of that one request), never a cumulative total: a new report
     * replaces the last one and may be smaller, for example after the runtime trims its context. It covers the main
     * session only; a subagent's window is its own and is not counted. Spend never reads it, spend reads [Usage].
     * Only a runner that declares [RunnerCapabilities.occupancy] emits it.
     *
     * [model] is the model of that request as `context.windows` keys it, `provider/model`, for example
     * `anthropic/claude-opus-5-5` (m3-08): Loop looks the window up with it. Null when the runtime did not name its
     * model; Loop then reports the occupancy in tokens, with no fraction.
     */
    public data class ContextUsage(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val occupancyTokens: Long,
        public val model: String? = null,
    ) : RunnerEvent

    /**
     * The context window of [model] in tokens, as the runtime itself reports it, during turn [turnId]. [model] is
     * written as in [ContextUsage.model], `provider/model`. Loop uses it only for a model `context.windows` has no
     * window for, from this report to the end of the attempt, so a model newer than Loop still gets its context
     * limits. A runner whose runtime reports no window never emits it.
     */
    public data class ContextWindow(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val model: String,
        public val windowTokens: Long,
    ) : RunnerEvent

    /**
     * The runtime's latest rate limit snapshot of its account during turn [turnId] (conformance 17.5 item 13, m3-21),
     * written `rate_limit`. It reports, it never stops: the runtime itself refuses a turn past its limit, and that
     * refusal is a [TurnFailed]. [limitId] and [limitName] name the limit when the runtime does, [primary] and
     * [secondary] are its windows, null when the update did not carry them, and [reached] is the runtime's own word
     * for a limit it says is reached, for example `rate_limit_reached`, null while none is. A runner emits it only
     * when the snapshot changed since the last one, so a repeated identical update is recorded once.
     */
    public data class RateLimit(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val limitId: String?,
        public val limitName: String?,
        public val primary: Window?,
        public val secondary: Window?,
        public val reached: String?,
    ) : RunnerEvent {
        /**
         * One rate limit window: [usedPercent] of it is used, it spans [windowMinutes] and resets at [resetsAt], each
         * null when the runtime did not say.
         */
        public data class Window(
            public val usedPercent: Int,
            public val windowMinutes: Long?,
            public val resetsAt: Instant?,
        )
    }

    /**
     * Turn [turnId] is a wake turn (m4-03): it read the notification of a background task run (a subagent, a long
     * command) that an earlier turn of the session started. Where the turn read it does not matter, before its input,
     * inside a wake the runtime ran on its own, or folded into the turn's answer; a run started in the same turn makes
     * no wake turn. A wake turn never counts against `agent.max_turns`, only against `agent.max_wake_turns`; its usage
     * counts like any turn's. A runner emits it at most once per turn, before the terminal event, and a runner that
     * cannot tell never emits it.
     */
    public data class WakeTurn(
        public val sessionId: SessionId,
        public val turnId: TurnId,
    ) : RunnerEvent

    /**
     * The stop of an agent session gave the runtime [graceMs] to exit and it was still there, so the runner killed it
     * (m4-04). Reported only through [AgentSession.stop], after the turn [turnId] the session ran last. [wake] is true
     * when a wake was running, its lines read with no `result` line after them, and [wakeMessages] counts its model
     * messages whose usage the runner added to the session's, reported as a [Usage] right before this event. What the
     * runtime had not reported yet is lost.
     */
    public data class StopGraceExpired(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val graceMs: Long,
        public val wake: Boolean,
        public val wakeMessages: Int,
    ) : RunnerEvent

    /**
     * The runtime denied [command] by policy during turn [turnId] (m5-08), written `policy_denied` with the runner's kind:
     * one per denial, before the turn's terminal event. [id] is the id of the deny list entry it matched
     * ([DenyEntry.id]), [DenyEntry.OTHER] when it matched none. [command] is the denied call as the agent wrote it, a
     * shell command's text, else the tool's name with the path or pattern it was given; Loop redacts it.
     */
    public data class PolicyDenied(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val id: String,
        public val command: String,
    ) : RunnerEvent

    /**
     * The sandbox denied the runner's process [operation] on [target], the path or the executable (m5-18), written
     * `sandbox_denied` with the process kind `agent`: one per [SandboxDenial] the seam handed back once the process ended
     * ([SandboxedCommand.denials]). [turnId] is the turn the process ran last. Loop redacts [target]. Each runner proves
     * it in its own sandbox slice (m5-19, m5-21, m5-22).
     */
    public data class SandboxDenied(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val operation: String,
        public val target: String,
    ) : RunnerEvent

    /**
     * A detected gap in the sandbox denials of the runner's process (m5-18), written `sandbox_denials_incomplete` with
     * the process kind `agent`: [dropped] denials past the launcher's cap were not reported, or null when the sandbox
     * detected an incomplete read (a missing or failed marker, an unreadable log, a timeout, or another failure).
     * [reason] says which, and Loop redacts it. Absence of this event does not prove a log backed provider saw every
     * kernel denial under load (m5-27). [turnId] is the turn the process ran last.
     */
    public data class SandboxDenialsIncomplete(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val dropped: Int?,
        public val reason: String,
    ) : RunnerEvent

    /**
     * The turn ended normally with [exitCode]. [deniedCommands] names each tool call the runtime denied by policy during
     * the turn, as the agent wrote it: a shell command's text, else the tool's name with the path or pattern it was
     * given (m5-07). A denial never fails a turn that ended normally: Loop names the denied calls in the next turn's
     * continuation guidance, telling the agent they are not allowed. Empty when nothing was denied or the runtime does
     * not report its denials.
     */
    public data class TurnCompleted(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val exitCode: Int,
        public val deniedCommands: List<String> = emptyList(),
    ) : RunnerEvent

    /**
     * The turn failed; [exitCode] is null when the process never exited on its own.
     *
     * [category] is null for an ordinary failure, which counts toward `retries.max_attempts`. A runner sets
     * [Category.RunnerUnavailable] only when the runtime's own error result says the runner cannot reach its model
     * (an authentication or access refusal, an expired login, a rate limit or an overload), or when the runtime's own
     * startup answer names a version Loop refuses (an `agy` older than the minimum, bl-236), never from text the agent
     * printed: such a failure says nothing about the issue, takes no `max_attempts` slot and holds dispatch for the
     * whole run (bl-39). [retryAfter] is how long the runtime asked to wait, null when it gave no time; it is read
     * only with a category.
     */
    public data class TurnFailed(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val exitCode: Int?,
        public val reason: String,
        public val category: Category? = null,
        public val retryAfter: Duration? = null,
    ) : RunnerEvent {
        /** The kind of a failure that is not about the issue; [wire] is how events record it. */
        public enum class Category(
            public val wire: String,
        ) {
            /** The runner cannot use its model right now: 401, 403, an expired login, 429 or an overload. */
            RunnerUnavailable("runner_unavailable"),
        }
    }

    /**
     * The agent asked for input it cannot get in an unattended run. The attempt
     * fails with [reason], which is recorded so it shows in `loop trace`.
     */
    public data class TurnInputRequired(
        public val sessionId: SessionId,
        public val turnId: TurnId,
        public val reason: String,
    ) : RunnerEvent
}
