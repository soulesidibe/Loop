package loop.core.approvals

import loop.core.events.PrintableText
import loop.core.sandbox.NetworkConfig
import loop.core.workflow.WorkflowError
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The `guard:` key of `WORKFLOW.md` (m5-36, story 163): the [model] of the guard, which judges each mid run approval
 * request before the operator, and the audit's gray findings. Absent, the default, there is no guard: every request goes
 * to the operator and the audit's findings stay as the audit found them. Its runtime follows the model name, as
 * `risk.reviewer`'s does. A guard that does not answer within [TIMEOUT] counts as `ask_human`.
 */
data class GuardConfig(
    val model: String,
) {
    companion object {
        /** How long the guard may take to answer one question. */
        val TIMEOUT: Duration = 2.minutes

        private const val KEY = "guard"
        private const val MODEL = "model"

        /**
         * The guard of the `guard:` value [guard] as written, null when absent. A value that is not a map, a key other
         * than `model`, and a `model` that is not a non blank string of one printable line fail with
         * [WorkflowError.InvalidConfig] naming the key.
         */
        fun parse(guard: Any?): GuardConfig? {
            val map =
                when (guard) {
                    null -> return null
                    is Map<*, *> -> guard.entries.associate { (k, v) -> k.toString() to v }
                    else -> throw WorkflowError.InvalidConfig("$KEY must be a map with $MODEL, such as { $MODEL: claude-haiku-4-5 }")
                }
            map.keys.firstOrNull { it != MODEL }?.let { unknown ->
                throw WorkflowError.InvalidConfig("$KEY.$unknown is not a key of $KEY, it takes $MODEL")
            }
            val model =
                (map[MODEL] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw WorkflowError.InvalidConfig("$KEY.$MODEL must name the guard's model, a non blank string")
            if (!PrintableText.isPrintable(model) || model.any { it.isWhitespace() }) {
                throw WorkflowError.InvalidConfig("$KEY.$MODEL must be one word, with no blank or control character")
            }
            return GuardConfig(model)
        }

        /**
         * The load's warning of a workflow that marks an entry of `approvals.commands` or `sandbox.network.ask` ([network])
         * `risk: low` with no [guard]: only the guard reads the flag, so the operator still answers every request. Null
         * when there is a guard or no entry is so marked.
         */
        fun unusedLowRisk(
            guard: GuardConfig?,
            approvals: ApprovalsConfig,
            network: NetworkConfig?,
        ): String? {
            if (guard != null) return null
            val marked = approvals.commands.count { it.lowRisk } + network?.ask.orEmpty().count { it.lowRisk }
            if (marked == 0) return null
            val entries = if (marked == 1) "1 entry is" else "$marked entries are"
            return "$entries marked ${RiskFlag.KEY}: ${RiskFlag.LOW}, but the workflow sets no $KEY, so the operator answers " +
                "every request all the same. Add $KEY: { $MODEL: <name> } or drop the flag"
        }
    }
}

/**
 * The `risk` key of an entry an agent may request (m5-36, the owner's decision of 2026-12-04): `risk: low` on an entry
 * of `approvals.commands` or of `sandbox.network.ask` lets the guard approve a request that matches it. `low` is the
 * only value; an entry without the key is not low risk, and its requests always reach the operator.
 */
object RiskFlag {
    const val KEY = "risk"
    const val LOW = "low"

    /** True for `low`, false for none; any other value fails with [WorkflowError.InvalidConfig] naming [key]. */
    fun lowRisk(
        value: Any?,
        key: String,
    ): Boolean =
        when (val text = value?.toString()?.trim()?.lowercase()) {
            null -> false
            LOW -> true
            else -> throw WorkflowError.InvalidConfig("$key must be $LOW when set, got \"$text\"")
        }
}
