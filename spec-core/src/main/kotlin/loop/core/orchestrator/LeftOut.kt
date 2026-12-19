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

    /** An issue already running, claimed, waiting or with a retry pending. */
    const val BUSY = "busy"

    /** A candidate held back because the run is draining (m4-10). */
    const val DRAINING = "draining"

    /** The key of an issue that lacks [labels], such as `missing_label ready-for-agent`. */
    fun missingLabel(labels: List<String>): String = "$MISSING_LABEL ${labels.joinToString(", ")}"

    /** The key a `candidate_skipped` [reason] is counted under: its first word. */
    fun kindOf(reason: String): String = reason.substringBefore(' ')
}
