package loop.core.events

import loop.api.RecordedEvent
import loop.core.events.HumanText.short

/** The workflow check of a tick (plan D8), run level. */
object Preflight : EventDefinition("preflight") {
    const val RESULT = "result"
    const val ERROR = "error"
    const val MESSAGE = "message"
    const val OK = "ok"
    const val FAILED = "failed"

    override val human = HumanShow.RUN
    override val sample = mapOf(RESULT to FAILED, ERROR to "invalid_config", MESSAGE to "tracker.kind is missing")

    /** True when the check failed. */
    fun failed(data: Map<String, String>): Boolean = data[RESULT] == FAILED

    /** Only the first failure and the recovery get a line. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String? {
        val failed = failed(data)
        return when {
            failed && !facts.preflightFailing -> "the workflow check failed, no dispatch until it passes: ${data[MESSAGE]}"
            !failed && facts.preflightFailing -> "the workflow check passes again"
            else -> null
        }
    }
}

/** m1-15: an edited WORKFLOW.md applied, run level. */
object ConfigReloaded : EventDefinition("config_reloaded") {
    const val CONFIG_VERSION = "config_version"
    const val PREVIOUS_VERSION = "previous_version"

    /** The unified diff of the change, redacted and cut, and `true` when it was cut. */
    const val DIFF = "diff"
    const val DIFF_TRUNCATED = "diff_truncated"

    /** m5-17: the `workspace.git` in effect after the reload, `clone` or `hooks`, only when the reload changed it. */
    const val WORKSPACE_GIT = "workspace_git"

    override val human = HumanShow.RUN
    override val sample = mapOf(CONFIG_VERSION to "0123456789abcdef", PREVIOUS_VERSION to "fedcba9876543210")

    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ) = "WORKFLOW.md reloaded, config ${short(data[CONFIG_VERSION])} replaces ${short(data[PREVIOUS_VERSION])}" +
        data[WORKSPACE_GIT].orEmpty().let { if (it.isEmpty()) "" else ", workspace.git now $it" }
}

/** m1-15: an edited WORKFLOW.md rejected, the active config stays, run level. */
object ConfigReloadFailed : EventDefinition("config_reload_failed") {
    const val CONFIG_VERSION = "config_version"
    const val ACTIVE_VERSION = "active_version"
    const val ERROR = "error"
    const val MESSAGE = "message"
    const val DIFF = ConfigReloaded.DIFF
    const val DIFF_TRUNCATED = ConfigReloaded.DIFF_TRUNCATED

    override val human = HumanShow.RUN
    override val sample = mapOf(CONFIG_VERSION to "0123456789abcdef", ACTIVE_VERSION to "fedcba9876543210", MESSAGE to "bad yaml")

    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ) = "WORKFLOW.md edit rejected, config ${short(data[ACTIVE_VERSION])} stays active: ${data[MESSAGE]}"
}

/** The end of a run stopped by a cancel, or of a dead run a later one detected (m1-36). */
object RunStopped : EventDefinition("run_stopped") {
    const val REASON = "reason"
    const val ATTEMPTS_CANCELED = "attempts_canceled"
    const val DETECTED_BY_RUN = AttemptFinished.DETECTED_BY_RUN

    override val sample = mapOf(REASON to HumanText.STOP_REQUESTED, ATTEMPTS_CANCELED to "1")
}

/**
 * m4-10: the run noticed `loop drain` and dispatches nothing new from now on. Run level, with what still runs, each a
 * comma separated list of identifiers, absent when empty: the running attempts, the waits that need no human and the
 * queued retries of the issues whose attempt ran when the drain began.
 */
object RunDraining : EventDefinition("run_draining") {
    const val ATTEMPTS = "attempts"
    const val WAITS = "waits"
    const val RETRIES = "retries"

    override val trace = TraceShow.ISSUE_LEVEL
    override val human = HumanShow.RUN
    override val sample = mapOf(ATTEMPTS to "bl-1,bl-2", WAITS to "bl-3")

    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val running = listOfNotNull(data[ATTEMPTS], data[WAITS], data[RETRIES]).flatMap { it.split(",") }.distinct()
        return if (running.isEmpty()) {
            "draining, nothing runs, the run stops"
        } else {
            "draining, nothing new starts, the run stops once ${running.joinToString(", ")} end"
        }
    }
}

/** m4-10: the drain of [RunDraining] ended, nothing runs any more, and the run stops with exit code 0. Run level. */
object RunDrained : EventDefinition("run_drained") {
    /** How long the drain lasted, from the `run_draining` of the run. */
    const val DRAINED_MS = "drained_ms"

    override val trace = TraceShow.ISSUE_LEVEL
    override val human = HumanShow.RUN
    override val sample = mapOf(DRAINED_MS to "252000")

    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) { add("drained", TraceText.millis(event.data[DRAINED_MS])) }

    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val took = data[DRAINED_MS]?.toLongOrNull()?.let { " in ${HumanText.duration(it)}" }.orEmpty()
        return "drained$took, the run stops"
    }
}

