package loop.core.channel

import loop.api.CommentThread
import loop.api.LoopMarker
import loop.api.PostedComment
import loop.api.ReadComment
import loop.api.ThreadComment
import loop.core.events.CommentAnchorFailed
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.EventDefinition
import loop.core.events.Tracker
import loop.core.waiting.Answers
import loop.core.waiting.Asks
import loop.core.waiting.EARLIER_WAIT
import loop.core.waiting.Wait
import loop.core.waiting.Waits
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * op-01, the comment channel for a question: an approver answers a `Waiting(ask)` with a comment on its GitHub issue.
 *
 * - A comment counts only when its first word is `loop:`, any case ([addressed]); any other is conversation.
 * - It counts for the wait only when GitHub created it after the wait's anchor, the comment Loop posted for the question,
 *   compared on GitHub's ids, or GitHub's `created_at` when an id is not a number ([after]), never on the host's clock.
 *   A wait with no anchor reads nothing: [anchor] posts it again on each tick and records a failure once.
 * - Loop never reads its own comments: one this process posted ([ThreadComment.byLoop]), one whose id the wait holds
 *   (its anchor and its replies), and one that carries [LoopMarker].
 * - A comment is read once, by id, as GitHub returns it then; one already edited is refused.
 * - The first approver comment that [Answers.give], the core of `loop answer`, takes is the answer, without its prefix.
 *   One it refuses ends nothing and the next one is read.
 * - Loop replies once to each approver comment it reads, never to someone outside `approvers`. Each refused comment is
 *   recorded once as `comment_ignored`, a stranger's at most [MAX_IGNORED] per wait, an approver's always (op-11);
 *   skipped comments are not recorded.
 *
 * What a comment changed is written to the wait through [Waits.replaceAsk] before anything is recorded or posted, so a
 * restart or a later tick never records or replies twice, and a `loop answer` committed since always wins. The comment
 * that answers is read in the same store write as the answer (op-11), so a write that fails leaves it unread.
 */
