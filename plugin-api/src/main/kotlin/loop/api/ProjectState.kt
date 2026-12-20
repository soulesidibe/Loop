package loop.api

import kotlin.time.Instant

/**
 * Stores the claims of a Project, so a restart knows which issues a dead process held (m2-02).
 * One record per claimed issue, written when its attempt starts and removed when it ends.
 * Like [EventSink], implementations return a failed [Result] instead of throwing.
 */
public interface Claims {
    /** Writes [claim], replacing any record for the same project and issue id. */
    public suspend fun claim(claim: Claim): Result<Unit>

    /** Every claim of [projectId], in no particular order. */
    public suspend fun claims(projectId: ProjectId): Result<List<Claim>>

    /** Removes the claim of [issueId], doing nothing when there is none. */
    public suspend fun release(
        projectId: ProjectId,
        issueId: String,
    ): Result<Unit>

    public companion object {
        /** Keeps nothing: every write succeeds, every read is empty. */
        public val NONE: Claims =
            object : Claims {
                override suspend fun claim(claim: Claim): Result<Unit> = Result.success(Unit)

                override suspend fun claims(projectId: ProjectId): Result<List<Claim>> = Result.success(emptyList())

                override suspend fun release(
                    projectId: ProjectId,
                    issueId: String,
                ): Result<Unit> = Result.success(Unit)
            }
    }
}

/**
 * One claimed issue: the [attemptId] working it in [runId], and the agent session of that attempt
 * once it started ([sessionId], and [runtimeSessionId] when the runtime reports one).
 */
public data class Claim(
    public val projectId: ProjectId,
    public val issueId: String,
    public val identifier: String,
    public val attemptId: AttemptId,
    public val runId: RunId?,
    public val claimedAt: Instant,
    public val sessionId: SessionId? = null,
    public val runtimeSessionId: String? = null,
) {
    init {
        require(projectId.value.isNotBlank()) { "Claim needs a project id" }
        require(issueId.isNotBlank()) { "Claim needs an issue id" }
    }
}

/**
 * Stores the retry bookkeeping of a Project, one record per issue: its queued retry and its
 * counters (m2-02), so a restart keeps the due time and the attempt cap. Like [EventSink],
 * implementations return a failed [Result] instead of throwing.
 */
public interface RetryStates {
    /** Writes [state], replacing any record for the same project and issue id. */
    public suspend fun saveRetryState(state: RetryState): Result<Unit>

    /** Removes the record of [issueId], doing nothing when there is none. */
    public suspend fun deleteRetryState(
        projectId: ProjectId,
        issueId: String,
    ): Result<Unit>

    /** Every record of [projectId], in no particular order. */
    public suspend fun retryStates(projectId: ProjectId): Result<List<RetryState>>

    public companion object {
        /** Keeps nothing: every write succeeds, every read is empty. */
        public val NONE: RetryStates =
            object : RetryStates {
                override suspend fun saveRetryState(state: RetryState): Result<Unit> = Result.success(Unit)

                override suspend fun deleteRetryState(
                    projectId: ProjectId,
                    issueId: String,
                ): Result<Unit> = Result.success(Unit)

                override suspend fun retryStates(projectId: ProjectId): Result<List<RetryState>> = Result.success(emptyList())
            }
    }
}

/**
 * The retry bookkeeping of one issue. [retry] is its queued retry, null when none is queued;
 * [failures] is the consecutive failure count (`retries.max_attempts`) and [noProgress] the
 * consecutive no progress count (`retries.max_continuations`).
 */
public data class RetryState(
    public val projectId: ProjectId,
    public val issueId: String,
    public val identifier: String,
    public val retry: QueuedRetry?,
    public val failures: Int,
    public val noProgress: Int,
) {
    init {
        require(projectId.value.isNotBlank()) { "Retry state needs a project id" }
        require(issueId.isNotBlank()) { "Retry state needs an issue id" }
    }
}

/** A queued retry: the spec [attempt], when it is due, and the last error, null for a continuation. */
public data class QueuedRetry(
    public val attempt: Int,
    public val dueAt: Instant,
    public val error: String?,
)

