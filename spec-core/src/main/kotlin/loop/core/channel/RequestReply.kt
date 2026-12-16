package loop.core.channel

import java.util.regex.Pattern

/**
 * op-04: what a reply on the issue says to a mid run approval request. No model reads it, since an approved request
 * opens a host or runs a command outside the agent's sandbox: only an exact text decides one.
 *
 * - [Approve]: the whole comment, once trimmed, is `loop: approve <id>`.
 * - [Deny]: the comment starts with `loop: deny <id>`, the id ending at a blank or the end of the text, and may carry
 *   its reason after the blank. `loop: deny <id>-foo` or `loop: deny <id>, reason` is a remark.
 * - [Remark]: any other comment addressed to Loop, `loop: approve <id>` followed by more text included.
 *
 * The words are read in any case, and any Unicode blank, a no break space pasted from a phone too, separates them
 * (op-11). A comment not addressed to Loop, whose first word is not `loop:`, is no reply.
 */
sealed interface RequestReply {
    /** Approves the request [id]. */
    data class Approve(
        val id: String,
    ) : RequestReply

    /** Denies the request [id], with the [reason] written after it, null for none. */
    data class Deny(
        val id: String,
        val reason: String?,
    ) : RequestReply

    /** Decides nothing. */
    data object Remark : RequestReply

    companion object {
        // UNICODE_CHARACTER_CLASS (op-11): \s is every Unicode blank, the no break space a phone pastes included.
        private val APPROVE =
            Pattern.compile("""approve\s+([A-Za-z0-9]+)""", Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CHARACTER_CLASS).toRegex()
        private val DENY =
            Pattern
                .compile(
                    """deny\s+([A-Za-z0-9]+)(?:\s(.*))?""",
                    Pattern.CASE_INSENSITIVE or Pattern.DOTALL or Pattern.UNICODE_CHARACTER_CLASS,
                ).toRegex()

        /** What [text], a comment as written, says to a request, or null when it is not addressed to Loop. */
        fun parse(text: String): RequestReply? {
            val said = CommentAnswers.addressed(text) ?: return null
            APPROVE.matchEntire(said)?.let { return Approve(it.groupValues[1]) }
            DENY.matchEntire(said)?.let { match ->
                val reason = match.groupValues[2].trim()
                return Deny(match.groupValues[1], reason.ifEmpty { null })
            }
            return Remark
        }
    }
}
