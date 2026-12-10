package loop.core.events

import loop.api.RecordedEvent

/**
 * An operation the sandbox denied a process (m5-18, story 149): one per denial the sandbox seam handed back once the
 * process ended, with the [OPERATION] as the provider names it, cut at [OPERATION_MAX] characters, the [TARGET], the
 * path or the executable, redacted and cut at [TARGET_MAX] characters, and the [PROCESS] kind, one of [PROCESSES]. It is
 * the carrier the audit (m5-27) reads, whatever the provider: a denial of a deny list path or executable is a violation
 * there, the others evidence. A runner reports the denials of its process through `RunnerEvent.SandboxDenied`, recorded
 * with the kind [AGENT]; the checks, holdouts and hooks the core starts itself record theirs in m5-23 and m5-24. When
 * the denials of a process are not all known, [SandboxDenialsIncomplete] says so.
 */
object SandboxDenied : EventDefinition("sandbox_denied") {
    const val OPERATION = "operation"
    const val TARGET = "target"
    const val PROCESS = "process"

    /**
     * The process kinds: the agent, a merge risk reviewer, a check, a holdout check, a hook, and a git Loop runs for itself
     * in a workspace (Loop-302), recorded as an event of the run.
     */
    const val AGENT = "agent"
    const val REVIEWER = "reviewer"
    const val CHECK = "check"
    const val HOLDOUT = "holdout"
    const val HOOK = "hook"
    const val GIT = "git"
    val PROCESSES: List<String> = listOf(AGENT, REVIEWER, CHECK, HOLDOUT, HOOK, GIT)

    /** The longest [TARGET] kept, like a denied command. */
    const val TARGET_MAX = PolicyDenied.COMMAND_MAX

    /** The longest [OPERATION] kept: a provider names an operation in a few words, `file-read-data`. */
    const val OPERATION_MAX = 200

    /** The longest target the human log line shows. */
    private const val HUMAN_MAX = 120

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample = mapOf(OPERATION to "file-read-data", TARGET to "/Users/me/.ssh/id_ed25519", PROCESS to AGENT)

    /** The data of a denial of [operation] on [target], which the caller redacted, to a process of the kind [process]. */
    fun data(
        operation: String,
        target: String,
        process: String,
    ): Map<String, String> {
        require(process in PROCESSES) { "unknown process kind $process, not one of $PROCESSES" }
        return mapOf(OPERATION to operation.take(OPERATION_MAX), TARGET to target.take(TARGET_MAX), PROCESS to process)
    }

    /** `operation=<operation> target=<path> process=<kind>`. */
    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) {
        add(OPERATION, event.data[OPERATION])
        add(TARGET, event.data[TARGET])
        add(PROCESS, event.data[PROCESS])
    }

    /** `the sandbox denied the agent file-read-data on /Users/me/.ssh/id_ed25519`, the target cut. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val target = data[TARGET].orEmpty().lineSequence().first()
        val shown = if (target.length > HUMAN_MAX) target.take(HUMAN_MAX) + "..." else target
        return "the sandbox denied the ${data[PROCESS] ?: "process"} ${data[OPERATION] ?: "an operation"} on $shown"
    }
}