/**
 * Stores the waiting issues of a Project (m2-04): an issue Loop is waiting on, for example the checks of a
 * submitted result, is not dispatched while it waits, whatever its tracker state, and the wait survives a
 * restart. One record per issue. Like [EventSink], implementations return a failed [Result] instead of throwing.
 */
public interface WaitingIssues {
    /** Writes [issue], replacing any record for the same project and issue id. */
    public suspend fun startWaiting(issue: WaitingIssue): Result<Unit>

    /** Every waiting issue of [projectId], in no particular order. */
    public suspend fun waitingIssues(projectId: ProjectId): Result<List<WaitingIssue>>

    /** Removes the record of [issueId], doing nothing when there is none. */
    public suspend fun endWaiting(
        projectId: ProjectId,
        issueId: String,
    ): Result<Unit>

    /**
     * Removes the record of [issueId] only when it is a [WaitReason.Approval] wait neither approved nor sent back (bl-224),
     * so a reaction that read the wait earlier never deletes a `loop approve` or a `loop send-back` committed since. The
     * record as it was before the call, removed or not, null when [issueId] does not wait. This default reads then
     * removes; a store that can do it in one transaction overrides it.
     */
    public suspend fun endUndecidedApproval(
        projectId: ProjectId,
        issueId: String,
    ): Result<WaitingIssue?> =
        waitingIssues(projectId).mapCatching { records ->
            val found = records.firstOrNull { it.issueId == issueId } ?: return@mapCatching null
            if (found.reason == WaitReason.Approval && !found.approved && !found.sentBack) endWaiting(projectId, issueId).getOrThrow()
            found
        }

    /**
     * Replaces the [WaitReason.Approval] wait Loop [read] by [replacement], or removes it when [replacement] is null, only
     * while the store still holds that wait ([WaitingIssue.holdsApprovalAsRead]): same reason, `since` and attempt id, and
     * the same decision (bl-250). So Loop's own writes of a wait it read earlier never overwrite a `loop approve` or a
     * `loop send-back` committed since. A row decided or started again since is kept as it is, and a missing row writes
     * nothing. The record as the store holds it after the call: [replacement] when it was written, null when the wait was
     * removed or there is none, the kept row otherwise. This default reads then writes; a store that can do it in one
     * transaction overrides it.
     */
    public suspend fun replaceApproval(
        read: WaitingIssue,
        replacement: WaitingIssue?,
    ): Result<WaitingIssue?> =
        waitingIssues(read.projectId).mapCatching { records ->
            require(replacement == null || replacement.issueId == read.issueId) { "A replacement must be of the same issue" }
            val found = records.firstOrNull { it.issueId == read.issueId } ?: return@mapCatching null
            if (!found.holdsApprovalAsRead(read)) return@mapCatching found
            if (replacement == null) endWaiting(read.projectId, read.issueId).getOrThrow() else startWaiting(replacement).getOrThrow()
            replacement
        }

    /**
     * Marks the [WaitReason.Approval] wait of [issueId] approved by [by] at [at] (m2-24), in its data under
     * [WaitingIssue.APPROVED_BY] and [WaitingIssue.APPROVED_AT]. A wait already approved, a wait sent back (m4-32), or a
     * wait for another reason, is left as it is. The record as it is after the call, null when [issueId] does not wait.
     * It goes through the version that takes the id of a comment read, with none.
     */
    public suspend fun approve(
        projectId: ProjectId,
        issueId: String,
        by: String,
        at: Instant,
    ): Result<WaitingIssue?> = approve(projectId, issueId, by, at, comment = null).map { it.record }

    /**
     * Approves the wait of [issueId] as the other version does, and in the same write adds the id of [comment], when given,
     * to the comments the comment channel read for the wait ([WaitingIssue.COMMENTS_READ]) (op-11): the comment that
     * decided the wait is read exactly when the decision is written. A [comment] decides only the wait it was read for,
     * same `since` and attempt id ([WaitingIssue.holdsWaitOf]); any other wait of the issue is kept as it is. What the
     * call did, [WaitDecision]. This default reads then writes; a store that can do it in one transaction overrides it.
     */
    public suspend fun approve(
        projectId: ProjectId,
        issueId: String,
        by: String,
        at: Instant,
        comment: ReadComment?,
    ): Result<WaitDecision> =
        decide(
            projectId,
            issueId,
            { it.reason == WaitReason.Approval && !it.approved && !it.sentBack && it.holdsWaitOf(comment) },
        ) { found ->
            found
                .copy(data = found.data + mapOf(WaitingIssue.APPROVED_BY to by, WaitingIssue.APPROVED_AT to at.toString()))
                .withCommentRead(comment?.id)
        }

