package loop.core.channel

import loop.api.CommentThread
import loop.api.LoopMarker
import loop.api.PostedComment
import loop.api.ReadComment
import loop.api.ThreadComment
import loop.core.delivery.EvidenceSummary
import loop.core.events.CommentAnchorFailed
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.EventDefinition
import loop.core.events.Tracker
import loop.core.waiting.Approvals
import loop.core.waiting.DiffScale
import loop.core.waiting.SendBacks
import loop.core.waiting.Wait
import loop.core.waiting.Waits
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

/**
 * op-03, the comment channel for a verified result: an approver approves or sends back an unapproved
 * `Waiting(approval)` with a comment on its GitHub issue, or, when the wait holds a pull request, in that pull request's
 * conversation. The rules of op-01 ([CommentAnswers]) hold:
 *
 * - A comment counts only when its first word is `loop:`, any case, when GitHub created it after the wait's anchor,
 *   compared on GitHub's ids or `created_at` ([CommentAnswers.after]), never a commit date, and when Loop did not post it.
 *   A wait with no anchor reads nothing: [anchor] posts it on each tick and records a failure once.
 * - Each approval wait has its own anchor: the evidence summary at its start, a new one each time it falls back
 *   unapproved, which says why ([Wait.Approval.anchorReason]). So a comment written for an earlier result, or during the
 *   merge wait, never approves a later one.
 * - A comment is read once, by id; one already edited is refused; a stranger's is recorded, never replied to.
 *
 * The comment, its prefix dropped, is read by [read]er, a small model with no tool ([CommentReader]). A reader that
 * fails leaves the comment neither read nor ignored: this tick stops there, and the next one asks again. `approve` goes
 * through [Approvals.give] and `send_back` through [SendBacks.give], the cores of `loop approve` and `loop send-back`,
 * the comment being the reason; the first comment they take ends the wait, and it is read in the same store write as
 * the decision (op-11), so a write that fails leaves it unread. `none` is a remark: Loop records it as `comment_ignored`
 * with `remark`, so no other reader takes it once the wait ends (op-11), replies so and reads on. What else a comment
 * changed is written to the wait through [Waits.replaceApproval] before anything is recorded or posted, so a restart
 * never records or replies twice, and a `loop approve` or `loop send-back` committed since wins. A stranger's
 * `comment_ignored` records stop at [CommentAnswers.MAX_IGNORED]; an approver's are always written (op-11).
 */