/** A claim a dead process left, released by a later run (m1-36). */
object ClaimReleased : EventDefinition("claim_released") {
    const val REASON = "reason"
    const val DETECTED_BY_RUN = AttemptFinished.DETECTED_BY_RUN
    const val RUNTIME_SESSION_ID = "runtime_session_id"

    override val sample = mapOf(REASON to AttemptFinished.ABANDONED, DETECTED_BY_RUN to "r2")
}

/**
 * bl-39: a turn failed with the category `runner_unavailable`, so the run holds every dispatch until the probe at
 * [PROBE_AT], the next due retry. Recorded once per hold period, with the issue and attempt whose failure began it.
 */
object RunnerHoldStarted : EventDefinition("runner_hold_started") {
    const val REASON = "reason"

    /** The period's number since the hold started, 1 for the first. */
    const val HOLD = "hold"
    const val DELAY_MS = "delay_ms"
    const val PROBE_AT = "probe_at"

    /** Set when the runtime asked to wait that long. */
    const val RETRY_AFTER_MS = "retry_after_ms"

    override val trace = TraceShow.TIMELINE_AND_ISSUE_LEVEL
    override val human = HumanShow.RUN
    override val sample =
        mapOf(
            REASON to "turn_failed: Failed to authenticate. API Error: 403",
            HOLD to "2",
            DELAY_MS to "120000",
            PROBE_AT to "2026-11-13T09:51:00Z",
        )

    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) {
        val data = event.data
        add(HOLD, data[HOLD])
        add("delay", TraceText.millis(data[DELAY_MS]))
        add("probe", data[PROBE_AT]?.let(TraceText::clock))
        add("retry_after", TraceText.millis(data[RETRY_AFTER_MS]))
        add(REASON, data[REASON])
    }

    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val delay = data[DELAY_MS]?.toLongOrNull()?.let { " in ${HumanText.duration(it)}" }.orEmpty()
        val at = data[PROBE_AT]?.let { " at ${TraceText.clock(it)} UTC" }.orEmpty()
        return "runner unavailable, hold ${data[HOLD]}, no dispatch until the next probe$delay$at: ${data[REASON]}"
    }
}

/** bl-39: a successful turn lifted the hold of [RunnerHoldStarted], with the issue and attempt of that turn. */
object RunnerHoldLifted : EventDefinition("runner_hold_lifted") {
    /** The hold periods it lasted. */
    const val HOLDS = "holds"
    const val HELD_MS = "held_ms"

    override val trace = TraceShow.TIMELINE_AND_ISSUE_LEVEL
    override val human = HumanShow.RUN
    override val sample = mapOf(HOLDS to "2", HELD_MS to "180000")

    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) {
        add(HOLDS, event.data[HOLDS])
        add("held", TraceText.millis(event.data[HELD_MS]))
    }

    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val held = data[HELD_MS]?.toLongOrNull()?.let { " after ${HumanText.duration(it)}" }.orEmpty()
        return "runner available again$held, dispatch resumes"
    }
}

/**
 * A tracker did not answer a poll it had answered before, or the first one, run level: none of its issues is read until
 * it answers. Recorded once when the outage starts, and again, [CHANGED] set, when a later poll fails for another reason,
 * so the last event holds the last reason. Never once per poll.
 */
object TrackerUnavailable : EventDefinition("tracker_unavailable") {
    const val TRACKER = "tracker"
    const val REASON = "reason"

    /** When the first failed poll of the outage was. */
    const val SINCE = "since"

    /** `true` on an event that only gives a new reason of an outage already recorded. */
    const val CHANGED = "changed"

    override val human = HumanShow.RUN
    override val sample =
        mapOf(TRACKER to "gh", REASON to "The tracker answered 401: Bad credentials", SINCE to "2026-12-29T10:02:03Z")

    /** Only the start of an outage gets a line. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String? =
        if (data[CHANGED] == "true") {
            null
        } else {
            "tracker ${data[TRACKER]} does not answer, its issues wait until it does: ${data[REASON]}"
        }
}

/** The end of the outage of [TrackerUnavailable]: the tracker answered a poll, or left the workflow ([REMOVED]). Run level. */
object TrackerAvailable : EventDefinition("tracker_available") {
    const val TRACKER = TrackerUnavailable.TRACKER
    const val DOWN_MS = "down_ms"

    /** `true` when the outage ended because `WORKFLOW.md` no longer lists the tracker. */
    const val REMOVED = "removed"

    override val human = HumanShow.RUN
    override val sample = mapOf(TRACKER to "gh", DOWN_MS to "720000")

    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        if (data[REMOVED] == "true") return "tracker ${data[TRACKER]} left WORKFLOW.md, Loop no longer reads it"
        val down = data[DOWN_MS]?.toLongOrNull()?.let { " after ${HumanText.duration(it)}" }.orEmpty()
        return "tracker ${data[TRACKER]} answers again$down"
    }
}
