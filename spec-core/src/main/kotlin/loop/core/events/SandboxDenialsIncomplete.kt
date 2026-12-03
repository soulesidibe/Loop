package loop.core.events

import loop.api.RecordedEvent

/**
 * A detected gap in the sandbox denials of a process (m5-18), so the audit (m5-27) reads them as incomplete (absence
 * of this event is still not proof of completeness for a log backed provider such as Seatbelt): [DROPPED] is how many
 * denials past the launcher's cap were not reported, or [UNKNOWN] when the sandbox detected an incomplete read (a
 * missing or failed marker, an unreadable log, a timeout, or another failure). [REASON] says which, redacted and cut
 * at [REASON_MAX] characters, and [PROCESS] is the process kind, one of [SandboxDenied.PROCESSES]. A runner reports it
 * through `RunnerEvent.SandboxDenialsIncomplete`, recorded with the kind `agent`.
 */
object SandboxDenialsIncomplete : EventDefinition("sandbox_denials_incomplete") {
    const val DROPPED = "dropped"
    const val REASON = "reason"
    const val PROCESS = "process"

    /** The [DROPPED] value when the sandbox could not hand back the denials at all. */
    const val UNKNOWN = "unknown"

    /** The longest [REASON] kept. */
    const val REASON_MAX = 500

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample =
        mapOf(DROPPED to UNKNOWN, REASON to "the seatbelt sandbox did not hand back its denials within 10s", PROCESS to SandboxDenied.AGENT)

    /** The data of the denials of a process of the kind [process], [dropped] of them lost, null when all are unknown. */
    fun data(
        dropped: Int?,
        reason: String,
        process: String,
    ): Map<String, String> {
        require(process in SandboxDenied.PROCESSES) { "unknown process kind $process, not one of ${SandboxDenied.PROCESSES}" }
        return mapOf(DROPPED to (dropped?.toString() ?: UNKNOWN), REASON to reason.take(REASON_MAX), PROCESS to process)
    }

    /** `dropped=<count or unknown> process=<kind> reason=<reason>`. */
    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) {
        add(DROPPED, event.data[DROPPED])
        add(PROCESS, event.data[PROCESS])
        add(REASON, event.data[REASON])
    }

    /** `the sandbox denials of the agent are unknown: <reason>`, or `12 sandbox denials of the agent were dropped: <reason>`. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val process = data[PROCESS] ?: "process"
        val reason = data[REASON].orEmpty().lineSequence().first()
        return when (val dropped = data[DROPPED]) {
            null, UNKNOWN -> "the sandbox denials of the $process are unknown: $reason"
            else -> "$dropped sandbox denials of the $process were dropped: $reason"
        }
    }
}