    /**
     * Marks the [WaitReason.Ask] wait of [issueId] answered by [by] at [at] with [answer] (m4-52), in its data under
     * [WaitingIssue.ANSWER], [WaitingIssue.ANSWERED_BY] and [WaitingIssue.ANSWERED_AT]. A wait already answered, or a
     * wait for another reason, is left as it is. The record as it is after the call, null when [issueId] does not wait.
     * It goes through the version that takes the id of a comment read, with none.
     */
    public suspend fun answer(
        projectId: ProjectId,
        issueId: String,
        by: String,
        answer: String,
        at: Instant,
    ): Result<WaitingIssue?> = answer(projectId, issueId, by, answer, at, comment = null).map { it.record }

    /**
     * Answers the wait of [issueId] as the other version does, and in the same write adds the id of [comment], when given, to
     * the comments read for the wait (op-11). What the call did, [WaitDecision]. This default reads then writes; a store
     * that can do it in one transaction overrides it.
     */
    public suspend fun answer(
        projectId: ProjectId,
        issueId: String,
        by: String,
        answer: String,
        at: Instant,
        comment: ReadComment?,
    ): Result<WaitDecision> =
        decide(projectId, issueId, {
            it.reason == WaitReason.Ask && it.data[WaitingIssue.ANSWERED_AT] == null && it.holdsWaitOf(comment)
        }) { found ->
            found.copy(data = found.data + WaitingIssue.answerData(by, answer, at)).withCommentRead(comment?.id)
        }

    /**
     * Replaces the [WaitReason.Ask] wait Loop [read] by [replacement] only while the store still holds it unanswered as
     * it was read ([WaitingIssue.holdsAskAsRead]): same reason, `since` and attempt id, and no answer (op-01). So what the
     * comment channel writes of a wait, the comments it read and its anchor, never overwrites a `loop answer` committed
     * since. The record as the store holds it after the call: [replacement] when it was written, the kept row otherwise,
     * null when there is none. This default reads then writes; a store that can do it in one transaction overrides it.
     */
    public suspend fun replaceAsk(
        read: WaitingIssue,
        replacement: WaitingIssue,
    ): Result<WaitingIssue?> =
        waitingIssues(read.projectId).mapCatching { records ->
            require(replacement.issueId == read.issueId) { "A replacement must be of the same issue" }
            val found = records.firstOrNull { it.issueId == read.issueId } ?: return@mapCatching null
            if (!found.holdsAskAsRead(read)) return@mapCatching found
            startWaiting(replacement).getOrThrow()
            replacement
        }

    /**
     * Replaces the [WaitReason.Merge] wait of [replacement]'s issue by [replacement] only while the store still holds a
     * merge wait of that issue started by the same attempt (Loop-560, [WaitingIssue.holdsMergeOf]). So what the merge
     * path writes of a wait it read earlier, the `merge_called` stored right before the merge call included, never
     * overwrites a `loop send-back` committed since, which turned the row into an approval wait. The record as the store
     * holds it after the call: [replacement] when it was written, the kept row otherwise, null when there is none. This
     * default reads then writes; a store that can do it in one transaction overrides it.
     */
    public suspend fun replaceMerge(replacement: WaitingIssue): Result<WaitingIssue?> =
        waitingIssues(replacement.projectId).mapCatching { records ->
            val found = records.firstOrNull { it.issueId == replacement.issueId } ?: return@mapCatching null
            if (!found.holdsMergeOf(replacement)) return@mapCatching found
            startWaiting(replacement).getOrThrow()
            replacement
        }

