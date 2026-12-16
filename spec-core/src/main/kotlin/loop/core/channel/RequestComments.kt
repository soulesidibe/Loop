package loop.core.channel

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import loop.api.CommentThread
import loop.api.LoopMarker
import loop.api.PostedComment
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.ThreadComment
import loop.core.approvals.ApprovalAnswerOutcome
import loop.core.approvals.ApprovalKind
import loop.core.approvals.ApprovalLog
import loop.core.approvals.ApprovalRequest
import loop.core.approvals.ApprovalRequests
import loop.core.approvals.RequestAnswers
import loop.core.events.ApprovalRequestAnchored
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.CommentAnchorFailed
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.EventDefinition
import loop.core.events.PrintableText
import loop.core.events.Tracker
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * op-04, the comment channel for a mid run approval request: an approver approves or denies it with a reply on its
 * GitHub issue, as `loop approve <issue> --request <id>` and `loop deny <issue> --request <id>` do.
 *
 * - **The anchor.** A new request is posted once on its issue ([anchor]): its id, the action, the agent's reason, the
 *   deadline and the two replies that decide it. Its id and GitHub's `created_at` are recorded as
 *   `approval_request_anchored`. A post that fails is recorded once as `comment_anchor_failed` and tried again on each
 *   tick ([read]) while the request is pending and in time. A request with no anchor reads no reply.
 * - **An exact reply decides it** ([RequestReply]). Only an approver's comment GitHub created after the request's anchor,
 *   compared on GitHub's ids or times ([CommentAnswers.after]), never on the host's clock, decides it, through
 *   [RequestAnswers], the core of the commands: the first answer stands, and an answer once the deadline passed, on
 *   [clock] when the reply is read, is a dismissal. The answer records `via=comment` and the comment id.
 * - **Which request.** A reply names its request by id. One naming a request of the issue is read against that
 *   request's anchor. Any other reply addressed to Loop is a remark of the latest request of the issue still in time
 *   whose anchor it follows, and is skipped with no record when there is none, or when the issue waits (its question or
 *   its approval wait reads its own comments).
 * - **Read once.** Loop never reads its own comments ([ThreadComment.byLoop], [LoopMarker], the anchors). A reply is
 *   read once, by id: the ids read are folded from the store's `comment_ignored` and `approval_request_answered`, and
 *   kept in memory. One edited before it was read is refused. A reply by someone outside `approvers` gets no reply and is
 *   recorded as `comment_ignored`, at most [CommentAnswers.MAX_IGNORED] per request; an approver's refused or idle reply
 *   is always recorded, so it gets one reply across a restart too.
 * - **Loop replies** once to each approver reply it reads: approved, denied with the reason, dismissed after the
 *   deadline, already answered, or read as a remark with nothing done.
 *
 * One lock holds [anchor] and [read], so a notice and a tick never post the same anchor twice.
 */
