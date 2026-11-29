package loop.api

/**
 * Whether the issue text a tracker hands over is trusted to give commands (m5-00): the commands of an issue's
 * acceptance criteria run on the host with `sh -lc`, so `acceptance_commands` runs only on a tracker whose plugin
 * declares [Trusted]. A tracker plugin declares it with [TrackerProvider.issueTextTrust].
 */
public sealed interface IssueTextTrust {
    /** Every possible editor of a dispatched issue's text is trusted. */
    public data object Trusted : IssueTextTrust

    /**
     * The issue text is not trusted to give commands. [reason] completes the sentence `tracker "<id>" <reason>`, such as
     * `trusts CONTRIBUTOR`, without a final period.
     */
    public data class Untrusted(
        public val reason: String,
    ) : IssueTextTrust

    public companion object {
        /** The answer of a tracker plugin that declares nothing. */
        public val UNDECLARED: IssueTextTrust = Untrusted("does not declare its issue text trusted")

        /**
         * How an [Issue.blockedReason] starts when its tracker blocks the issue for its author, such as GitHub's
         * `untrusted_author (CONTRIBUTOR)` (bl-157). A verification refuses the commands of such an issue as read now,
         * whatever its tracker declares (m5-00).
         */
        public const val UNTRUSTED_AUTHOR: String = "untrusted_author"

    }
}