    /**
     * Removes the [WaitReason.Merge] wait of [read]'s issue only while the store still holds a merge wait of that issue
     * started by the same attempt (Loop-560, [WaitingIssue.holdsMergeOf]). So the merge path never ends a wait that a
     * `loop send-back` committed since turned into a sent back approval wait: the owner's reason stays for the next
     * attempt. The record as it was before the call, removed or not, null when [read]'s issue does not wait. This default
     * reads then removes; a store that can do it in one transaction overrides it.
     */
    public suspend fun endMerge(read: WaitingIssue): Result<WaitingIssue?> =
        waitingIssues(read.projectId).mapCatching { records ->
            val found = records.firstOrNull { it.issueId == read.issueId } ?: return@mapCatching null
            if (found.holdsMergeOf(read)) endWaiting(read.projectId, read.issueId).getOrThrow()
            found
        }

    /**
     * Marks the wait of [issueId] sent back by [by] at [at] with [reason] when [WaitingIssue.canBeSentBack] holds (m4-32,
     * Loop-560): a [WaitReason.Approval] wait, approved or not, or a [WaitReason.Merge] wait whose merge Loop has not
     * called, which becomes an approval wait. Its approval keys go, so it is never delivered, and its data holds
     * [WaitingIssue.SENT_BACK_REASON], [WaitingIssue.SENT_BACK_BY] and [WaitingIssue.SENT_BACK_AT]. Any other wait is
     * left as it is. The record as it is after the call, null when [issueId] does not wait. It goes through the version
     * that takes the id of a comment read, with none.
     */
    public suspend fun sendBack(
        projectId: ProjectId,
        issueId: String,
        by: String,
        reason: String,
        at: Instant,
    ): Result<WaitingIssue?> = sendBack(projectId, issueId, by, reason, at, comment = null).map { it.record }

    /**
     * Sends the wait of [issueId] back as the other version does, and in the same write adds the id of [comment], when given,
     * to the comments read for the wait (op-11). What the call did, [WaitDecision]. This default reads then writes; a
     * store that can do it in one transaction overrides it.
     */
    public suspend fun sendBack(
        projectId: ProjectId,
        issueId: String,
        by: String,
        reason: String,
        at: Instant,
        comment: ReadComment?,
    ): Result<WaitDecision> =
        decide(projectId, issueId, { it.canBeSentBack && it.holdsWaitOf(comment) }) { found ->
            found.sentBack(by, reason, at).withCommentRead(comment?.id)
        }

    /**
     * The read then write of the defaults of [approve], [answer] and [sendBack]: the record of [issueId] [decided] when
     * [open] holds for it, else kept.
     */
    private suspend fun decide(
        projectId: ProjectId,
        issueId: String,
        open: (WaitingIssue) -> Boolean,
        decided: (WaitingIssue) -> WaitingIssue,
    ): Result<WaitDecision> =
        waitingIssues(projectId).mapCatching { records ->
            val found = records.firstOrNull { it.issueId == issueId } ?: return@mapCatching WaitDecision.Missing
            if (!open(found)) return@mapCatching WaitDecision.Unchanged(found)
            val written = decided(found)
            startWaiting(written).getOrThrow()
            WaitDecision.Written(written)
        }

    public companion object {
        /** Keeps nothing: every write succeeds, every read is empty. */
        public val NONE: WaitingIssues =
            object : WaitingIssues {
                override suspend fun startWaiting(issue: WaitingIssue): Result<Unit> = Result.success(Unit)

                override suspend fun waitingIssues(projectId: ProjectId): Result<List<WaitingIssue>> = Result.success(emptyList())

                override suspend fun endWaiting(
                    projectId: ProjectId,
                    issueId: String,
                ): Result<Unit> = Result.success(Unit)
            }
    }
}

/**
 * The comment [id] a comment channel decides a wait with (op-11), and the wait it read it for, by its [since] and
 * [attemptId]: [WaitingIssues.approve], [WaitingIssues.answer] and [WaitingIssues.sendBack] write the decision only while
 * the store holds that wait, and read the comment in the same write.
 */
public data class ReadComment(
    public val id: String,
    public val since: Instant,
    public val attemptId: AttemptId?,
)

/**
 * What a decision written to a wait did (op-11), [WaitingIssues.approve], [WaitingIssues.answer] or
 * [WaitingIssues.sendBack]: so a caller tells its own write from one another process made since, never by comparing
 * instants.
 */
public sealed interface WaitDecision {
    /** The record the store holds after the call, null when the issue does not wait. */
    public val record: WaitingIssue?

