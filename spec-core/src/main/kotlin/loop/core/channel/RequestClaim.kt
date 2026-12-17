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
     * An approval or a denial that names the request [id] of the issue, which no longer reads it here: answered,
     * dismissed, stale, not anchored, or written on the pull request. The wait reads it as nothing and replies once.
     */
    data class Closed(
        val id: String,
    ) : RequestClaim
}
