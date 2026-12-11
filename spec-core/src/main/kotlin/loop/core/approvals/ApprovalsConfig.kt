package loop.core.approvals

import loop.core.events.PrintableText
import loop.core.workflow.WorkflowError
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * One entry of `approvals.commands` (m5-30, m5-31): the command an agent may ask a human to approve, [run] as written,
 * only its ends trimmed, so blanks inside quotes stay, and the [timeoutMs] after which Loop stops it once approved, 10
 * minutes unless the entry sets `timeout_ms`. Written as a map with a `run` key; a plain string is shorthand for
 * `{ run: <string> }`. Since m5-36 [lowRisk] is the entry's `risk: low`, which lets the guard approve its requests.
 */
data class ApprovalCommand(
    val run: String,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val lowRisk: Boolean = false,
) {
    companion object {
        /** How long an approved command may run when its entry sets no `timeout_ms`: 10 minutes. */
        const val DEFAULT_TIMEOUT_MS: Long = 600_000
    }
}

/**
 * The `approvals:` key (m5-30, m5-31): [commands], the commands an agent may ask a human to approve with
 * `request_approval`, none when the key is absent, so an agent may then ask for hosts only; and [timeoutMinutes],
 * `timeout_minutes`, after which a request nobody answered is denied, 30 by default.
 */
data class ApprovalsConfig(
    val commands: List<ApprovalCommand> = emptyList(),
    val timeoutMinutes: Int = DEFAULT_TIMEOUT_MINUTES,
) {
    /** The commands as written, the actions a request may name. */
    val runs: List<String> get() = commands.map { it.run }

    /** How long a request waits for an answer. */
    val timeout: Duration get() = timeoutMinutes.minutes

    companion object {
        /** The minutes a request waits for an answer when `timeout_minutes` is absent (story 162). */
        const val DEFAULT_TIMEOUT_MINUTES = 30

        private const val KEY = "approvals"
        private const val COMMANDS = "commands"
        private const val TIMEOUT_MINUTES = "timeout_minutes"
        private const val RUN = "run"
        private const val TIMEOUT_MS = "timeout_ms"
        private val KEYS = listOf(COMMANDS, TIMEOUT_MINUTES)
        private val ENTRY_KEYS = listOf(RUN, TIMEOUT_MS, RiskFlag.KEY)

        /**
         * The config of the `approvals:` value [approvals] as written (strings, lists, maps or null). A value that is
         * not a map, a key other than `commands` and `timeout_minutes`, a `timeout_minutes` that is not a positive whole
         * number, a `commands` that is not a list, an entry that is neither a non blank string nor a map with a non blank
         * `run` and an optional positive `timeout_ms`, and a command of more than one line, or with a control or format
         * character, fail with [WorkflowError.InvalidConfig] naming the key: a human reads the command in `loop status`
         * and approves it as shown. Two entries with the same command keep the first.
         */
        fun parse(approvals: Any?): ApprovalsConfig {
            val map =
                when (approvals) {
                    null -> return ApprovalsConfig()
                    is Map<*, *> -> approvals.entries.associate { (k, v) -> k.toString() to v }
                    else -> throw WorkflowError.InvalidConfig("$KEY must be a map, with $COMMANDS and $TIMEOUT_MINUTES")
                }
            map.keys.firstOrNull { it !in KEYS }?.let { unknown ->
                throw WorkflowError.InvalidConfig("$KEY.$unknown is not a key of $KEY, it takes ${KEYS.joinToString(", ")}")
            }
            val commands =
                when (val value = map[COMMANDS]) {
                    null -> emptyList()
                    is List<*> -> value.map(::entry)
                    else -> throw WorkflowError.InvalidConfig("$KEY.$COMMANDS must be a list of commands")
                }
            val minutes =
                map[TIMEOUT_MINUTES]?.let { positive(it, "$KEY.$TIMEOUT_MINUTES") }?.let { value ->
                    value.toIntOrNull() ?: throw WorkflowError.InvalidConfig("$KEY.$TIMEOUT_MINUTES is too large")
                } ?: DEFAULT_TIMEOUT_MINUTES
            return ApprovalsConfig(commands.distinctBy { it.run }, minutes)
        }

        /** One entry of `commands`: a string, or a map with `run` and an optional `timeout_ms`. */
        private fun entry(item: Any?): ApprovalCommand {
            val entry = "$KEY.$COMMANDS"
            return when (item) {
                is String -> ApprovalCommand(command(item))
                is Map<*, *> -> {
                    val fields = item.entries.associate { (k, v) -> k.toString() to v }
                    fields.keys.firstOrNull { it !in ENTRY_KEYS }?.let { unknown ->
                        throw WorkflowError.InvalidConfig(
                            "$unknown is not a key of an entry of $entry, it takes ${ENTRY_KEYS.joinToString(", ")}",
                        )
                    }
                    val run =
                        fields[RUN] as? String
                            ?: throw WorkflowError.InvalidConfig("each entry of $entry needs $RUN, the command as a string")
                    val timeout = fields[TIMEOUT_MS]?.let { positive(it, "$entry.$TIMEOUT_MS") }
                    val low = RiskFlag.lowRisk(fields[RiskFlag.KEY], "$entry.${RiskFlag.KEY}")
                    ApprovalCommand(command(run), timeout ?: ApprovalCommand.DEFAULT_TIMEOUT_MS, low)
                }
                else -> throw WorkflowError.InvalidConfig("$entry must list commands, each a string or a map with $RUN")
            }
        }

        private fun command(text: String): String {
            val command =
                text.trim().takeIf { it.isNotEmpty() }
                    ?: throw WorkflowError.InvalidConfig("$KEY.$COMMANDS must list non blank commands")
            if (!PrintableText.isPrintable(command)) {
                throw WorkflowError.InvalidConfig("$KEY.$COMMANDS must list commands of one line, with no control character")
            }
            return command
        }

        /** [value] as a positive whole number, from YAML's text or a number, else an error naming [key]. */
        private fun positive(
            value: Any,
            key: String,
        ): Long {
            val number =
                when (value) {
                    is Number -> value.toLong().takeIf { it.toDouble() == value.toDouble() }
                    is String -> value.trim().toLongOrNull()
                    else -> null
                }
            return number?.takeIf { it > 0 } ?: throw WorkflowError.InvalidConfig("$key must be a positive whole number")
        }
    }
}

private fun Long.toIntOrNull(): Int? = if (this <= Int.MAX_VALUE) toInt() else null
