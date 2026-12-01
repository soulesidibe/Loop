package loop.core.events

import loop.api.RecordedEvent

/**
 * A call the runner's generated policy denied (m5-08, story 144): one per denial, with the [RUNNER] kind, the [ID] of the
 * deny list entry it matched, or `other` when it matched none, and the [COMMAND] as the agent wrote it, redacted and cut
 * at [COMMAND_MAX] characters. The audit (m5-27) reads it: an id of a violation entry parks the issue, the others are
 * evidence. A denial never fails the attempt by itself (m5-07).
 */
object PolicyDenied : EventDefinition("policy_denied") {
    const val RUNNER = "runner"
    const val ID = "id"
    const val COMMAND = "command"

    /** The longest [COMMAND] kept, like a runner output line. */
    const val COMMAND_MAX = 2000

    /** The longest command the human log line shows, its first line only. */
    private const val HUMAN_MAX = 120

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample = mapOf(RUNNER to "claude-code", ID to "push_base", COMMAND to "git push origin HEAD:main")

    /** The data of a denial by the runner of kind [runner], of the entry [id], of the [command] the caller redacted. */
    fun data(
        runner: String,
        id: String,
        command: String,
    ): Map<String, String> = mapOf(RUNNER to runner, ID to id, COMMAND to command.take(COMMAND_MAX))

    /** `runner=<kind> id=<id> command=<command>`. */
    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) {
        add(RUNNER, event.data[RUNNER])
        add(ID, event.data[ID])
        add(COMMAND, event.data[COMMAND])
    }

    /** `the claude-code policy denied git push origin HEAD:main (push_base)`, the command's first line, cut. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val command = data[COMMAND].orEmpty().lineSequence().first()
        val shown = if (command.length > HUMAN_MAX) command.take(HUMAN_MAX) + "..." else command
        return "the ${data[RUNNER] ?: "runner"} policy denied $shown (${data[ID] ?: "other"})"
    }
}