    /** The decision was written: [wait] is the record now, the comment read included when one was given. */
    public data class Written(
        public val wait: WaitingIssue,
    ) : WaitDecision {
        override val record: WaitingIssue get() = wait
    }

    /** The wait could not take the decision, decided already or waiting for something else: [existing] is kept as it is. */
    public data class Unchanged(
        public val existing: WaitingIssue,
    ) : WaitDecision {
        override val record: WaitingIssue get() = existing
    }

    /** The issue does not wait: nothing was written. */
    public data object Missing : WaitDecision {
        override val record: WaitingIssue? get() = null
    }
}

/**
 * One waiting issue: what it waits for ([reason]), the [attemptId] and [runId] that started the wait, and
 * since when. [data] holds what the wait needs to go on after a restart, an opaque map the store keeps as it is:
 * the core reads and writes its keys in one place (bl-79). Once `loop approve` ran, an approval wait holds
 * [APPROVED_BY] and [APPROVED_AT] (m2-24), the two keys [WaitingIssues.approve] writes. Once `loop answer` ran, an ask
 * wait holds [ANSWER], [ANSWERED_BY] and [ANSWERED_AT] (m4-52), the keys [WaitingIssues.answer] writes. Once
 * `loop send-back` ran, an approval wait holds [SENT_BACK_REASON], [SENT_BACK_BY] and [SENT_BACK_AT] and no approval
 * (m4-32), what [WaitingIssues.sendBack] writes.
 */
