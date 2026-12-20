package loop.core.orchestrator

/**
 * Loop-517: the reasons a poll left out the issues the tracker returned, the keys of [TickResult.leftOut]. A skip
 * reason of `candidate_skipped` is counted under its first word, such as `not_ready` or `area_busy`; the kinds below
 * are those no `candidate_skipped` gives.
 */
object LeftOut {
    /** An issue its tracker blocks, whatever the blocker. */
    const val BLOCKED = "blocked"

    /** An issue without a required label of its tracker; the key is followed by the labels it lacks, see [missingLabel]. */
    const val MISSING_LABEL = "missing_label"

    /** An issue no longer in an active state of its tracker, or in a terminal one. */
    const val NOT_ACTIVE = "not_active"

    /** A parked issue, which waits for `loop resume` or a change of the issue. */
    const val PARKED = "parked"

    /** An issue busy for a reason none of the kinds below tells, the rest of the candidate filter. */
    const val BUSY = "busy"

    /** Loop-538: an issue whose attempt runs, is claimed, or ended in this tick. */
    const val RUNNING = "running"

    /** Loop-538: an issue whose submitted result is being verified. */
    const val VERIFYING = "verifying"

    /** Loop-538: an issue whose verified result waits for `loop approve`. */
    const val WAITING_APPROVAL = "waiting_approval"

    /** Loop-538: an issue whose approved result waits for its merge check or its merge. */
    const val WAITING_MERGE = "waiting_merge"

    /** Loop-538: an issue whose merged head waits for its CI runs. */
    const val WAITING_CI = "waiting_ci"

    /** Loop-538: an issue whose agent asked a question with `ask`, waiting for `loop answer`. */
    const val WAITING_ANSWER = "waiting_answer"

    /** Loop-538: an issue with a retry queued and not yet due. */
    const val RETRYING = "retrying"

    /** Loop-538: an issue in `needs_info`, by state or by label; the key is followed by the state or the label. */
    const val NEEDS_INFO = "needs_info"

    /** Loop-538: an issue handed off for review, by state or by label; the key is followed by the state or the label. */
    const val IN_REVIEW = "in_review"

    /** A candidate held back because the run is draining (m4-10). */
    const val DRAINING = "draining"

    /** The kinds whose issues the `--once` summary names, those a human acts on one by one (Loop-538). */
    val NAMED: Set<String> =
        setOf(RUNNING, VERIFYING, WAITING_APPROVAL, WAITING_MERGE, WAITING_CI, WAITING_ANSWER, RETRYING, NEEDS_INFO, IN_REVIEW)

    /** The key of an issue that lacks [labels], such as `missing_label ready-for-agent`. */
    fun missingLabel(labels: List<String>): String = "$MISSING_LABEL ${labels.joinToString(", ")}"

    /** The key of an issue that waits in the `needs_info` state or label [name], as written. */
    fun needsInfo(name: String): String = "$NEEDS_INFO $name"

    /** The key of an issue that waits in the review state or label [name], as written. */
    fun inReview(name: String): String = "$IN_REVIEW $name"

    /** The key a `candidate_skipped` [reason] is counted under: its first word. */
    fun kindOf(reason: String): String = reason.substringBefore(' ')

    /**
     * Loop-538: the key of an issue left out in [names], its state or its labels, when one of them is a handoff Loop
     * made: `needs_info` or `needs-info` for a question, `review` or `needs-review` for a review. Null otherwise.
     */
    fun handoff(names: List<String>): String? {
        names.firstOrNull { normalized(it) == NEEDS_INFO }?.let { return needsInfo(it.trim()) }
        names.firstOrNull { normalized(it) in REVIEW }?.let { return inReview(it.trim()) }
        return null
    }

    private val REVIEW = setOf("review", "needs_review")

    private fun normalized(name: String): String =
        name
            .trim()
            .lowercase()
            .replace('-', '_')
            .replace(' ', '_')
}

/** Loop-538: an issue a poll left out, by its core [id] and its [identifier], so the summary can name it. */
data class LeftOutIssue(
    val id: String,
    val identifier: String,
)
