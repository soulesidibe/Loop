package loop.core.waiting

import loop.api.WaitingIssue

/**
 * The data keys of a wait record in the store (m2-04, m2-24, m2-25, m2-26). The store keeps the data as an opaque
 * map, so a record written by an earlier Loop decodes with these same keys. Only [Wait] and [Waits] read them;
 * `approved_by` and `approved_at` stay on `WaitingIssue`, since the store's `approve` writes them.
 */
object WaitKeys {
    /** The data key of the state the result moves the issue to. */
    const val TO: String = "to"

    /**
     * The data key of the name of the kind the issue was dispatched under (m4-18), on a verify and an approval wait and
     * kept by the merge wait that follows, so the delivery and a restored check follow that kind, not the one the issue
     * matches now. Absent on a wait stored before m4-18 and in Symphony mode.
     */
    const val KIND: String = "kind"

    /** The data key of the workspace fingerprint an approval wait was verified on. */
    const val FINGERPRINT: String = "fingerprint"

    /** The data key of the rendered check lines of an approval wait, one per line, for the pull request body (m2-25). */
    const val CHECKS: String = "checks"

    /** The data key of the number of judgment calls of an approval wait (m2-25). */
    const val JUDGMENT_CALLS: String = "judgment_calls"

    /**
     * The data key of the text of the first judgment calls of an approval wait, redacted, one per line, which a person is
     * shown to judge. Absent when there is none and on a wait that an older Loop stored.
     */
    const val UNPROVED_CRITERIA: String = "unproved_criteria"

    /**
     * The data key of the scale of the verified result of an approval wait (op-17), [DiffScale.wire], shown in its
     * anchor. Absent when git could not count it, for a plain kind and on a wait stored before op-17.
     */
    const val DIFF: String = "diff"

    /** The data key of the URL of the pull request already commented on the issue by an earlier delivery (m2-25). */
    const val PULL_REQUEST: String = "pull_request"

    /**
     * The data key of the issue's base branch (Loop-221), the one its attempt started from and its pull request targets,
     * kept from the first dispatch through the verify, approval, ask and merge waits. A wait of an older Loop has none and
     * keeps the workflow's `delivery.pull_request.base`.
     */
    const val BASE: String = "base"

    /** The data key of the number of the pull request a merge wait merges (m2-26). */
    const val PULL_REQUEST_NUMBER: String = "pull_request_number"

    /** The data key of the phase of a merge wait, [PHASE_CHECK] or [PHASE_MERGE] (m2-26). */
    const val PHASE: String = "phase"

    /**
     * The data key of the base commit the merge check of a merge wait ran against, empty before the first (m2-26).
     * In phase [PHASE_CHECK] it is written before Loop merges the base, so a stop after the merge commit finds it.
     */
    const val BASE_SHA: String = "base_sha"

    /** The data key of the fingerprint the result was verified on before its merge check (m2-26). */
    const val VERIFIED_FINGERPRINT: String = "verified_fingerprint"

    /** The data key of the commit that passed the merge check, the one merged, empty before (m2-26). */
    const val MERGED_HEAD: String = "merged_head"

    /** The data key of the round of the merge check, from 1, redone when the base moved (m2-26). */
    const val ROUND: String = "round"

    /**
     * The data key set to `true` once a merge was refused because a branch moved under it (m2-26): a second such
     * refusal counts as permanent.
     */
    const val MERGE_RETRY: String = "merge_retry"

    /**
     * The data key of the merge commit a merge check made in phase [PHASE_CHECK], stored right after the merge and before
     * it is pushed early, so its Actions runs start while the checks run (bl-174). A pull request merged at it during the
     * check is a human merge.
     */
    const val CANDIDATE_HEAD: String = "candidate_head"

    /** The data key set to `true` once [CANDIDATE_HEAD] was pushed, so the later push of the same commit records nothing. */
    const val CANDIDATE_PUSHED: String = "candidate_pushed"

    /** The keys of the early push, dropped by every new round of the merge check (bl-174). */
    internal val CANDIDATE_KEYS: Set<String> = setOf(CANDIDATE_HEAD, CANDIDATE_PUSHED)

    /**
     * The data key set to `true` right before Loop calls the merge of the pull request in phase [PHASE_MERGE] (bl-181),
     * so a pull request found merged afterwards, after a stop or a failed move, is Loop's own merge, and one found merged
     * without it is a human merge. Dropped by every new round of the merge check. Once set, `loop send-back` no longer
     * takes the wait (Loop-560).
     */
    const val MERGE_CALLED: String = WaitingIssue.MERGE_CALLED

    /** The data key of the time the merged head was pushed for the CI wait, phase [PHASE_CI] (m3-15). */
    const val CI_STARTED_AT: String = "ci_started_at"

    /**
     * The data key of the milliseconds the CI wait has counted so far (m3-15): only the time between two answered polls,
     * so a hold, an unreachable provider or a restart never counts toward the timeout or the grace.
     */
    const val CI_WAITED_MS: String = "ci_waited_ms"