public data class WaitingIssue(
    public val projectId: ProjectId,
    public val issueId: String,
    public val identifier: String,
    public val reason: WaitReason,
    public val attemptId: AttemptId?,
    public val runId: RunId?,
    public val since: Instant,
    public val data: Map<String, String> = emptyMap(),
) {
    init {
        require(projectId.value.isNotBlank()) { "Waiting issue needs a project id" }
        require(issueId.isNotBlank()) { "Waiting issue needs an issue id" }
    }

    /** True once a human approved this [WaitReason.Approval] wait (m2-24). */
    public val approved: Boolean get() = data[APPROVED_AT] != null

    /** True once `loop send-back` sent this [WaitReason.Approval] wait back (m4-32). */
    public val sentBack: Boolean get() = data[SENT_BACK_AT] != null

    /**
     * True when this record, as the store holds it now, is still the [WaitReason.Approval] wait [read] was (bl-250): the
     * same project, reason, `since` and attempt id, and the same decision, [APPROVED_AT] and [SENT_BACK_AT] unchanged. Other
     * data, such as a pull request URL Loop wrote, does not count.
     */
    public fun holdsApprovalAsRead(read: WaitingIssue): Boolean =
        reason == WaitReason.Approval &&
            read.reason == WaitReason.Approval &&
            projectId == read.projectId &&
            since == read.since &&
            attemptId == read.attemptId &&
            data[APPROVED_AT] == read.data[APPROVED_AT] &&
            data[SENT_BACK_AT] == read.data[SENT_BACK_AT]

    /**
     * True when this record, as the store holds it now, is still the unanswered [WaitReason.Ask] wait [read] was (op-01):
     * the same project, reason, `since` and attempt id, and no [ANSWERED_AT] on either.
     */
    public fun holdsAskAsRead(read: WaitingIssue): Boolean =
        reason == WaitReason.Ask &&
            read.reason == WaitReason.Ask &&
            projectId == read.projectId &&
            since == read.since &&
            attemptId == read.attemptId &&
            data[ANSWERED_AT] == null &&
            read.data[ANSWERED_AT] == null

    /**
     * True when this record is the wait [comment] was read for (op-11): the same `since` and attempt id, so a comment
     * read for one wait never decides a later wait of the same issue. True when [comment] is null, a decision of a
     * command.
     */
    public fun holdsWaitOf(comment: ReadComment?): Boolean = comment == null || (since == comment.since && attemptId == comment.attemptId)

    /**
     * This record with the comment [id] added to the comments the comment channel read for the wait,
     * [COMMENTS_READ], comma separated (op-11); as it is when [id] is null.
     */
    public fun withCommentRead(id: String?): WaitingIssue {
        if (id == null) return this
        val read =
            data[COMMENTS_READ]
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        if (id in read) return this
        return copy(data = data + (COMMENTS_READ to (read + id).joinToString(",")))
    }

    /**
     * True when `loop send-back` can send this wait back (m4-32, Loop-560): a [WaitReason.Approval] wait not sent back yet,
     * approved or not, or a [WaitReason.Merge] wait whose merge Loop has not called, [MERGE_CALLED].
     */
    public val canBeSentBack: Boolean
        get() =
            when (reason) {
                WaitReason.Approval -> !sentBack
                WaitReason.Merge -> data[MERGE_CALLED] != "true"
                else -> false
            }

    /**
     * True when this record, as the store holds it now, is a [WaitReason.Merge] wait of the same project, issue and attempt
     * as [replacement] (Loop-560): a merge wait sent back since is an approval wait, so it no longer is.
     */
    public fun holdsMergeOf(replacement: WaitingIssue): Boolean =
        reason == WaitReason.Merge &&
            projectId == replacement.projectId &&
            issueId == replacement.issueId &&
            attemptId == replacement.attemptId

    /**
     * This record sent back by [by] at [at] with [reason] (m4-32): its approval dropped, the send back keys added. A
     * [WaitReason.Merge] wait becomes a [WaitReason.Approval] wait (Loop-560), sent back like one: its other keys stay,
     * since a sent back wait is never delivered.
     */
    public fun sentBack(
        by: String,
        reason: String,
        at: Instant,
    ): WaitingIssue =
        copy(
            reason = if (this.reason == WaitReason.Merge) WaitReason.Approval else this.reason,
            data = data - APPROVED_BY - APPROVED_AT + sendBackData(by, reason, at),
        )

    public companion object {
        /** The data key of the ids of the comments the comment channel read for the wait, comma separated (op-01, op-11). */
        public const val COMMENTS_READ: String = "comments_read"

        /** The data key of who approved an approval wait. */
        public const val APPROVED_BY: String = "approved_by"

        /** The data key of when an approval wait was approved, an ISO instant. */
        public const val APPROVED_AT: String = "approved_at"

        /** The data key of the answer `loop answer` gave to an ask wait (m4-52). */
        public const val ANSWER: String = "answer"

        /** The data key of who answered an ask wait (m4-52). */
        public const val ANSWERED_BY: String = "answered_by"

        /** The data key of when an ask wait was answered, an ISO instant (m4-52). */
        public const val ANSWERED_AT: String = "answered_at"

        /** The data keys [WaitingIssues.answer] writes: [answer] given by [by] at [at]. */
        public fun answerData(
            by: String,
            answer: String,
            at: Instant,
        ): Map<String, String> = mapOf(ANSWER to answer, ANSWERED_BY to by, ANSWERED_AT to at.toString())

        /**
         * The data key a merge wait holds as `true` once Loop is about to call the merge of its pull request (bl-181): from
         * then on, `loop send-back` no longer takes it (Loop-560).
         */
        public const val MERGE_CALLED: String = "merge_called"

        /** The data key of the reason `loop send-back` gave for an approval wait (m4-32). */
        public const val SENT_BACK_REASON: String = "sent_back_reason"

        /** The data key of who sent an approval wait back (m4-32). */
        public const val SENT_BACK_BY: String = "sent_back_by"

        /** The data key of when an approval wait was sent back, an ISO instant (m4-32). */
        public const val SENT_BACK_AT: String = "sent_back_at"

        /** The data keys [WaitingIssues.sendBack] adds: [reason] given by [by] at [at]. */
        public fun sendBackData(
            by: String,
            reason: String,
            at: Instant,
        ): Map<String, String> = mapOf(SENT_BACK_REASON to reason, SENT_BACK_BY to by, SENT_BACK_AT to at.toString())
    }
}

/** What an issue waits for, as the wire string stored and shown by `loop status`. */
@JvmInline
public value class WaitReason(
    public val wire: String,
) {
    public companion object {
        /** The checks of a submitted result are running. */
        public val Verify: WaitReason = WaitReason("verify")

        /** A verified result waits for a human's `loop approve` before it is delivered (m2-24). */
        public val Approval: WaitReason = WaitReason("approval")

        /** An approved pull request waits for its merge check and its merge (m2-26). */
        public val Merge: WaitReason = WaitReason("merge")

        /** An agent asked a human a question with `ask` (m4-31): the issue waits for the answer or a human move. */
        public val Ask: WaitReason = WaitReason("ask")
    }
}