class CommentAnswers(
    private val waits: Waits,
    private val clock: Clock,
    /** Records an event of the wait, under the attempt that asked. */
    private val record: suspend (Wait.Ask, EventDefinition, Map<String, String>) -> Result<Unit>,
    /** Posts a comment on the wait's issue through the tracker adapter, which adds Loop's marker. */
    private val post: suspend (Wait.Ask, String) -> Result<PostedComment?>,
    /** Redacts a text before it is posted or recorded. */
    private val redact: (String) -> String,
    /** Logs one warning of the wait, such as a thread that cannot be read. */
    private val warn: (Wait.Ask, String) -> Unit = { _, _ -> },
    /** `channel.approvers`, mentioned in the anchor so GitHub notifies them (op-07); null for the token's owner. */
    private val approvers: List<String>? = null,
    /** The replies whose post failed, posted again on the next ticks (op-11), held for the run by the caller. */
    private val replies: UnsentReplies = UnsentReplies(),
    /** The anchors posted and not recorded (op-12), recorded again on the next ticks, held for the run by the caller. */
    private val unrecorded: UnrecordedAnchors = UnrecordedAnchors(),
) {
    /**
     * Posts the anchor of [wait], which has none (op-01): the question as Loop posted it with how to answer, its marker
     * holding the wait's key (op-12). The wait anchored on it once posted. A failed post is recorded as
     * `comment_anchor_failed` the first time only; the wait, marked so, is tried again on the next tick. Null when the
     * store changed since the read, which wins.
     *
     * op-12: an anchor posted before and not recorded is recorded, never posted twice: the one this process keeps in
     * [unrecorded], else the one with the wait's key found on [thread] ([AnchorAdoption]), after a restart. A [thread] that
     * cannot be read posts nothing, warned and recorded once as a failed post is, and the next tick tries again.
     */
    suspend fun anchor(
        wait: Wait.Ask,
        thread: CommentThread? = null,
    ): Wait.Ask? {
        val key = wait.anchorKey
        val earlier =
            unrecorded.get(wait.issueId, key) ?: thread?.let { found ->
                guarded { AnchorAdoption.find(found, key) }.getOrElse {
                    val reason = "cannot look for the anchor of the question on the issue, Loop tries again: ${describe(it)}"
                    if (!wait.anchorFailed) warn(wait, reason)
                    return failOnce(wait, reason)
                }
            }
        if (earlier != null) return recordAnchor(wait, earlier)
        val text = AnchorAdoption.text(redact(Asks.anchorText(wait.question, approvers)).trim(), key)
        val posted = guarded { post(wait, text) }
        val comment = posted.getOrNull()
        if (comment != null) return recordAnchor(wait, comment)
        return failOnce(wait, posted.exceptionOrNull()?.let(::describe) ?: "the tracker gave no id for the comment")
    }

    /**
     * Records `comment_anchor_failed` for [reason] the first time only (op-01, op-12): [wait] marked so, null when the
     * store changed since the read. [wait] as it is when the failure was recorded before.
     */
    private suspend fun failOnce(
        wait: Wait.Ask,
        reason: String,
    ): Wait.Ask? {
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
        wait: Wait.Ask,
        comment: PostedComment,
    ): Wait.Ask? {
        val anchored = wait.anchored(comment)
        val written =
            waits.replaceAsk(wait, anchored).getOrElse {
                unrecorded.keep(wait.issueId, wait.anchorKey, comment)
                warn(wait, "cannot write the anchor of the question to the store, Loop records it again: ${describe(it)}")
                return null
            }
        unrecorded.drop(wait.issueId, wait.anchorKey)
        return anchored.takeIf { written }
    }

    /**
     * Reads the comments of [thread] for the anchored ask wait [wait] (op-01), see the class: refuses, records and replies
     * to what it must, and answers the wait with the first approver comment [Answers.give] takes. [approvers] are
     * `channel.approvers`, null for the token's owner alone. An approver's comment is [claimed] first (op-04, op-11),
     * see [RequestClaim]: the reply to an open mid run request is skipped and left to its channel, and one that names
     * any other request of the issue is read as nothing and replied to once, never taken as the answer. The wait as it
     * is now, answered or not; null when the store changed since the read, or when the thread or the token's owner
     * cannot be read, logged through [warn].
     */
    suspend fun read(
        wait: Wait.Ask,
        thread: CommentThread,
        approvers: List<String>?,
        claimed: suspend (ThreadComment) -> RequestClaim = { RequestClaim.None },
    ): Wait.Ask? {
        val anchor = wait.anchor ?: return wait
        val allowed =
            approvers ?: listOf(
                guarded { thread.tokenOwner() }.getOrElse {
                    warn(wait, "cannot read the tracker token's owner, the default approver: ${describe(it)}")
                    return null
                },
            )
        val comments =
            guarded { thread.comments(since(anchor)) }.getOrElse {
                warn(wait, "cannot read the issue comments: ${describe(it)}")
                return null
            }
        var current = wait
        for (comment in comments) {
            if (!counts(comment, anchor, current)) continue
            val text = addressed(comment.text) ?: continue
            if (!isApprover(comment.author, allowed)) {
                // A stranger gets no reply, and past the cap not even a record: a public thread can be flooded.
                if (current.commentsIgnored >= MAX_IGNORED) continue
                current = ignore(current, comment, CommentIgnored.NOT_APPROVER, reply = null, stranger = true) ?: return null
                continue
            }
            // op-11: after the approver check, so a stranger's comment costs no read of the requests.
            when (val claim = claimed(comment)) {
                RequestClaim.None -> Unit
                RequestClaim.Skip -> continue
                is RequestClaim.Closed -> {
                    val reply = refusedReply(comment, requestReason(claim, "answers the question"))
                    current = ignore(current, comment, CommentIgnored.NOT_WAITING, reply) ?: return null
                    continue
                }
            }
            if (comment.edited) {
                val reply = refusedReply(comment, "it was edited before Loop read it")
                current = ignore(current, comment, CommentIgnored.EDITED, reply) ?: return null
                continue
            }
            val refusal = Answers.check(text)
            if (refusal != null) {
                current = ignore(current, comment, reasonOf(refusal), refusedReply(comment, refusal.reason)) ?: return null
                continue
            }
            return answer(current, comment, text)
        }
        return current
    }

    /**
     * Answers [wait] with [text], the [comment] without its prefix, through the core of `loop answer`, the comment read in
     * the same store write (op-11): a write that fails leaves the comment unread, read again on the next tick. Null once
     * the wait took no answer, the loop then stops.
     */
    private suspend fun answer(
        wait: Wait.Ask,
        comment: ThreadComment,
        text: String,
    ): Wait.Ask? {
        val via = mapOf(Comments.VIA to Comments.VIA_COMMENT, Comments.COMMENT_ID to comment.id)
        val given =
            Answers
                .give(
                    waits,
                    wait.issueId,
                    comment.author,
                    text,
                    clock.now(),
                    via,
                    ReadComment(comment.id, wait.since, wait.attemptId),
                ) { w, definition, data -> record(w, definition, data) }
                .getOrElse {
                    warn(wait, "cannot write the answer of comment ${comment.id} to the store: ${describe(it)}")
                    return null
                }
        return when (given) {
            is Answers.Given.Answered -> {
                reply(
                    given.wait,
                    "Loop took comment ${comment.id} by ${comment.author} as the answer to the question and dispatches the issue again with it.",
                )
                given.wait
            }
            is Answers.Given.Refused -> {
                // The store holds another wait now, a loop answer committed since for one: recorded, replied, and the loop
                // stops, since the wait reads no more comments.
                recordIgnored(wait, comment, reasonOf(given.refusal))
                reply(wait, refusedReply(comment, clause("the issue", given.refusal.reason)))
                null
            }
        }
    }

    /** Records [comment] as `comment_ignored` of [wait] for [reason]; a record the store refused is logged (op-11). */
    private suspend fun recordIgnored(
        wait: Wait.Ask,
        comment: ThreadComment,
        reason: String,
    ) {
        guarded { record(wait, CommentIgnored, ignoredData(comment, reason)) }.onFailure {
            warn(wait, "cannot record comment ${comment.id} as ignored: ${describe(it)}")
        }
    }

    /**
     * Marks [comment] read in [wait], then records it as `comment_ignored` with [reason], a stranger's only while the wait
     * is under [MAX_IGNORED] (op-11: an approver's is always recorded, so a flood of strangers never silences it), then
     * posts [reply] when there is one. The wait after, null when the store changed since the read.
     */
    private suspend fun ignore(
        wait: Wait.Ask,
        comment: ThreadComment,
        reason: String,
        reply: String?,
        stranger: Boolean = false,
    ): Wait.Ask? {
        val recorded = !stranger || wait.commentsIgnored < MAX_IGNORED
        val read = wait.read(comment.id, ignored = stranger && recorded)
        if (!replace(wait, read)) return null
        if (recorded) recordIgnored(read, comment, reason)
        if (reply == null) return read
        return reply(read, reply)
    }

    /**
     * Posts [text] on the wait's issue and keeps its id in the wait. The wait after: [wait] as it is when the post failed,
     * logged and posted again on the next ticks through [replies], since the comment is read already and the loop goes
     * on (op-11); null when the store changed since the read, so the loop stops.
     */
    private suspend fun reply(
        wait: Wait.Ask,
        text: String,
    ): Wait.Ask? {
        val posted =
            replies.send(redact(text), { post(wait, it) }) { warn(wait, it) }.getOrElse { return wait }
        // An answered wait is read no more, so its reply id need not be kept; the marker covers it anyway.
        if (posted == null || wait.answered) return wait
        val owned = wait.own(posted.id)
        return owned.takeIf { replace(wait, it) }
    }

    /** True when [comment] is one this wait may read: not Loop's, after the anchor, and not read yet. */
    private fun counts(
        comment: ThreadComment,
        anchor: PostedComment,
        wait: Wait.Ask,
    ): Boolean =
        !comment.byLoop &&
            !LoopMarker.carries(comment.text) &&
            comment.id !in wait.ownComments &&
            after(comment, anchor) &&
            comment.id !in wait.commentsRead

    private suspend fun replace(
        read: Wait.Ask,
        replacement: Wait.Ask,
    ): Boolean =
        waits.replaceAsk(read, replacement).getOrElse {
            warn(read, "cannot write the comment channel's state of the wait to the store: ${describe(it)}")
            false
        }

    private fun ignoredData(
        comment: ThreadComment,
        reason: String,
    ): Map<String, String> = mapOf(Comments.COMMENT_ID to comment.id, Tracker.BY to comment.author, Tracker.REASON to reason)

    private fun refusedReply(
        comment: ThreadComment,
        reason: String,
    ): String =
        "Loop did not take comment ${comment.id} by ${comment.author} as the answer: $reason. Nothing changed. " +
            "Answer with a new comment that starts with $PREFIX"

    private fun reasonOf(refusal: Answers.Refusal): String =
        when (refusal.kind) {
            Answers.Refusal.Kind.EMPTY -> CommentIgnored.EMPTY
            Answers.Refusal.Kind.TOO_LONG -> CommentIgnored.TOO_LONG
            Answers.Refusal.Kind.NOT_WAITING -> CommentIgnored.NOT_WAITING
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
        /** The first word of a comment addressed to Loop, compared in any case. */
        const val PREFIX: String = "loop:"

        /** The most `comment_ignored` records of strangers of one wait (op-11: an approver's are not counted). */
        const val MAX_IGNORED: Int = 20

        /** op-16: how long before an anchor a thread is read from, so a clock a little apart never hides a reply. */
        val SINCE_MARGIN: Duration = 1.minutes

        /**
         * op-16: the time a thread is read from for [anchor], a minute before it: GitHub then gives only the comments
         * updated since, and every comment created after the anchor is among them.
         */
        fun since(anchor: PostedComment): Instant = anchor.at - SINCE_MARGIN

        private const val REASON_MAX = 500

        /**
         * The text of [text] after its `loop:` prefix, trimmed, or null when its first word is not `loop:`: the prefix
         * ends the word, so `loop:foo` is not addressed to Loop (op-11).
         */
        fun addressed(text: String): String? {
            val start = text.trimStart()
            if (!start.startsWith(PREFIX, ignoreCase = true)) return null
            if (start.length != PREFIX.length && !start[PREFIX.length].isWhitespace()) return null
            return start.substring(PREFIX.length).trim()
        }

        /**
         * True when GitHub created [comment] after [anchor]: by id when both are numbers, GitHub's ids growing with time,
         * else by GitHub's `created_at`. Never the host's clock.
         */
        fun after(
            comment: ThreadComment,
            anchor: PostedComment,
        ): Boolean {
            val id = comment.id.toLongOrNull()
            val anchorId = anchor.id.toLongOrNull()
            if (id != null && anchorId != null) return id > anchorId
            return comment.createdAt > anchor.at
        }

        /**
         * Why a wait does not take a comment that [claim] names a request in (op-11), a clause for a refusal reply: such a
         * comment never [does] what a wait's comment does. When the request is open, it gives the exact reply that decides
         * it. When the id names a request, it tells to reword the comment without it, if it was meant for the wait. When
         * its id names no request, a date or a build number of 8 characters, it tells to reword the comment without it, or
         * [alone], when given, so the same text is not refused again.
         */
        internal fun requestReason(
            claim: RequestClaim.Closed,
            does: String,
            alone: String? = null,
        ): String =
            if (claim.open) {
                "it names approval request ${claim.id}, which is open, and a reply to a request never $does. " +
                    "To decide the request, reply on the issue with exactly `$PREFIX approve ${claim.id}` or " +
                    "`$PREFIX deny ${claim.id} <reason>`. If the comment was meant for this wait, reword it without the id ${claim.id}"
            } else if (claim.named) {
                "it names approval request ${claim.id}, which is already answered, not open to a reply here, " +
                    "or a request of another issue, and a reply to a request never $does. " +
                    "If the comment was meant for this wait, reword it without the id ${claim.id}"
            } else {
                "it reads as a reply to approval request ${claim.id}, and no request has that id, " +
                    "and a reply to a request never $does. Reword it without the bare number ${claim.id}" +
                    alone?.let { ", or $it" }.orEmpty()
            }

        /**
         * The clause of a refusal reply for [reason], a predicate of [subject] such as `is already answered`, or
         * [EARLIER_WAIT], a clause of its own (op-11).
         */
        internal fun clause(
            subject: String,
            reason: String,
        ): String = if (reason == EARLIER_WAIT) reason else "$subject $reason"

        /** True when [login] is one of [approvers], compared case insensitively as GitHub does. */
        fun isApprover(
            login: String,
            approvers: List<String>,
        ): Boolean = approvers.any { it.equals(login.trim(), ignoreCase = true) }
    }
}