class RequestComments(
    /** The events of a project of [KINDS], every run. */
    private val events: suspend (ProjectId) -> Result<List<RecordedEvent>>,
    private val answers: RequestAnswers,
    private val clock: Clock,
    /** Records an event of the request, under its issue and attempt. */
    private val record: suspend (ApprovalRequest, EventDefinition, Map<String, String>) -> Unit,
    /** Posts a comment on the request's issue through the tracker adapter, which adds Loop's marker. */
    private val post: suspend (ApprovalRequest, String) -> Result<PostedComment?>,
    /** Redacts a text before it is posted or recorded. */
    private val redact: (String) -> String,
    /** Logs one warning, a sentence without its final period. */
    private val warn: (String) -> Unit = {},
) {
    private val lock = Mutex()

    /** The anchor of each request, by request id: the store's and this process's. */
    private val anchors = mutableMapOf<String, PostedComment>()

    /** The requests whose failed anchor is recorded. */
    private val anchorFailed = mutableSetOf<String>()

    /** The comment ids read for a request. */
    private val read = mutableSetOf<String>()

    /** The `comment_ignored` records of each request, by request id. */
    private val ignored = mutableMapOf<String, Int>()

    /**
     * Posts the anchor of [request], told to the human now, unless it has one, is answered, or its deadline passed.
     * Its issue's tracker must have a comment thread, which the caller checks.
     */
    suspend fun anchor(request: ApprovalRequest) {
        lock.withLock {
            val events = events(request.projectId).getOrElse { return warnStore(it) }
            learn(events)
            anchorLocked(request, clock.now())
        }
    }

    /**
     * One tick of the channel for the project [projectId]: posts the anchors that failed before, then reads the replies
     * to each pending anchored request on its issue's thread, [threadOf] it, null for an issue of a tracker with none.
     * [approvers] are `channel.approvers`, null for the token's owner alone. [waiting] is true for an issue that waits.
     */
    suspend fun read(
        projectId: ProjectId,
        threadOf: (String) -> CommentThread?,
        approvers: List<String>?,
        waiting: (String) -> Boolean,
    ) {
        lock.withLock {
            val events = events(projectId).getOrElse { return warnStore(it) }
            learn(events)
            val now = clock.now()
            val requests = ApprovalLog.requests(events)
            // A guard still judging the request has not sent it to the human yet (m5-43).
            val open = requests.filter { it.pending && !it.guardChecking }
            open.filter { it.id !in anchors && threadOf(it.issueId) != null }.forEach { anchorLocked(it, now) }
            open.filter { it.id in anchors }.groupBy { it.issueId }.forEach { (issueId, pending) ->
                val thread = threadOf(issueId) ?: return@forEach
                val ofIssue = requests.filter { it.issueId == issueId && it.id in anchors }
                readIssue(projectId, thread, pending, ofIssue, approvers, waiting(issueId))
            }
        }
    }

    private suspend fun anchorLocked(
        request: ApprovalRequest,
        now: Instant,
    ) {
        if (request.id in anchors || !request.pending || request.timedOut(now)) return
        val posted = guarded { post(request, redact(anchorText(request)).trim()) }
        val comment = posted.getOrNull()
        if (comment != null) {
            anchors[request.id] = comment
            val data =
                mapOf(
                    ApprovalRequestAnchored.REQUEST to request.id,
                    Comments.COMMENT_ID to comment.id,
                    ApprovalRequestAnchored.COMMENT_AT to comment.at.toString(),
                )
            record(request, ApprovalRequestAnchored, data)
            return
        }
        if (!anchorFailed.add(request.id)) return
        val reason = posted.exceptionOrNull()?.let(::describe) ?: "the tracker gave no id for the comment"
        record(request, CommentAnchorFailed, mapOf(Tracker.REASON to redact(reason).take(REASON_MAX), Comments.REQUEST to request.id))
    }

    /**
     * Reads the replies of [thread], the issue of the [pending] anchored requests, every anchored request of the issue
     * being [ofIssue], see the class.
     */
    private suspend fun readIssue(
        projectId: ProjectId,
        thread: CommentThread,
        pending: List<ApprovalRequest>,
        ofIssue: List<ApprovalRequest>,
        approvers: List<String>?,
        waiting: Boolean,
    ) {
        val first = pending.first()
        val allowed =
            approvers ?: listOf(
                guarded { thread.tokenOwner() }.getOrElse {
                    return warn("cannot read the tracker token's owner, the default approver, for ${first.identifier}: ${describe(it)}")
                },
            )
        val comments =
            guarded { thread.comments() }.getOrElse {
                return warn("cannot read the issue comments of ${first.identifier}: ${describe(it)}")
            }
        val anchorIds = ofIssue.mapNotNull { anchors[it.id]?.id }.toSet()
        val now = clock.now()
        val inTime = pending.filter { !it.timedOut(now) }
        for (comment in comments) {
            if (comment.byLoop || LoopMarker.carries(comment.text) || comment.id in anchorIds || comment.id in read) continue
            val reply = RequestReply.parse(comment.text) ?: continue
            val named =
                when (reply) {
                    is RequestReply.Approve -> reply.id
                    is RequestReply.Deny -> reply.id
                    RequestReply.Remark -> null
                }
            val target = named?.let { id -> ofIssue.firstOrNull { it.id.equals(id, ignoreCase = true) } }
            val subject =
                when {
                    target != null -> target.takeIf { follows(comment, it) }
                    waiting -> null
                    else -> inTime.lastOrNull { follows(comment, it) }
                } ?: continue
            if (!CommentAnswers.isApprover(comment.author, allowed)) {
                // A stranger gets no reply, and past the cap not even a record: a public thread can be flooded.
                read += comment.id
                if ((ignored[subject.id] ?: 0) < CommentAnswers.MAX_IGNORED) ignore(subject, comment, CommentIgnored.NOT_APPROVER)
                continue
            }
            if (comment.edited) {
                ignore(subject, comment, CommentIgnored.EDITED)
                reply(
                    subject,
                    "Loop did not read comment ${comment.id} by ${comment.author}: it was edited before Loop read it. " + nothing(subject),
                )
                continue
            }
            if (target == null) {
                ignore(subject, comment, CommentIgnored.REMARK)
                reply(subject, "Loop read comment ${comment.id} by ${comment.author} as a remark and did nothing. " + nothing(subject))
                continue
            }
            decide(projectId, target, comment, reply)
        }
    }

    /** Answers [request] as [reply], an approval or a denial, says [comment], through [RequestAnswers]. */
    private suspend fun decide(
        projectId: ProjectId,
        request: ApprovalRequest,
        comment: ThreadComment,
        reply: RequestReply,
    ) {
        val approved = reply is RequestReply.Approve
        val reason =
            (reply as? RequestReply.Deny)?.reason?.let {
                redact(PrintableText.cut(PrintableText.oneLine(it), ApprovalRequests.REASON_MAX))
            }
        val via = mapOf(Comments.VIA to Comments.VIA_COMMENT, Comments.COMMENT_ID to comment.id)
        // Read first, so a slow store never lets a second tick of this process read it again.
        read += comment.id
        val outcome =
            guarded {
                answers.answer(projectId, request.id, approved, comment.author, reason, via) { it.issueId == request.issueId }
            }.getOrElse {
                // Nothing was recorded: the reply is read again on the next tick.
                read -= comment.id
                return warn(
                    "cannot write the answer of comment ${comment.id} to approval request ${request.id} to the store: ${describe(it)}",
                )
            }
        val by = "comment ${comment.id} by ${comment.author}"
        val text =
            when (outcome) {
                is ApprovalAnswerOutcome.Answered ->
                    if (approved) {
                        "Loop approved request ${request.id}, ${what(request)}, with $by. The agent gets the answer the next " +
                            "time it asks. ${actedOn(request.kind)}"
                    } else {
                        val said = reason?.let { ", reason: $it" } ?: ", with no reason"
                        "Loop denied request ${request.id}, ${what(request)}, with $by$said. The agent gets the answer " +
                            "the next time it asks."
                    }
                is ApprovalAnswerOutcome.Dismissed ->
                    "Request ${request.id} had no answer in ${request.timeoutMinutes} minutes, so it was denied before Loop read $by, " +
                        "and it stays denied: ${nothingDone(request.kind)} Its notice and its loop status entry are cleared."
                is ApprovalAnswerOutcome.AlreadyAnswered -> {
                    ignore(request, comment, CommentIgnored.NOT_WAITING)
                    val answer = outcome.request.answer
                    val was = if (answer?.approved == true) "approved" else "denied"
                    "Request ${request.id} was already $was by ${answer?.by.orEmpty()}, so $by changed nothing."
                }
                ApprovalAnswerOutcome.Unknown -> {
                    ignore(request, comment, CommentIgnored.NOT_WAITING)
                    "Loop found no request ${request.id} to answer for this issue, so $by changed nothing."
                }
            }
        reply(request, text)
    }

    /** True when GitHub created [comment] after the anchor of [request]. */
    private fun follows(
        comment: ThreadComment,
        request: ApprovalRequest,
    ): Boolean = anchors[request.id]?.let { CommentAnswers.after(comment, it) } ?: false

    /** Marks [comment] read and records it as `comment_ignored` of [request] for [reason]. */
    private suspend fun ignore(
        request: ApprovalRequest,
        comment: ThreadComment,
        reason: String,
    ) {
        read += comment.id
        ignored[request.id] = (ignored[request.id] ?: 0) + 1
        val data =
            mapOf(
                Comments.COMMENT_ID to comment.id,
                Tracker.BY to comment.author,
                Tracker.REASON to reason,
                Comments.REQUEST to request.id,
            )
        record(request, CommentIgnored, data)
    }

    /** Posts [text] on the issue of [request]; a failure is warned about and not tried again. */
    private suspend fun reply(
        request: ApprovalRequest,
        text: String,
    ) {
        guarded { post(request, redact(text)) }.onFailure {
            warn("cannot post the reply about approval request ${request.id} of ${request.identifier}: ${describe(it)}")
        }
    }

    /** Takes in what the store holds of the channel: the anchors, the failed anchors, the replies read and recorded. */
    private fun learn(events: List<RecordedEvent>) {
        val counts = mutableMapOf<String, Int>()
        for (event in events) {
            when (event.kind) {
                ApprovalRequestAnchored.name -> {
                    val request = event.data[ApprovalRequestAnchored.REQUEST] ?: continue
                    val id = event.data[Comments.COMMENT_ID] ?: continue
                    val at =
                        event.data[ApprovalRequestAnchored.COMMENT_AT]?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: continue
                    anchors.putIfAbsent(request, PostedComment(id, at))
                }
                CommentAnchorFailed.name -> event.data[Comments.REQUEST]?.let(anchorFailed::add)
                CommentIgnored.name -> {
                    val request = event.data[Comments.REQUEST] ?: continue
                    event.data[Comments.COMMENT_ID]?.let(read::add)
                    counts[request] = (counts[request] ?: 0) + 1
                }
                ApprovalRequestAnswered.name -> event.data[Comments.COMMENT_ID]?.let(read::add)
            }
        }
        counts.forEach { (request, count) -> ignored[request] = maxOf(ignored[request] ?: 0, count) }
    }

    private fun warnStore(error: Throwable) = warn("cannot read the approval requests from the store: ${describe(error)}")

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
        /** The event kinds the channel reads: the requests' and its own. */
        val KINDS: Set<String> =
            ApprovalLog.KINDS + setOf(ApprovalRequestAnchored.name, CommentIgnored.name, CommentAnchorFailed.name)

        private const val REASON_MAX = 500

        /**
         * The anchor of [request], as Loop posts it on its issue: the request id, the action, the agent's reason, the
         * deadline and the two replies that decide it. What the agent supplied is one printable line, the reason cut, as
         * the notice shows it.
         */
        fun anchorText(request: ApprovalRequest): String =
            "Approval request ${request.id}: the agent asks for ${what(request)}.\n\n" +
                "Its reason: ${shown(request.reason)}\n\n" +
                "Deadline: ${request.deadline}, ${request.timeoutMinutes} minutes after the request, on Loop's clock. " +
                "With no answer by then the request is denied.\n\n" +
                "To approve, reply with exactly `$PREFIX approve ${request.id}`. To deny, reply with `$PREFIX deny ${request.id}`, " +
                "followed by your reason if you want. Any other reply decides nothing."

        private const val PREFIX = CommentAnswers.PREFIX

        /** The action of [request] as a human reads it, one printable line. */
        private fun what(request: ApprovalRequest): String = "${request.kind.wire} ${PrintableText.oneLine(request.shownAction)}"

        /** [text] as one printable line cut to [TerminalChannel.REASON_MAX] characters, marked with `...` when it was. */
        private fun shown(text: String): String {
            val line = PrintableText.oneLine(text)
            val cut = PrintableText.cut(line, TerminalChannel.REASON_MAX)
            return if (cut.length < line.length) cut.trimEnd() + "..." else line
        }

        /** What a reply that decides nothing leaves, and how to decide [request]. */
        private fun nothing(request: ApprovalRequest): String =
            "Nothing changed. To decide request ${request.id}, reply with exactly `$PREFIX approve ${request.id}`, or " +
                "`$PREFIX deny ${request.id}` followed by your reason if you want."

        private fun actedOn(kind: ApprovalKind): String =
            when (kind) {
                ApprovalKind.Host -> "When the attempt runs in the sandbox, its network proxy lets it reach the host from now on."
                ApprovalKind.Command -> "Loop runs the command in the attempt's workspace when the agent asks again."
            }

        private fun nothingDone(kind: ApprovalKind): String =
            when (kind) {
                ApprovalKind.Host -> "no host is added."
                ApprovalKind.Command -> "no command runs."
            }
    }
}
