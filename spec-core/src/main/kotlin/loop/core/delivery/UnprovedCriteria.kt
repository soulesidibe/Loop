package loop.core.delivery

import loop.core.channel.RequestComments
import loop.core.events.PrintableText

/**
 * The acceptance criteria of a verified result that have no command, its judgment calls (m2-09): no check proves them, so
 * Loop names them to the person who approves the result. There are [count] of them, and [texts] holds the first ones, each
 * redacted, on one line and cut. A wait that an older Loop stored has a count at most, and no text.
 */
data class UnprovedCriteria(
    val count: Int,
    val texts: List<String>,
) {
    /** What the checks prove, for the first sentence of a comment: they all passed, but not for these criteria. */
    val checksPassed: String get() = if (count == 0) "every check passed" else "every check passed, but $sentence"

    val sentence: String get() = "${AutoMerge.withNoCommand(count)}, so no check proves ${if (count == 1) "it" else "them"}"

    /** One line of a comment per criterion, in a code span: anyone who can write the issue wrote it, so nothing of it renders. */
    fun comment(): List<String> = listed(RequestComments::inert)

    /** The lines for a terminal, none when a check proves every criterion. */
    fun terminal(): List<String> {
        if (count == 0) return emptyList()
        val items = listed { it }
        return listOf("$sentence, judge ${if (count == 1) "it" else "them"} yourself" + if (items.isEmpty()) "" else ":") + items
    }

    private fun listed(show: (String) -> String): List<String> {
        if (texts.isEmpty()) return emptyList()
        val more = count - texts.size
        return texts.map { "- ${show(PrintableText.oneLine(it))}" } + listOfNotNull("- and $more more".takeIf { more > 0 })
    }

    companion object {
        val NONE = UnprovedCriteria(0, emptyList())

        /**
         * The criteria [all], with the text of the first ones. Each is redacted with [redact] before it is cut, so a cut never
         * leaves part of a secret.
         */
        fun of(
            all: List<String>,
            redact: (String) -> String,
        ): UnprovedCriteria =
            UnprovedCriteria(
                all.size,
                all.take(AutoMerge.SHOWN).map { AutoMerge.cutLine(redact(PrintableText.oneLine(redact(it)))) }.filter { it.isNotBlank() },
            )

        /** The criteria of a stored wait: their [count], and their [texts] when the Loop that stored it kept them. */
        internal fun stored(
            count: Int,
            texts: List<String>,
        ): UnprovedCriteria = UnprovedCriteria(maxOf(count, texts.size), texts)
    }
}
