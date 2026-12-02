package loop.core.channel

import loop.api.HumanChannel
import loop.api.HumanEvent
import loop.api.HumanNotice
import loop.core.events.PrintableText

/**
 * The `terminal` channel (m4-30, PLAN 12), the core [HumanChannel] and the default of `channel:`: one line per notice,
 * written through [write], which `loop run` points at its stderr. The line names the identifier, the event, the reason,
 * the URL when there is one and the next command to type, for example
 * `loop run: m4-30 needs you, approval_waiting: verified, waits for approval. Next: loop approve m4-30`.
 */
class TerminalChannel(
    private val write: (String) -> Unit,
) : HumanChannel {
    override fun notify(notice: HumanNotice): Result<Unit> =
        try {
            write(line(notice))
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }

    companion object {
        /** The characters of the reason kept on the line, so the line stays readable. */
        const val REASON_MAX: Int = 200

        /**
         * The one line of [notice], with no line break. The reason of an approval request is never cut here (Loop-179):
         * it holds the action, a host of up to 253 characters, which the human must see whole, and the agent's reason,
         * which [HumanNotices] already cut. The next command is one printable line too, like every other part.
         */
        fun line(notice: HumanNotice): String {
            val printable = oneLine(notice.reason).trimEnd('.')
            val reason = if (notice.event == HumanEvent.ApprovalRequestWaiting) printable else cut(printable)
            val about = listOfNotNull(reason.ifEmpty { null }, notice.url?.let(::oneLine)?.ifEmpty { null }).joinToString(", ")
            val what = if (about.isEmpty()) notice.event.wire else "${notice.event.wire}: $about"
            val next = notice.nextCommand?.let { " Next: ${oneLine(it)}" }.orEmpty()
            return "loop run: ${oneLine(notice.identifier)} needs you, $what.$next"
        }

        /** [text] cut to [REASON_MAX] characters on a character boundary (Loop-179), marked with `...` when it was. */
        private fun cut(text: String): String =
            if (text.length > REASON_MAX) PrintableText.cut(text, REASON_MAX).trimEnd() + "..." else text

        /** [text] as one printable line: no line break, control or format character reaches the terminal (m5-30). */
        private fun oneLine(text: String): String = PrintableText.oneLine(text)
    }
}
