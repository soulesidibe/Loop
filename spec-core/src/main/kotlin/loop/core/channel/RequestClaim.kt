package loop.core.channel

/**
 * op-11: what a comment a wait is about to read, the wait of a question (op-01) or of an approval (op-03), is to the
 * channel of the mid run requests ([RequestComments.claims]). Decided in code, before any reader sees the comment: a
 * reply written for a request never answers a question, approves a result or sends it back.
 */
sealed interface RequestClaim {
    /** Not a reply to a request: the wait reads it. */
    data object None : RequestClaim

    /**
     * The request channel decides it, the reply to an open request, or the store could not say: the wait skips it and
     * leaves it unread.
     */
    data object Skip : RequestClaim

    /**
     * A comment addressed to Loop that names the request [id], [named] true: an exact approval or denial of a request of
     * the issue which no longer reads it here (answered, dismissed, stale, not anchored, or written on the pull request),
     * or any comment, however it parses, holding a word equal to the id of a request of the project in any state. Or,
     * [named] false, an exact approval or denial whose id [id] looks like a request id and is no request of the project:
     * a mistyped id, or a date or a build number. [open] is true when the request [id] is of the issue, still waits for
     * its answer and is before its deadline, so the reply can point to the exact reply that decides it. The wait reads it
     * as nothing and replies once.
     */
    data class Closed(
        val id: String,
        val named: Boolean = true,
        val open: Boolean = false,
    ) : RequestClaim
}