    /**
     * The data key of the key of the notice a human was sent for an approval wait (m4-30), `<issue id>|<wait reason>|<since>`,
     * so the same wait saved again on a later tick or read back after a restart never notifies twice. Dropped by the
     * transitions that make a new wait for the human, a delivery that failed for good and a merge that fell back.
     */
    const val HUMAN_NOTICE: String = "human_notice"

    /**
     * The data key of the state the issue was in when its agent asked a question (m4-31), or when its approval wait
     * started (bl-252): a human move of the issue to another state ends the ask wait and rejects the approval wait. The
     * merge wait copies it from the approval wait, unused there.
     */
    const val STATE: String = "state"

    /**
     * The data key of the kind of an agent's question (m4-31), one of `engineering`, `design`, `product` and `human`. Not
     * [KIND], which is the kind the issue was dispatched under.
     */
    const val QUESTION_KIND: String = "question_kind"

    /**
     * The data key of an agent's question as Loop posted it on the issue, redacted (m4-52), so the attempt after the
     * answer is shown the question with its answer.
     */
    const val QUESTION: String = "question"

    /**
     * The data keys of the anchor of an ask wait (op-01): the id of the comment Loop posted for the question and GitHub's
     * `created_at` of it. The comment channel reads only the comments GitHub created after it.
     */
    const val ANCHOR_ID: String = "anchor_id"
    const val ANCHOR_AT: String = "anchor_at"

    /** The data key set once an anchor post failed and was recorded (op-01), so a failure that repeats records once. */
    const val ANCHOR_FAILED: String = "anchor_failed"

    /** The data key of the ids of the comments the comment channel read for the wait, comma separated (op-01). */
    const val COMMENTS_READ: String = WaitingIssue.COMMENTS_READ

    /** The data key of the number of `comment_ignored` records of the wait (op-01), at most 20. */
    const val COMMENTS_IGNORED: String = "comments_ignored"

    /** The data key of the ids of the replies Loop posted for the wait, comma separated (op-01): never read. */
    const val OWN_COMMENTS: String = "own_comments"

    /**
     * The data key of why an approval wait waits again (op-03), written when it falls back unapproved from a refused
     * merge, a red CI, an auto merge fallback or a failed delivery: its new anchor says it. Absent on a wait at its start.
     */
    const val ANCHOR_REASON: String = "anchor_reason"

    /**
     * The data key of the number of times an approval wait fell back unapproved (op-12), absent at its start: with the
     * wait's start it makes the key of its anchor ([Wait.anchorKey]), so the anchor of each fall back has a key of its own.
     * Kept by the merge wait and every fall back, never dropped with [CHANNEL_KEYS].
     */
    const val ANCHOR_ROUND: String = "anchor_round"

    /**
     * The data key of the anchor key of an approval wait a refused merge left (op-12), made from the merge wait's start
     * and the new round, so a merge refused again after a store that lost the wait gives the same key, and Loop adopts the
     * anchor it posted the first time instead of posting a second one.
     */
    const val ANCHOR_KEY: String = "anchor_key"

    /**
     * The data key of the comment of a fall back whose anchored post failed (op-12), such as the reasons a merge was
     * refused: the anchor posted on a later tick says it, so the reasons are not lost.
     */
    const val ANCHOR_TEXT: String = "anchor_text"

    /**
     * The keys of the comment channel of one wait (op-01, op-03). An approval wait that becomes an unapproved
     * `Waiting(approval)` again drops them all, so it gets a new anchor and no comment read for the wait before counts.
     */
    internal val CHANNEL_KEYS: Set<String> =
        setOf(ANCHOR_ID, ANCHOR_AT, ANCHOR_FAILED, COMMENTS_READ, COMMENTS_IGNORED, OWN_COMMENTS, ANCHOR_REASON, ANCHOR_KEY, ANCHOR_TEXT)

    /**
     * The [CHANNEL_KEYS] a merge wait keeps from its approval wait (Loop-560): the anchor and the comments read and
     * posted, so the comment channel reads the send backs written after them until the merge is called.
     */
    internal val MERGE_CHANNEL_KEYS: Set<String> = setOf(ANCHOR_ID, ANCHOR_AT, COMMENTS_READ, COMMENTS_IGNORED, OWN_COMMENTS)

    /** The merge check runs: fetch the base, merge it, run the checks again (m2-26). */
    const val PHASE_CHECK: String = "check"

    /** The merge check passed: push the merged head, read the base again, merge the pull request (m2-26). */
    const val PHASE_MERGE: String = "merge"

    /** The merge check passed and the merged head was pushed: wait for its Actions runs (m3-15). */
    const val PHASE_CI: String = "ci"

    /** The keys of the CI wait, dropped by every new round of the merge check (m3-15). */
    internal val CI_KEYS: Set<String> = setOf(CI_STARTED_AT, CI_WAITED_MS)

    /** The keys only a merge wait holds, dropped when it goes back to an approval wait. */
    internal val MERGE_KEYS: Set<String> =
        setOf(PULL_REQUEST_NUMBER, PHASE, BASE_SHA, VERIFIED_FINGERPRINT, MERGED_HEAD, ROUND, MERGE_RETRY, MERGE_CALLED) + CI_KEYS +
            CANDIDATE_KEYS
}
