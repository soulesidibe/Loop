package loop.core.approvals

import loop.core.events.PrintableText
import loop.core.workflow.WorkflowError

/**
 * The `approvals:` key (m5-30): [commands], the commands an agent may ask a human to approve with `request_approval`,
 * each as written, only its ends trimmed, so blanks inside quotes stay. None when the key is absent: an agent may then
 * ask for hosts only.
 */
data class ApprovalsConfig(
    val commands: List<String> = emptyList(),
) {
    companion object {
        private const val KEY = "approvals"
        private const val COMMANDS = "commands"
        private val KEYS = listOf(COMMANDS)

        /**
         * The config of the `approvals:` value [approvals] as written (strings, lists, maps or null). A value that is
         * not a map, a key other than `commands`, a `commands` that is not a list of non blank strings and a command of
         * more than one line, or with a control or format character, fail with [WorkflowError.InvalidConfig] naming
         * the key: a human reads the command in `loop status` and approves it as shown.
         */
        fun parse(approvals: Any?): ApprovalsConfig {
            val map =
                when (approvals) {
                    null -> return ApprovalsConfig()
                    is Map<*, *> -> approvals.entries.associate { (k, v) -> k.toString() to v }
                    else -> throw WorkflowError.InvalidConfig("$KEY must be a map, with $COMMANDS")
                }
            map.keys.firstOrNull { it !in KEYS }?.let { unknown ->
                throw WorkflowError.InvalidConfig("$KEY.$unknown is not a key of $KEY, it takes ${KEYS.joinToString(", ")}")
            }
            val commands =
                when (val value = map[COMMANDS]) {
                    null -> emptyList()
                    is List<*> ->
                        value.map { item ->
                            val command =
                                (item as? String)?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: throw WorkflowError.InvalidConfig("$KEY.$COMMANDS must be a list of non blank strings")
                            if (!PrintableText.isPrintable(command)) {
                                throw WorkflowError.InvalidConfig(
                                    "$KEY.$COMMANDS must list commands of one line, with no control character",
                                )
                            }
                            command
                        }
                    else -> throw WorkflowError.InvalidConfig("$KEY.$COMMANDS must be a list of commands")
                }
            return ApprovalsConfig(commands.distinct())
        }
    }
}
