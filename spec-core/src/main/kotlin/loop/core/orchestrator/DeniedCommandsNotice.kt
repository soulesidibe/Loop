package loop.core.orchestrator

import loop.core.workflow.ContextConfig
import loop.core.workflow.TokenCounters
import loop.core.workflow.ToolOutputTrim

/**
 * The paragraph of the continuation guidance that names the calls the runtime denied by policy in the turn before
 * (m5-07, bl-267). A denial never fails a turn that ended normally: the attempt goes on, and the next turn tells the
 * agent each denied call is not allowed, so a stricter policy never costs an attempt. The runner names the calls on
 * its `TurnCompleted` event.
 */
internal object DeniedCommandsNotice {
    /** The first line of the paragraph; the denied calls follow, one per line. */
    const val HEADER =
        "The runtime denied these calls of your previous turn by policy, so they did not run. They are not allowed: " +
            "do not run them again, find another way, or comment and move the issue to needs_info if you are blocked."

    /** Where the agent finds a call the paragraph cut. */
    const val FULL_AT = "Your previous turn shows each denied call whole."

    /**
     * The paragraph naming [commands] after a blank line, each distinct call once, on one line and in the order the
     * runner gave, trimmed to [toolOutputTokens] like any tool output (m3-14). Empty when no call was denied.
     */
    fun text(
        commands: List<String>,
        toolOutputTokens: Int = ContextConfig().toolOutputTokens,
    ): String {
        val named = commands.map { it.replace(WHITESPACE, " ").trim() }.filter { it.isNotEmpty() }.distinct()
        if (named.isEmpty()) return ""
        val text = (listOf(HEADER) + named.map { "- $it" }).joinToString("\n")
        return "\n\n" + ToolOutputTrim.trim(text, toolOutputTokens, TokenCounters.estimate, FULL_AT)
    }

    private val WHITESPACE = Regex("[\\s\\p{Cntrl}\\u0085\\u2028\\u2029]+")
}