class CommentApprovals(
    private val waits: Waits,
    private val clock: Clock,
    /** Records an event of the wait, under the attempt that asked for approval; a failure is a store that did not record it. */
    private val record: suspend (Wait.Approval, EventDefinition, Map<String, String>) -> Result<Unit>,
    /** Posts a comment on the wait's issue through the tracker adapter, which adds Loop's marker. */
    private val post: suspend (Wait.Approval, String) -> Result<PostedComment?>,
    /** Redacts a text before it is posted or recorded. */
    private val redact: (String) -> String,
    /**
     * Reads one comment, its prefix dropped, as a decision; a failure is tried again on the next tick. The wait is an
     * approval wait, or a merge wait whose merge Loop has not called (Loop-560).
     */
    private val read: suspend (Wait, ThreadComment, String) -> Result<ApprovalReading.Decision>,
    /** The state an approved wait ends in, for `approval_given`. */
    private val to: (Wait.Approval) -> String,
    /** Logs one warning of the wait, such as a thread that cannot be read. */
    private val warn: (Wait, String) -> Unit = { _, _ -> },
    /** `channel.approvers`, mentioned in the anchor so GitHub notifies them (op-07); null for the token's owner. */
    private val approvers: List<String>? = null,
    /** The replies whose post failed, posted again on the next ticks (op-11), held for the run by the caller. */
    private val replies: UnsentReplies = UnsentReplies(),
    /** The anchors posted and not recorded (op-12), recorded again on the next ticks, held for the run by the caller. */
    private val unrecorded: UnrecordedAnchors = UnrecordedAnchors(),
    /**
     * Loop-560: the comments [readMerge] read on merge waits and took as no send back, by issue and comment id, held for
     * the run by the caller, so the reader reads each of them once per run with nothing written to the merge wait.
     */
    private val seenOnMerge: MutableSet<ReaderJobs.Key> = mutableSetOf(),
) {
    /**
     * Posts the anchor of [wait], which has none (op-03): [anchorText], why it waits again when it fell back, else the
     * evidence the wait holds (op-12), the commit and how to answer, its marker holding the wait's key (op-12). The wait
     * anchored on it once posted. A failed post is recorded as `comment_anchor_failed` the first time only, and the next
     * tick tries again. Null when the store changed since the read, which wins.
     *
     * op-12: an anchor posted before and not recorded is recorded, never posted twice: the one this process keeps in
     * [unrecorded], else the one with the wait's key found on [thread] ([AnchorAdoption]), after a restart. A [thread] that
     * cannot be read posts nothing, warned and recorded once as a failed post is, and the next tick tries again.
     */
    suspend fun anchor(
        wait: Wait.Approval,
        thread: CommentThread? = null,
    ): Wait.Approval? {
        val key = wait.anchorKey
        val earlier =
            unrecorded.get(wait.issueId, key) ?: thread?.let { found ->
                guarded { AnchorAdoption.find(found, key) }.getOrElse {
                    val reason = "cannot look for the anchor of the wait on the issue, Loop tries again: ${describe(it)}"
                    if (!wait.anchorFailed) warn(wait, reason)
                    return failOnce(wait, reason)
                }
            }
        if (earlier != null) return recordAnchor(wait, earlier)
        val text = AnchorAdoption.text(redact(anchorText(wait, approvers)).trim(), key)
        val posted = guarded { post(wait, text) }
        val comment = posted.getOrNull()
        if (comment != null) return recordAnchor(wait, comment)
        return failOnce(wait, posted.exceptionOrNull()?.let(::describe) ?: "the tracker gave no id for the comment")
    }

    /**
     * Records `comment_anchor_failed` for [reason] the first time only (op-03, op-12): [wait] marked so, null when the
     * store changed since the read. [wait] as it is when the failure was recorded before.
     */
    private suspend fun failOnce(
        wait: Wait.Approval,
        reason: String,
    ): Wait.Approval? {
        if (wait.anchorFailed) return wait
        val failed = wait.anchorFailure()
        if (!replace(wait, failed)) return null
        record(failed, CommentAnchorFailed, mapOf(Tracker.REASON to redact(reason).take(REASON_MAX)))
        return failed
    }

    /**
     * Anchors [wait] on [comment] in the store (op-12). A store that fails keeps [comment] in [unrecorded], so the next
     * tick records it again; a store that changed since the read wins, and the anchor is forgotten. The wait after, null
     * when it was not written.
     */
    private suspend fun recordAnchor(
        wait: Wait.Approval,
        comment: PostedComment,
    ): Wait.Approval? {
        val anchored = wait.anchored(comment)
        val written =
            waits.replaceApproval(wait, anchored).getOrElse {
                unrecorded.keep(wait.issueId, wait.anchorKey, comment)
                warn(wait, "cannot write the anchor of the wait to the store, Loop records it again: ${describe(it)}")
                return null
            }
        unrecorded.drop(wait.issueId, wait.anchorKey)
        return anchored.takeIf { written }
    }

    /**
     * Reads the comments of the [issue] thread, and of the [pullRequest] conversation when the wait holds one, for the
     * anchored, unapproved wait [wait], oldest first by GitHub's ids, see the class, each read since a minute before the
     * anchor (op-16). A pull request on another origin than the issue, another GitHub Enterprise instance, numbers its
     * comments apart: each of its ids gets `@<host>`, so the same number on both is two comments, and the comments of
     * both are ordered, and the pull request's compared with the anchor, by GitHub's `created_at`. [approvers] are
     * `channel.approvers`, null for the token's owner alone; [state] is the issue's state as this tick read it, for the refusals of
     * `loop approve`. An approver's comment is [claimed] first, true for one of the issue, false for one of the pull
     * request (op-04, op-11), see [RequestClaim]: the reply to an open mid run request is skipped and left to its
     * channel, and one that names any other request of the issue, or any request from the pull request, is read as
     * nothing and replied to once, never shown to the reader, so a reply written for a request never approves the result
     * or sends it back. The wait as it is now; null when the store changed since the read, or when a thread or the
     * token's owner cannot be read, logged through [warn].
     */
    suspend fun read(
        wait: Wait.Approval,
        issue: CommentThread,
        pullRequest: CommentThread?,
        approvers: List<String>?,
        state: String?,
        claimed: suspend (ThreadComment, Boolean) -> RequestClaim = { _, _ -> RequestClaim.None },
    ): Wait.Approval? {
        val anchor = wait.anchor ?: return wait
        if (wait.approved || wait.sentBack) return wait
        val allowed =
            approvers ?: listOf(
                guarded { issue.tokenOwner() }.getOrElse {
                    warn(wait, "cannot read the tracker token's owner, the default approver: ${describe(it)}")
                    return null
                },
            )
        val (comments, issueIds) = gather(wait, anchor, issue, pullRequest) ?: return null
        var current = wait
        for (comment in comments) {
            if (!counts(comment, anchor, current)) continue
            val text = CommentAnswers.addressed(comment.text) ?: continue
            if (!CommentAnswers.isApprover(comment.author, allowed)) {
                // A stranger gets no reply, and past the cap not even a record: a public thread can be flooded.
                if (current.commentsIgnored >= CommentAnswers.MAX_IGNORED) continue
                current = ignore(current, comment, CommentIgnored.NOT_APPROVER, reply = null, stranger = true) ?: return null
                continue
            }
            // op-11: after the approver check, so a stranger's comment costs no read of the requests.
            when (val claim = claimed(comment, comment.id in issueIds)) {
                RequestClaim.None -> Unit
                RequestClaim.Skip -> continue
                is RequestClaim.Closed -> {
                    val reason =
                        CommentAnswers.requestReason(
                            claim,
                            "approves the result or sends it back",
                            alone = "write `$PREFIX approve` alone to approve the result",
                        )
                    val reply = refusedReply(comment, reason)
                    current = ignore(current, comment, CommentIgnored.NOT_WAITING, reply) ?: return null
                    continue
                }
            }
            if (comment.edited) {
                val reply = refusedReply(comment, "it was edited before Loop read it")
                current = ignore(current, comment, CommentIgnored.EDITED, reply) ?: return null
                continue
            }
            val decision =
                guarded { read(current, comment, text) }.getOrElse {
                    // Neither read nor ignored: the next tick asks again, and no later comment is read before it. Loop-469:
                    // a reader that runs in the background, backs off or holds says so once.
                    when {
                        it !is ReaderJobs.Pending ->
                            warn(current, "cannot read comment ${comment.id} with the comment reader, Loop tries again: ${describe(it)}")
                        !it.quiet -> warn(current, it.message.orEmpty())
                    }
                    return current
                }
            when (decision) {
                ApprovalReading.Decision.None -> current = remark(current, comment) ?: return null
                ApprovalReading.Decision.Approve -> return approve(current, comment, state)
                ApprovalReading.Decision.SendBack -> {
                    val after = sendBack(current, comment, text) ?: return null
                    if (after.sentBack) return after
                    current = after
                }
            }
        }
        return current
    }

    /**
     * Loop-560: reads the comments of the merge wait [wait] whose merge Loop has not called, after the anchor of the
     * approval wait it came from, for a send back only, as [read] reads an approval wait: the same threads, approvers,
     * claims of the mid run requests and reader. The first send back it takes goes through [SendBacks.give], the core of
     * `loop send-back`, the comment read in the same store write (op-11): the wait becomes a sent back approval wait, so
     * its merge work stops before the merge call, and Loop replies. Nothing else is written to the merge wait, which its
     * merge work owns: a comment the reader takes as no send back, a stranger's, an edited one or one a closed request
     * claims is kept in [seenOnMerge], so the reader reads it once per run, and gets no reply. The wait as it is now; null
     * when a thread or the token's owner cannot be read, logged through [warn], or when the store refused the send back.
     */
    suspend fun readMerge(
        wait: Wait.Merge,
        issue: CommentThread,
        pullRequest: CommentThread?,
        approvers: List<String>?,
        claimed: suspend (ThreadComment, Boolean) -> RequestClaim = { _, _ -> RequestClaim.None },
    ): Wait? {
        val anchor = wait.anchor ?: return wait
        if (wait.mergeCalled) return wait
        val allowed =
            approvers ?: listOf(
                guarded { issue.tokenOwner() }.getOrElse {
                    warn(wait, "cannot read the tracker token's owner, the default approver: ${describe(it)}")
                    return null
                },
            )
        val (comments, issueIds) = gather(wait, anchor, issue, pullRequest) ?: return null
        for (comment in comments) {
            val key = ReaderJobs.Key(wait.issueId, comment.id)
            if (key in seenOnMerge || !counts(comment, anchor, wait)) continue
            val text = CommentAnswers.addressed(comment.text) ?: continue
            if (!CommentAnswers.isApprover(comment.author, allowed) || comment.edited) {
                seenOnMerge += key
                continue
            }
            when (claimed(comment, comment.id in issueIds)) {
                RequestClaim.None -> Unit
                RequestClaim.Skip -> continue
                is RequestClaim.Closed -> {
                    seenOnMerge += key
                    continue
                }
            }
            val decision =
                guarded { read(wait, comment, text) }.getOrElse {
                    when {
                        it !is ReaderJobs.Pending ->
                            warn(wait, "cannot read comment ${comment.id} with the comment reader, Loop tries again: ${describe(it)}")
                        !it.quiet -> warn(wait, it.message.orEmpty())
                    }
                    return wait
                }
            if (decision != ApprovalReading.Decision.SendBack) {
                seenOnMerge += key
                continue
            }
            val given =
                SendBacks
                    .give(
                        waits,
                        wait.issueId,
                        comment.author,
                        redact(text),
                        clock.now(),
                        via(comment),
                        comment = ReadComment(comment.id, wait.since, wait.attemptId),
                        record = { w, definition, data -> record(w, definition, data) },
                    ).getOrElse {
                        warn(wait, "cannot write the send back of comment ${comment.id} to the store: ${describe(it)}")
                        return null
                    }
            when (given) {
                is SendBacks.Given.Sent -> {
                    reply(given.wait, sentBackReply(comment))
                    return given.wait
                }
                is SendBacks.Given.Refused -> {
                    seenOnMerge += key
                    warn(wait, "Loop did not take comment ${comment.id} by ${comment.author} as a send back: ${given.refusal.message}")
                    if (given.lost) return null
                }
            }
        }
        return wait
    }

    /**
     * The comments of the [issue] thread, and of the [pullRequest] conversation when there is one, for [wait], oldest
     * first, each read since a minute before [anchor] (op-16), with the ids of the issue's; null when a thread cannot be
     * read, logged through [warn]. See [read] for the order.
     */
    private suspend fun gather(
        wait: Wait,
        anchor: PostedComment,
        issue: CommentThread,
        pullRequest: CommentThread?,
    ): Pair<List<ThreadComment>, Set<String>>? {
        val since = CommentAnswers.since(anchor)
        val onIssue =
            guarded { issue.comments(since) }.getOrElse {
                warn(wait, "cannot read the issue comments: ${describe(it)}")
                return null
            }
        // op-16: a pull request on another origin than the issue numbers its comments apart, so each of its ids names its
        // host, and the comments of both are ordered and compared with the anchor by GitHub's created_at alone.
        val apart = pullRequest?.origin?.takeIf { issue.origin != null && it != issue.origin }
        val onPullRequest =
            pullRequest
                ?.let { thread ->
                    guarded { thread.comments(since) }.getOrElse {
                        warn(wait, "cannot read the pull request conversation: ${describe(it)}")
                        return null
                    }
                }.orEmpty()
                .map { comment -> apart?.let { comment.copy(id = "${comment.id}@$it") } ?: comment }
        val issueIds = onIssue.mapTo(mutableSetOf()) { it.id }
        val order =
            if (apart != null) {
                compareBy<ThreadComment>({ it.createdAt }, { it.id !in issueIds }, { it.id.substringBefore('@').toLongOrNull() })
            } else {
                compareBy<ThreadComment>({ it.id.toLongOrNull() ?: Long.MAX_VALUE }, { it.createdAt })
            }
        return (onIssue + onPullRequest).distinctBy { it.id }.sortedWith(order) to issueIds
    }

    /** The reply to [comment], which sent the result back (op-03, Loop-560). */
    private fun sentBackReply(comment: ThreadComment): String =
        "Loop sent the result back with comment ${comment.id} by ${comment.author} as the reason, " +
            "and dispatches the issue again with it."

    /**
     * Marks [comment] read in [wait] as a remark, records it as `comment_ignored` with `remark`, so the channel of the
     * mid run requests never reads it after the wait ends (op-11), and replies so. The wait after, null when the store
     * changed.
     */
    private suspend fun remark(
        wait: Wait.Approval,
        comment: ThreadComment,
    ): Wait.Approval? =
        ignore(
            wait,
            comment,
            CommentIgnored.REMARK,
            "Loop read comment ${comment.id} by ${comment.author} as a remark and did nothing: the result still waits for approval. " +
                "To approve it or send it back, write a new comment that starts with $PREFIX.",
        )

    /**
     * Approves [wait] for [comment] through the core of `loop approve`, the issue in [state], the comment read in the same
     * store write (op-11): a write that fails leaves the comment unread, read again on the next tick. A refusal before
     * the write, such as a human move, reads the comment and replies. Null once the wait was not approved: the loop
     * stops.
     */
    private suspend fun approve(
        wait: Wait.Approval,
        comment: ThreadComment,
        state: String?,
    ): Wait.Approval? {
        val given =
            Approvals
                .give(
                    waits,
                    wait,
                    comment.author,
                    clock.now(),
                    state,
                    to,
                    via(comment),
                    comment = ReadComment(comment.id, wait.since, wait.attemptId),
                    record = { w, definition, data -> record(w, definition, data) },
                ).getOrElse {
                    warn(wait, "cannot write the approval of comment ${comment.id} to the store: ${describe(it)}")
                    return null
                }
        return when (given) {
            is Approvals.Given.Approved -> {
                val commit =
                    given.wait.commit
                        ?.let { " of the commit $it" }
                        .orEmpty()
                reply(
                    given.wait,
                    "Loop took comment ${comment.id} by ${comment.author} as the approval of the result$commit and delivers it on its next tick.",
                )
                given.wait
            }
            is Approvals.Given.Refused ->
                refused(wait, comment, reasonOf(given.refusal.kind), CommentAnswers.clause("the result", given.refusal.reason), given.lost)
        }
    }

    /**
     * Sends [wait] back for [comment] through the core of `loop send-back`, [reason] the comment without its prefix, the
     * comment read in the same store write (op-11). An empty or too long reason reads the comment, replies, and the loop
     * goes on; null once the store refused the send back, and the loop stops.
     */
    private suspend fun sendBack(
        wait: Wait.Approval,
        comment: ThreadComment,
        reason: String,
    ): Wait.Approval? {
        val given =
            SendBacks
                .give(
                    waits,
                    wait.issueId,
                    comment.author,
                    redact(reason),
                    clock.now(),
                    via(comment),
                    comment = ReadComment(comment.id, wait.since, wait.attemptId),
                    record = { w, definition, data -> record(w, definition, data) },
                ).getOrElse {
                    warn(wait, "cannot write the send back of comment ${comment.id} to the store: ${describe(it)}")
                    return null
                }
        return when (given) {
            is SendBacks.Given.Sent -> {
                reply(given.wait, sentBackReply(comment))
                given.wait
            }
            is SendBacks.Given.Refused -> {
                val kind =
                    when (given.refusal.kind) {
                        SendBacks.Kind.Empty -> CommentIgnored.EMPTY
                        SendBacks.Kind.TooLong -> CommentIgnored.TOO_LONG
                        else -> CommentIgnored.NOT_WAITING
                    }
                val said =
                    when (given.refusal.kind) {
                        SendBacks.Kind.Empty, SendBacks.Kind.TooLong -> given.refusal.message
                        else -> CommentAnswers.clause("the result", given.refusal.message)
                    }
                if (!given.lost) return ignore(wait, comment, kind, refusedReply(comment, said))
                refused(wait, comment, kind, said, lost = true)
            }
        }
    }

    /**
     * The core function refused [comment] for [reason], a whole clause such as `the result is already approved`
     * ([kind]): recorded and replied to, nothing else. When the store refused the write, [lost], another decision won
     * since the read, so the comment is not read in the wait, which reads no more comments; else it is read first. Null:
     * the wait cannot be approved now, so the loop stops.
     */
    private suspend fun refused(
        wait: Wait.Approval,
        comment: ThreadComment,
        kind: String,
        reason: String,
        lost: Boolean,
    ): Wait.Approval? {
        if (!lost) {
            ignore(wait, comment, kind, refusedReply(comment, reason))
            return null
        }
        recordIgnored(wait, comment, kind)
        reply(wait, refusedReply(comment, reason))
        return null
    }

    /** Records [comment] as `comment_ignored` of [wait] for [reason]; a record the store refused is logged (op-11). */
    private suspend fun recordIgnored(
        wait: Wait.Approval,
        comment: ThreadComment,
        reason: String,
    ) {
        guarded { record(wait, CommentIgnored, ignoredData(comment, reason)) }.onFailure {
            warn(wait, "cannot record comment ${comment.id} as ignored: ${describe(it)}")
        }
    }

    /**
     * Marks [comment] read in [wait], then records it as `comment_ignored` with [reason], a stranger's only while the wait
     * is under the cap (op-11: an approver's is always recorded), then posts [reply] when there is one. The wait after,
     * null when the store changed since the read.
     */
    private suspend fun ignore(
        wait: Wait.Approval,
        comment: ThreadComment,
        reason: String,
        reply: String?,
        stranger: Boolean = false,
    ): Wait.Approval? {
        val recorded = !stranger || wait.commentsIgnored < CommentAnswers.MAX_IGNORED
        val read = wait.read(comment.id, ignored = stranger && recorded)
        if (!replace(wait, read)) return null
        if (recorded) recordIgnored(read, comment, reason)
        if (reply == null) return read
        return reply(read, reply)
    }

    /**
     * Posts [text] on the wait's issue and keeps its id in the wait. The wait after: [wait] as it is when the post failed,
     * logged and posted again on the next ticks through [replies], and the loop goes on (op-11); null when the store
     * changed since the read, so the loop stops.
     */
    private suspend fun reply(
        wait: Wait.Approval,
        text: String,
    ): Wait.Approval? {
        val posted =
            replies.send(redact(text), { post(wait, it) }) { warn(wait, it) }.getOrElse { return wait }
        // A decided wait is read no more, so its reply id need not be kept; the marker covers it anyway.
        if (posted == null || wait.approved || wait.sentBack) return wait
        val owned = wait.own(posted.id)
        return owned.takeIf { replace(wait, it) }
    }

    /** True when [comment] is one this wait may read: not Loop's, after the anchor, and not read yet. */
    private fun counts(
        comment: ThreadComment,
        anchor: PostedComment,
        wait: Wait,
    ): Boolean =
        !comment.byLoop &&
            !LoopMarker.carries(comment.text) &&
            comment.id !in wait.ownComments &&
            CommentAnswers.after(comment, anchor) &&
            comment.id !in wait.commentsRead

    private suspend fun replace(
        read: Wait.Approval,
        replacement: Wait.Approval,
    ): Boolean =
        waits.replaceApproval(read, replacement).getOrElse {
            warn(read, "cannot write the comment channel's state of the wait to the store: ${describe(it)}")
            false
        }

    private fun via(comment: ThreadComment): Map<String, String> =
        mapOf(Comments.VIA to Comments.VIA_COMMENT, Comments.COMMENT_ID to comment.id)

    private fun ignoredData(
        comment: ThreadComment,
        reason: String,
    ): Map<String, String> = mapOf(Comments.COMMENT_ID to comment.id, Tracker.BY to comment.author, Tracker.REASON to reason)

    private fun refusedReply(
        comment: ThreadComment,
        reason: String,
    ): String =
        "Loop did not act on comment ${comment.id} by ${comment.author}: $reason. Nothing changed. " +
            "To approve the result or send it back, write a new comment that starts with $PREFIX"

    private fun reasonOf(kind: Approvals.Refusal.Kind): String =
        when (kind) {
            Approvals.Refusal.Kind.MOVED -> CommentIgnored.MOVED
            Approvals.Refusal.Kind.SENT_BACK,
            Approvals.Refusal.Kind.APPROVED,
            Approvals.Refusal.Kind.NOT_WAITING,
            -> CommentIgnored.NOT_WAITING
        }

    private suspend fun <T> guarded(call: suspend () -> Result<T>): Result<T> =
        try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    private fun describe(error: Throwable): String = error.message ?: error::class.simpleName ?: "unknown error"

    companion object {
        private const val PREFIX = CommentAnswers.PREFIX
        private const val REASON_MAX = 500

        /** How to approve or send back a result with a comment (op-03), the last lines of every approval anchor. */
        const val HOW_TO_ANSWER: String =
            "To approve it, comment on this issue with a comment that starts with loop:, for example loop: looks good, merge it. " +
                "To send it back, say what to change, for example loop: rename the button first. " +
                "Only the comments of the approvers written after this one count, and Loop replies when it reads one."

        /** [HOW_TO_ANSWER] for a wait that holds a pull request, whose conversation counts too. */
        const val HOW_TO_ANSWER_WITH_PULL_REQUEST: String =
            "To approve it, comment on this issue or on its pull request with a comment that starts with loop:, for example " +
                "loop: looks good, merge it. To send it back, say what to change, for example loop: rename the button first. " +
                "Only the comments of the approvers written after this one count, and Loop replies when it reads one."

        /**
         * The [facts] of the result when there are any (op-17), the commit line and how to answer, which an evidence
         * summary that anchors a wait ends with, then the line that mentions [approvers] when they are written (op-07).
         */
        fun answerLines(
            commit: String?,
            pullRequest: Boolean,
            approvers: List<String>? = null,
            facts: String? = null,
        ): String {
            val how = if (pullRequest) HOW_TO_ANSWER_WITH_PULL_REQUEST else HOW_TO_ANSWER
            val lines = listOfNotNull(facts, commit?.let { "This approval is for the commit $it." }, how).joinToString("\n\n")
            return ApproverMentions.appended(lines, approvers)
        }

        /**
         * What an operator approving from a phone sees of the result at once (op-17): the [pullRequest] link when the
         * wait holds one, and the [diff] scale Loop counted with git. Null when there is neither. Not redacted here.
         */
        fun facts(
            pullRequest: String?,
            diff: DiffScale?,
        ): String? =
            listOfNotNull(
                pullRequest?.trim()?.takeIf { it.isNotEmpty() }?.let { "Pull request: $it" },
                diff?.let { "Diff: ${it.sentence()}" },
            ).joinToString("\n").ifEmpty { null }

        /**
         * The anchor Loop posts for [wait] on a tick (op-03): the comment of its fall back when that one could not be
         * posted (op-12), else why it waits again when it fell back, else that it waits
         * with the evidence the wait holds, its fingerprint, the checks that passed and the judgment calls left to a human
         * (op-12), since this anchor stands for an evidence summary that could not be posted, then [answerLines] with the
         * [facts] of the wait (op-17). Not redacted here.
         */
        fun anchorText(
            wait: Wait.Approval,
            approvers: List<String>? = null,
        ): String {
            val to =
                wait.to
                    ?.takeIf { it.isNotBlank() }
                    ?.let { " to move to $it" }
                    .orEmpty()
            val head =
                wait.anchorText?.takeIf { it.isNotBlank() } ?: wait.anchorReason?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    "The result of ${wait.identifier} waits for approval again$to, its earlier approval is void: $it."
                } ?: ("A verified result of ${wait.identifier} waits for approval$to." + evidence(wait))
            return "$head\n\n${answerLines(wait.commit, wait.pullRequest != null, approvers, facts(wait.pullRequest, wait.diff))}"
        }

        /**
         * The comment that says why [wait] waits again after a fall back, [text] such as the reason a merge was refused,
         * ending with [answerLines], so it is the anchor of the wait (op-12): posted before the wait is saved and the human
         * told, so a reply written as soon as the notice comes is read. Not redacted here.
         */
        fun fallbackText(
            text: String,
            wait: Wait.Approval,
            approvers: List<String>? = null,
        ): String = "${text.trim()}\n\n${answerLines(wait.commit, wait.pullRequest != null, approvers)}"

        /** The evidence lines of [wait] (op-12), each after a blank line, empty when it holds no check. */
        private fun evidence(wait: Wait.Approval): String {
            val checks = wait.checks
            if (checks.isEmpty()) return ""
            return buildString {
                append("\n\n")
                wait.fingerprint?.let { appendLine("Fingerprint: $it") }
                appendLine("Checks:")
                checks.forEach { appendLine(it) }
                append(EvidenceSummary.judgmentCalls(wait.unproved).joinToString("\n"))
            }
        }
    }
}