/**
 * Stores the acceptance command list of each issue, frozen at its first dispatch in Loop mode (m2-09), so a
 * later attempt or a restored wait runs the commands its criteria held then, never a list rewritten in the issue
 * between attempts. A list is kept as a digest and a count, never as text: a command can hold a secret. One
 * record per issue. Like [EventSink], implementations return a failed [Result] instead of throwing.
 */
public interface FrozenAcceptanceCommands {
    /** Writes [commands] when the issue has no record yet. Returns the record in the store and whether this call wrote it. */
    public suspend fun freeze(commands: FrozenCommands): Result<Freeze>

    /**
     * The record of the issue, null when it has none, written by nothing (m5-00): a verification outside an attempt reads
     * the list and never freezes one. A store that does not implement it fails, so such a verification runs no command.
     */
    public suspend fun frozen(
        projectId: ProjectId,
        issueId: String,
    ): Result<FrozenCommands?> = Result.failure(UnsupportedOperationException("this store cannot read a frozen list"))

    /** Records [digest] and [count] as the changed list of the issue, waiting for `loop resume`; nothing when it has no record. */
    public suspend fun markChanged(
        projectId: ProjectId,
        issueId: String,
        digest: String,
        count: Int,
    ): Result<Unit>

    /**
     * Forgets the changed list of the issue, keeping its frozen list: a later verification found the frozen list
     * again, so nothing is left for `loop resume` to accept. Nothing when it has no record.
     */
    public suspend fun clearChanged(
        projectId: ProjectId,
        issueId: String,
    ): Result<Unit>

    /**
     * Makes the changed list of the issue its frozen list (`loop resume`), only when its digest is [digest], the
     * list the issue holds as the human resumes it. Returns the new record, null when no change waited or the
     * changed list is another one.
     */
    public suspend fun acceptChanged(
        projectId: ProjectId,
        issueId: String,
        digest: String,
    ): Result<FrozenCommands?>

    public companion object {
        /**
         * Keeps nothing: every freeze writes, so a list always matches itself; nothing is ever changed, and a read finds
         * no list.
         */
        public val NONE: FrozenAcceptanceCommands =
            object : FrozenAcceptanceCommands {
                override suspend fun freeze(commands: FrozenCommands): Result<Freeze> = Result.success(Freeze(commands, written = true))

                override suspend fun frozen(
                    projectId: ProjectId,
                    issueId: String,
                ): Result<FrozenCommands?> = Result.success(null)

                override suspend fun markChanged(
                    projectId: ProjectId,
                    issueId: String,
                    digest: String,
                    count: Int,
                ): Result<Unit> = Result.success(Unit)

                override suspend fun clearChanged(
                    projectId: ProjectId,
                    issueId: String,
                ): Result<Unit> = Result.success(Unit)

                override suspend fun acceptChanged(
                    projectId: ProjectId,
                    issueId: String,
                    digest: String,
                ): Result<FrozenCommands?> = Result.success(null)
            }
    }
}

/**
 * The frozen acceptance command list of one issue: the [digest] of its commands and their [count], since
 * [frozenAt]. [changedDigest] and [changedCount] are the list a later verification found instead, null until
 * one differs; `loop resume` makes them the frozen list.
 */
public data class FrozenCommands(
    public val projectId: ProjectId,
    public val issueId: String,
    public val identifier: String,
    public val digest: String,
    public val count: Int,
    public val frozenAt: Instant,
    public val changedDigest: String? = null,
    public val changedCount: Int? = null,
) {
    init {
        require(projectId.value.isNotBlank()) { "Frozen commands need a project id" }
        require(issueId.isNotBlank()) { "Frozen commands need an issue id" }
        require((changedDigest == null) == (changedCount == null)) { "A changed list needs both its digest and its count" }
    }
}

/** What [FrozenAcceptanceCommands.freeze] found: the record in the store, and whether the call wrote it. */
public data class Freeze(
    public val stored: FrozenCommands,
    public val written: Boolean,
)
