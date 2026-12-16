package loop.core.channel

/**
 * op-04: what a reply on the issue says to a mid run approval request. No model reads it, since an approved request
 * opens a host or runs a command outside the agent's sandbox: only an exact text decides one.
 *
 * - [Approve]: the whole comment, once trimmed, is `loop: approve <id>`.
 * - [Deny]: the comment starts with `loop: deny <id>`, the id a whole word, and may carry its reason after the id.
 * - [Remark]: any other comment addressed to Loop, `loop: approve <id>` followed by more text included.
 *
 * The words are read in any case. A comment not addressed to Loop, whose first word is not `loop:`, is no reply.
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
        private val APPROVE = Regex("""approve\s+([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
        private val DENY =
            Regex("""deny\s+([A-Za-z0-9]+)(?![A-Za-z0-9])(.*)""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

        /** The leading characters dropped from a denial's reason: blanks and the punctuation that ends the id. */
        private const val REASON_LEAD = " \t\r\n,.;:-"

        /** What [text], a comment as written, says to a request, or null when it is not addressed to Loop. */
        fun parse(text: String): RequestReply? {
            val said = CommentAnswers.addressed(text) ?: return null
            APPROVE.matchEntire(said)?.let { return Approve(it.groupValues[1]) }
            DENY.matchEntire(said)?.let { match ->
                val reason = match.groupValues[2].trimStart { it in REASON_LEAD }.trim()
                return Deny(match.groupValues[1], reason.ifEmpty { null })
            }
            return Remark
        }
    }
}
