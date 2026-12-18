package loop.core.channel

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
import loop.core.events.ApprovalGiven
import loop.core.events.ApprovalRequestAnchored
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.CommentAnchorFailed
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.EventDefinition
import loop.core.events.PrintableText
import loop.core.events.QuestionAnswered
import loop.core.events.SentBack
import loop.core.events.Tracker
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * op-04, the comment channel for a mid run approval request: an approver approves or denies it with a reply on its
 * GitHub issue, as `loop approve <issue> --request <id>` and `loop deny <issue> --request <id>` do.
 *
 * - **The anchor.** A new request is posted once on its issue ([anchor]): its id, the action, the agent's reason, the
 *   guard's advice when it advised deny, the deadline and the two replies that decide it, the agent's and the guard's
 *   text in code spans, so none of it renders. Its id and GitHub's `created_at` are recorded as
 *   `approval_request_anchored`, and only once the store holds that does the request read a reply; a record that fails
 *   is tried again on each tick, even past the deadline, never a second post. A post that fails is recorded once as
 *   `comment_anchor_failed` and tried again on each tick ([read]) while the request is pending and in time. A request
 *   with no anchor reads no reply. The request is read again from the store first, so a caller's stale copy never
 *   posts the anchor of a request answered since.
 * - **An exact reply decides it** ([RequestReply]). Only an approver's comment GitHub created after the request's anchor,
 *   compared on GitHub's ids or times ([CommentAnswers.after]), never on the host's clock, decides it, through
 *   [RequestAnswers], the core of the commands: the first answer stands, and an answer once the deadline passed, on
 *   [clock] when the reply is read, is a dismissal. The answer records `via=comment` and the comment id.
 * - **Which request.** A reply names its request by id. One naming a request of the issue is read against that
 *   request's anchor. Any other reply addressed to Loop is a remark of the latest request of the issue still in time
 *   whose anchor it follows, and is skipped with no record when there is none, or when the issue waits (its question or
 *   its approval wait reads its own comments). An approval or a denial of an open request anchored on the issue, pending
 *   and not yet stale, is this channel's alone ([claims]): the wait of the same issue skips it (op-01, op-03). One that
 *   names a request answered or stale is the wait's, and this channel skips every comment a wait read (op-11).
 * - **Stale requests.** A request is read until [STALE_AFTER] past its deadline, and the store back to then for the
 *   longest timeout this process saw, so a request nobody dismissed stops costing a read of its issue on every tick,
 *   and a lower `approvals.timeout_minutes` loaded since never hides a request asked with a longer one (op-11).
 * - **Read once.** Loop never reads its own comments ([ThreadComment.byLoop], [LoopMarker], the anchors). A reply is
 *   read once, by id: the ids read are folded from the store's `comment_ignored`, `approval_request_answered`, and the
 *   answers, approvals and send backs a wait took from a comment (op-11), and kept in memory. One edited before it was
 *   read is refused. A reply by someone outside `approvers` gets no reply and is recorded as `comment_ignored`, at most
 *   [CommentAnswers.MAX_IGNORED] per request; an approver's refused or idle reply is always recorded, and replied to
 *   only once the store holds the record, so it gets one reply across a restart too.
 * - **Loop replies** once to each approver reply it reads: approved, denied with the reason, dismissed after the
 *   deadline, already answered, or read as a remark with nothing done. A reply whose post fails is posted again on the
 *   next ticks, at most [REPLY_TRIES] times in all.
 *
 * No lock is held across a post to GitHub (op-11): an anchor being posted is marked, so a notice and a tick never post
 * the same anchor twice, and the state is kept in concurrent collections.
 */
class RequestComments(
    /** The events of a project of [KINDS], every run, recorded after the instant given. */
    private val events: suspend (ProjectId, Instant) -> Result<List<RecordedEvent>>,
    private val answers: RequestAnswers,
    private val clock: Clock,
    /** Records an event of the request, under its issue and attempt; a failure is a store that did not record it. */
    private val record: suspend (ApprovalRequest, EventDefinition, Map<String, String>) -> Result<Unit>,
    /** Posts a comment on the request's issue through the tracker adapter, which adds Loop's marker. */
    private val post: suspend (ApprovalRequest, String) -> Result<PostedComment?>,
    /** Redacts a text before it is posted or recorded. */
    private val redact: (String) -> String,
    /** Logs one warning, a sentence without its final period. */
    private val warn: (String) -> Unit = {},
    /** How long a request waits for an answer, `approvals.timeout_minutes`: with [STALE_AFTER], how far back to read. */
    private val timeout: () -> Duration = { ApprovalRequest.DEFAULT_TIMEOUT },
    /**
     * The approvers an anchor on the issue of the id given mentions so GitHub notifies them (op-07): `channel.approvers`
     * as now written when the tracker posts as a GitHub App, else none.
     */
    private val approvers: (String) -> List<String>? = { null },
) {
    /** The anchor of each request, by request id, once its `approval_request_anchored` is in the store. */
    private val anchors: MutableMap<String, PostedComment> = ConcurrentHashMap()

    /** The issue of each anchored request, by request id. */
    private val anchorIssues: MutableMap<String, String> = ConcurrentHashMap()

    /** The anchors posted whose record the store refused, tried again on each tick, by request id; none read a reply. */
    private val unrecorded: MutableMap<String, PostedComment> = ConcurrentHashMap()

    /** The requests whose failed anchor is recorded. */
    private val anchorFailed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The requests whose anchor is being posted or recorded now, by a notice or a tick (op-11). */
    private val anchoring: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * The requests the human was told of, as they were told (op-11): the guard's ruling and advice they carry hold even
     * when its `guard_decided` was not recorded, so such a request is never stranded as checking.
     */
    private val told: MutableMap<String, ApprovalRequest> = ConcurrentHashMap()

    /**
     * When each request was asked, by request id, so what this channel keeps of a request is dropped once the request
     * left the read window (op-11).
     */
    private val asked: MutableMap<String, Instant> = ConcurrentHashMap()

    /**
     * The comment ids read, for a request or by a wait (op-01, op-03), each with when it was last seen in the store or
     * in a wait, dropped once that is past the read window (op-11).
     */
    private val read: MutableMap<String, Instant> = ConcurrentHashMap()

    /**
     * The comment ids this channel took for a request (op-11): the ones that answered it and the ones it recorded as
     * ignored. A wait of the issue never reads them, even once their request is no longer open. Kept as [read] is.
     */
    private val taken: MutableMap<String, Instant> = ConcurrentHashMap()

    /**
     * The comment ids of comments whose words ([named]) name no request of the project in the whole store (op-11), so a
     * wait whose reader fails on one never reads the store back for it on each tick. Kept as [read] is.
     */
    private val unnamed: MutableMap<String, Instant> = ConcurrentHashMap()

    /** The `comment_ignored` records of strangers of each request, by request id (op-11: an approver's are not counted). */
    private val ignored: MutableMap<String, Int> = ConcurrentHashMap()

    /** The replies whose post failed, posted again on the next ticks, at most [REPLY_TRIES] times in all. */
    private val unsent = ConcurrentLinkedQueue<Unsent>()

    /** The longest timeout this process saw, of the config or of a request, so the store is never read back less far. */
    @Volatile
    private var longest: Duration = Duration.ZERO

    private class Unsent(
        val request: ApprovalRequest,
        val text: String,
        var tries: Int,
    )

    /**
     * Posts the anchor of [request], told to the human now, unless it has one, is answered, or its deadline passed, as
     * the store holds it now (op-11). Its issue's tracker must have a comment thread, which the caller checks.
     */
    suspend fun anchor(request: ApprovalRequest) {
        told[request.id] = request
        asked.merge(request.id, request.at) { a, b -> maxOf(a, b) }
        val now = clock.now()
        val events = events(request.projectId, since(now)).getOrElse { return warnStore(it) }
        learn(events)
        val live = requestsOf(events).firstOrNull { it.id == request.id } ?: request
        anchorOne(live, now)
    }

    /**
     * What [text], a comment [commentId] a wait of the issue [issueId] of the project [projectId] is about to read, is to
     * this channel (op-11), see [RequestClaim]. [onIssue] is false for a comment of the wait's pull request, which this
     * channel never reads.
     *
     * - [RequestClaim.Skip]: the exact approval or a denial of an open request of the issue, pending and not past
     *   [STALE_AFTER], anchored on it or with its anchor being posted or recorded, which this channel decides, or a
     *   comment this channel already took for a request, its answer or one it recorded as ignored, whatever its request is
     *   now. Also a store that cannot be read, so an open request's reply never reaches the wait: the next tick asks again.
     * - [RequestClaim.Closed]: any other comment addressed to Loop holding a word ([named]) equal to the id of a request
     *   of the project in any state, whatever [RequestReply.parse] makes of it and wherever the word stands:
     *   `loop: approved <id>`, `loop: deny request <id>`, `loop: deny it <id>`, `loop: approve <id>.`, or an exact reply
     *   to a request answered, dismissed, stale, not anchored, of another issue, or written on the pull request. Also an
     *   exact approval or denial whose id names no request but looks like one ([looksLikeId]): a mistyped id, a date or a
     *   build number. It never decides the wait: the wait reads it as no answer and replies once, so it is not lost either.
     * - [RequestClaim.None]: any other comment, the wait's to read, `loop: looks good, fixed in deadbeef` included when no
     *   request has the id deadbeef. Only a word of the shape of a request id ([isRequestId]) is looked up, so
     *   `loop: approve it` costs no read of the store, and a comment whose words name no request is looked up once.
     *
     * The words are looked up first, whatever the parse, so a future change of [RequestReply] cannot hand a comment
     * naming a request to a wait. The exact id rules come after.
     */
    suspend fun claims(
        projectId: ProjectId,
        issueId: String,
        text: String,
        commentId: String? = null,
        onIssue: Boolean = true,
    ): RequestClaim {
        if (commentId != null && commentId in taken) return RequestClaim.Skip
        if (commentId != null && commentId in unnamed) return RequestClaim.None
        // Every word of a request id's shape, whatever the parse: `loop: deny request <id>` parses as a denial of "request".
        val ids = named(text)
        val exactId =
            when (val reply = RequestReply.parse(text)) {
                is RequestReply.Approve -> reply.id
                is RequestReply.Deny -> reply.id
                else -> null
            }
        val loose = exactId?.takeIf(::looksLikeId)
        if (ids.isEmpty()) return if (loose != null) RequestClaim.Closed(loose, named = false) else RequestClaim.None
        val now = clock.now()
        // The store as it is now: a request answered since the last tick, from a terminal too, is closed.
        val events =
            events(projectId, since(now)).getOrElse {
                warnStore(it)
                return RequestClaim.Skip
            }
        learn(events)
        if (commentId != null && commentId in taken) return RequestClaim.Skip
        val requests = requestsOf(events)
        // The exact reply's own request first, so a reason naming another request does not hide it.
        val request =
            requests.firstOrNull { exactId != null && it.id.equals(exactId, ignoreCase = true) }
                ?: requests.firstOrNull { it.issueId == issueId && names(ids, it) }
                ?: requests.firstOrNull { names(ids, it) }
                ?: return older(projectId, ids, loose, commentId)
        val live = request.issueId == issueId && request.pending && now < request.deadline + STALE_AFTER
        // Open to the pointer of the reply only in time: past its deadline a reply dismisses the request, decides nothing.
        val closed = RequestClaim.Closed(request.id, open = live && now < request.deadline)
        if (exactId == null || !request.id.equals(exactId, ignoreCase = true) || !live || !onIssue) return closed
        val anchored = anchorIssues[request.id] == issueId
        // op-11: an anchor posted and not recorded yet is the request's all the same: its reply is read once it is.
        val inFlight = request.id in anchoring || request.id in unrecorded
        return if (anchored || inFlight) RequestClaim.Skip else closed
    }

    private fun names(
        ids: List<String>,
        request: ApprovalRequest,
    ): Boolean = ids.any { request.id.equals(it, ignoreCase = true) }

    /**
     * What a comment naming one of [ids], no request of the project in the read window, is: the whole store is read for
     * it, only for such a comment, so a reply to a request long answered never decides a wait either. An exact approval
     * or denial whose id, [loose], names no request of the project at all, a mistyped id or a date, is closed too,
     * [RequestClaim.Closed] with named false. Any other comment that names none is the wait's, and its [commentId] is kept
     * so the store is not read for it again.
     */
    private suspend fun older(
        projectId: ProjectId,
        ids: List<String>,
        loose: String?,
        commentId: String?,
    ): RequestClaim {
        val events =
            events(projectId, Instant.fromEpochSeconds(0)).getOrElse {
                warnStore(it)
                return RequestClaim.Skip
            }
        val request = ApprovalLog.requests(events).firstOrNull { names(ids, it) }
        return when {
            request != null -> RequestClaim.Closed(request.id)
            loose != null -> RequestClaim.Closed(loose, named = false)
            else -> {
                if (commentId != null) seen(unnamed, commentId, clock.now())
                RequestClaim.None
            }
        }
    }

    /**
     * Takes [ids], the comments the waits of the project read or posted now, as read here for the read window (op-11),
     * so a comment a wait decided with is never read as a reply here once its wait ended, even when the event of the
     * decision was not recorded. Called once per tick, before a decided wait can end.
     */
    fun learnRead(ids: Collection<String>) {
        val now = clock.now()
        ids.forEach { seen(read, it, now) }
    }

    /**
     * One tick of the channel for the project [projectId]: posts the replies and anchors that failed before, then reads
     * the replies to each pending anchored request on its issue's thread, [threadOf] it, null for an issue of a tracker
     * with none. [approvers] are `channel.approvers`, null for the token's owner alone. [waiting] is true for an issue
     * that waits. [readByWait] are the comment ids a wait of the issue read or posted, the wait of a question (op-01) or
     * of an approval (op-03), which this channel never reads. A request is read until [STALE_AFTER] past its deadline, so
     * one nobody dismissed stops costing a read of its issue on every tick.
     */
    suspend fun read(
        projectId: ProjectId,
        threadOf: (String) -> CommentThread?,
        approvers: List<String>?,
        readByWait: (String) -> Set<String> = { emptySet() },
        waiting: (String) -> Boolean,
    ) {
        val now = clock.now()
        val events = events(projectId, since(now)).getOrElse { return warnStore(it) }
        learn(events)
        retryReplies()
        val requests = requestsOf(events)
        prune(now)
        // op-11: an anchor posted and not recorded is recorded again whatever its deadline, never posted twice.
        requests.filter { it.id in unrecorded }.forEach { anchorOne(it, now) }
        // A guard still judging the request has not sent it to the human yet (m5-43), unless the human was told already.
        val open = requests.filter { it.pending && (!it.guardChecking || it.id in told) && now < it.deadline + STALE_AFTER }
        // op-12: a request asked before this tick may have an anchor a stopped Loop posted, found on its thread.
        open.filter { it.id !in anchors }.forEach { request -> threadOf(request.issueId)?.let { anchorOne(request, now, it) } }
        open.filter { it.id in anchors }.groupBy { it.issueId }.forEach { (issueId, pending) ->
            val thread = threadOf(issueId) ?: return@forEach
            val ofIssue = requests.filter { it.issueId == issueId && it.id in anchors }
            readIssue(projectId, thread, pending, ofIssue, approvers, readByWait(issueId), waiting(issueId))
        }
    }

    /**
     * The instant from which the store is read at [now]: a request older than that is past [STALE_AFTER] for the longest
     * timeout seen, so a lower `approvals.timeout_minutes` loaded since never hides an open request (op-11).
     */
    private fun since(now: Instant): Instant {
        longest = maxOf(longest, timeout())
        return now - longest - STALE_AFTER
    }

    /**
     * Drops what this channel keeps past the read window at [now] (op-11), so a long run does not grow without bound: the
     * comment ids last seen before it, and what it keeps of each request asked before it, which it reads no more.
     */
    private fun prune(now: Instant) {
        val window = since(now)
        read.values.removeIf { it < window }
        taken.values.removeIf { it < window }
        unnamed.values.removeIf { it < window }
        val gone = asked.filterValues { it < window }.keys
        if (gone.isEmpty()) return
        listOf(anchors, anchorIssues, unrecorded, told, ignored).forEach { it.keys.removeAll(gone) }
        anchorFailed.removeAll(gone)
        asked.keys.removeAll(gone)
    }

    /** How many entries this channel keeps in memory, of requests and of comments, for the tests of [prune]. */
    internal fun kept(): Int =
        listOf(asked, read, taken, unnamed, anchors, anchorIssues, unrecorded, told, ignored).sumOf { it.size } + anchorFailed.size

    /** Marks [commentId] seen at [now] in [ids], [read] or [taken]. */
    private fun seen(
        ids: MutableMap<String, Instant>,
        commentId: String,
        now: Instant,
    ) {
        ids.merge(commentId, now) { a, b -> maxOf(a, b) }
    }

    /** The requests [events] hold, each with what the human was told of it, and their timeouts taken into [longest]. */
    private fun requestsOf(events: List<RecordedEvent>): List<ApprovalRequest> =
        ApprovalLog.requests(events).map { request ->
            longest = maxOf(longest, request.deadline - request.at)
            asked.merge(request.id, request.at) { a, b -> maxOf(a, b) }
            val said = told[request.id] ?: return@map request
            request.copy(guardDecision = request.guardDecision ?: said.guardDecision, advice = request.advice ?: said.advice)
        }

    /**
     * Posts the anchor of [request], or records again the one posted before, see the class. Only one caller at a time
     * anchors a request, marked in [anchoring], and no lock is held while it posts. op-12: with [thread], the request's
     * issue as this tick read it, an anchor that carries the request's key ([anchorKey]) is adopted, not posted again: one
     * GitHub took and the store lost, a stop in between. A [thread] that cannot be read posts nothing this tick.
     */
    private suspend fun anchorOne(
        request: ApprovalRequest,
        now: Instant,
        thread: CommentThread? = null,
    ) {
        if (request.id in anchors) return
        val again = unrecorded[request.id]
        if (again == null && (!request.pending || request.timedOut(now))) return
        if (!anchoring.add(request.id)) return
        try {
            if (request.id in anchors) return
            // Posted before and not recorded: record it again, never post a second anchor.
            unrecorded[request.id]?.let { return recordAnchor(request, it) }
            // op-12: posted by a Loop that stopped before the store took it, found on the thread by the request's key.
            val key = anchorKey(request)
            val found =
                thread?.let { guarded { AnchorAdoption.find(it, key) } }?.getOrElse {
                    val reason =
                        "cannot look for the comment of approval request ${request.id} of ${request.identifier} on its issue, " +
                            "Loop tries again: ${describe(it)}"
                    // Warned and recorded once per request, as a failed post is, not on every tick.
                    if (request.id !in anchorFailed) warn(reason)
                    return failOnce(request, reason)
                }
            if (found != null) return withContext(NonCancellable) { recordAnchor(request, found) }
            val text = AnchorAdoption.text(redact(anchorText(request, approvers(request.issueId))).trim(), key)
            val posted = guarded { post(request, text) }
            val comment = posted.getOrNull()
            // op-11: a posted anchor is recorded even when the caller is cancelled now, so no tick posts it a second time.
            if (comment != null) return withContext(NonCancellable) { recordAnchor(request, comment) }
            failOnce(request, posted.exceptionOrNull()?.let(::describe) ?: "the tracker gave no id for the comment")
        } finally {
            anchoring -= request.id
        }
    }

    /** Records `comment_anchor_failed` of [request] for [reason], the first time only (op-04, op-12). */
    private suspend fun failOnce(
        request: ApprovalRequest,
        reason: String,
    ) {
        if (request.id in anchorFailed) return
        val data = mapOf(Tracker.REASON to redact(reason).take(REASON_MAX), Comments.REQUEST to request.id)
        // op-11: a failure the store did not keep is recorded again on the next try.
        guarded { record(request, CommentAnchorFailed, data) }
            .onSuccess { anchorFailed += request.id }
            .onFailure {
                warn("cannot record the failed comment of approval request ${request.id} of ${request.identifier}: ${describe(it)}")
            }
    }

    /**
     * Records [comment] as the anchor of [request], and only once the store holds it reads replies after it: an anchor
     * the store lost would be posted again after a restart, so this process keeps it and records it again on each tick.
     */
    private suspend fun recordAnchor(
        request: ApprovalRequest,
        comment: PostedComment,
    ) {
        val data =
            mapOf(
                ApprovalRequestAnchored.REQUEST to request.id,
                Comments.COMMENT_ID to comment.id,
                ApprovalRequestAnchored.COMMENT_AT to comment.at.toString(),
            )
        guarded { record(request, ApprovalRequestAnchored, data) }
            .onSuccess {
                anchors[request.id] = comment
                anchorIssues[request.id] = request.issueId
                unrecorded -= request.id
            }.onFailure {
                unrecorded[request.id] = comment
                warn("cannot record the comment of approval request ${request.id} of ${request.identifier}: ${describe(it)}")
            }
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
        readByWait: Set<String>,
        waiting: Boolean,
    ) {
        val first = pending.first()
        val allowed =
            approvers ?: listOf(
                guarded { thread.tokenOwner() }.getOrElse {
                    return warn("cannot read the tracker token's owner, the default approver, for ${first.identifier}: ${describe(it)}")
                },
            )
        // op-16: a reply follows the anchor of the request it decides, so the thread is read from the earliest anchor on.
        val since = ofIssue.mapNotNull { anchors[it.id] }.minByOrNull { it.at }?.let(CommentAnswers::since)
        val comments =
            guarded { thread.comments(since) }.getOrElse {
                return warn("cannot read the issue comments of ${first.identifier}: ${describe(it)}")
            }
        val anchorIds = ofIssue.mapNotNull { anchors[it.id]?.id }.toSet()
        val now = clock.now()
        // op-11: a request a reply decides leaves this list, so a later remark of the same tick never names it.
        val inTime = pending.filter { !it.timedOut(now) }.toMutableList()
        for (comment in comments) {
            if (comment.byLoop || LoopMarker.carries(comment.text) || comment.id in anchorIds || comment.id in read) continue
            // A wait on the issue read it (op-01, op-03): its answer, its decision or one it refused, never a reply here.
            if (comment.id in readByWait) continue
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
                if ((ignored[subject.id] ?: 0) >= CommentAnswers.MAX_IGNORED) {
                    seen(read, comment.id, now)
                    seen(taken, comment.id, now)
                    continue
                }
                ignore(subject, comment, CommentIgnored.NOT_APPROVER, stranger = true)
                continue
            }
            if (comment.edited) {
                if (!ignore(subject, comment, CommentIgnored.EDITED)) continue
                reply(
                    subject,
                    "Loop did not read comment ${comment.id} by ${comment.author}: it was edited before Loop read it. " + nothing(subject),
                )
                continue
            }
            if (target == null) {
                if (!ignore(subject, comment, CommentIgnored.REMARK)) continue
                reply(subject, "Loop read comment ${comment.id} by ${comment.author} as a remark and did nothing. " + nothing(subject))
                continue
            }
            if (decide(projectId, target, comment, reply)) inTime.removeAll { it.id == target.id }
        }
    }

    /**
     * Answers [request] as [reply], an approval or a denial, says [comment], through [RequestAnswers]. True when the
     * request is no longer pending after it.
     */
    private suspend fun decide(
        projectId: ProjectId,
        request: ApprovalRequest,
        comment: ThreadComment,
        reply: RequestReply,
    ): Boolean {
        val approved = reply is RequestReply.Approve
        // op-11: redacted before it is cut, so a cut never splits a secret the redactor would have found whole.
        val reason =
            (reply as? RequestReply.Deny)?.reason?.let {
                PrintableText.cut(redact(PrintableText.oneLine(it)), ApprovalRequests.REASON_MAX)
            }
        val via = mapOf(Comments.VIA to Comments.VIA_COMMENT, Comments.COMMENT_ID to comment.id)
        val now = clock.now()
        // Read first, so a slow store never lets a second tick of this process read it again.
        seen(read, comment.id, now)
        seen(taken, comment.id, now)
        val outcome =
            guarded {
                answers.answer(projectId, request.id, approved, comment.author, reason, via) { it.issueId == request.issueId }
            }.getOrElse {
                // Nothing was recorded: the reply is read again on the next tick.
                read -= comment.id
                taken -= comment.id
                warn("cannot write the answer of comment ${comment.id} to approval request ${request.id} to the store: ${describe(it)}")
                return false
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
                    if (!ignore(request, comment, CommentIgnored.NOT_WAITING)) return true
                    alreadyAnswered(outcome.request, by)
                }
                ApprovalAnswerOutcome.Unknown -> {
                    if (!ignore(request, comment, CommentIgnored.NOT_WAITING)) return false
                    "Loop found no request ${request.id} to answer for this issue, so $by changed nothing."
                }
            }
        reply(request, text)
        return outcome != ApprovalAnswerOutcome.Unknown
    }

    /** True when GitHub created [comment] after the anchor of [request]. */
    private fun follows(
        comment: ThreadComment,
        request: ApprovalRequest,
    ): Boolean = anchors[request.id]?.let { CommentAnswers.after(comment, it) } ?: false

    /**
     * Marks [comment] read and records it as `comment_ignored` of [request] for [reason], a [stranger]'s counted against
     * the cap. True once the store holds it (op-11): one the store refused is unread again, so the next tick records it
     * and replies, never a reply now that a restart would post again.
     */
    private suspend fun ignore(
        request: ApprovalRequest,
        comment: ThreadComment,
        reason: String,
        stranger: Boolean = false,
    ): Boolean {
        val now = clock.now()
        seen(read, comment.id, now)
        seen(taken, comment.id, now)
        val data =
            mapOf(
                Comments.COMMENT_ID to comment.id,
                Tracker.BY to comment.author,
                Tracker.REASON to reason,
                Comments.REQUEST to request.id,
            )
        val recorded = guarded { record(request, CommentIgnored, data) }
        if (recorded.isFailure) {
            read -= comment.id
            taken -= comment.id
            warn(
                "cannot record comment ${comment.id} of approval request ${request.id} as ignored: ${describe(
                    recorded.exceptionOrNull()!!,
                )}",
            )
            return false
        }
        if (stranger) ignored.merge(request.id, 1) { a, b -> a + b }
        return true
    }

    /** Posts [text] on the issue of [request]; one that fails is posted again on the next ticks, see [REPLY_TRIES]. */
    private suspend fun reply(
        request: ApprovalRequest,
        text: String,
    ) {
        send(Unsent(request, redact(text), tries = 0))
    }

    /** Posts the replies that failed before, in order, each one try more. */
    private suspend fun retryReplies() {
        val due = generateSequence { unsent.poll() }.toList()
        due.forEach { send(it) }
    }

    private suspend fun send(reply: Unsent) {
        reply.tries++
        guarded { post(reply.request, reply.text) }.onFailure {
            val again = reply.tries < REPLY_TRIES
            if (again) unsent += reply
            val then = if (again) "posted again on the next tick" else "given up after $REPLY_TRIES tries"
            warn("cannot post the reply about approval request ${reply.request.id} of ${reply.request.identifier}, $then: ${describe(it)}")
        }
    }

    /**
     * Takes in what the store holds of the channel: the anchors, the failed anchors, the replies read and recorded, and
     * the comments a wait took as its answer, approval or send back (op-11), so none is read here once the wait ends.
     */
    private fun learn(events: List<RecordedEvent>) {
        val now = clock.now()
        val counts = mutableMapOf<String, Int>()
        for (event in events) {
            when (event.kind) {
                ApprovalRequestAnchored.name -> {
                    val request = event.data[ApprovalRequestAnchored.REQUEST] ?: continue
                    val id = event.data[Comments.COMMENT_ID] ?: continue
                    val at =
                        event.data[ApprovalRequestAnchored.COMMENT_AT]?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: continue
                    anchors.putIfAbsent(request, PostedComment(id, at))
                    event.issueId?.let { anchorIssues.putIfAbsent(request, it) }
                }
                CommentAnchorFailed.name -> event.data[Comments.REQUEST]?.let(anchorFailed::add)
                CommentIgnored.name -> {
                    // One with no request is a comment a wait read (op-01, op-03): never read here either.
                    event.data[Comments.COMMENT_ID]?.let { seen(read, it, now) }
                    val request = event.data[Comments.REQUEST] ?: continue
                    event.data[Comments.COMMENT_ID]?.let { seen(taken, it, now) }
                    if (event.data[Tracker.REASON] != CommentIgnored.NOT_APPROVER) continue
                    counts[request] = (counts[request] ?: 0) + 1
                }
                ApprovalRequestAnswered.name ->
                    event.data[Comments.COMMENT_ID]?.let {
                        seen(read, it, now)
                        seen(taken, it, now)
                    }
                QuestionAnswered.name, ApprovalGiven.name, SentBack.name -> event.data[Comments.COMMENT_ID]?.let { seen(read, it, now) }
            }
        }
        counts.forEach { (request, count) -> ignored.merge(request, count) { a, b -> maxOf(a, b) } }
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
        /** The event kinds the channel reads: the requests', its own, and the decisions a wait took from a comment (op-11). */
        val KINDS: Set<String> =
            ApprovalLog.KINDS +
                setOf(
                    ApprovalRequestAnchored.name,
                    CommentIgnored.name,
                    CommentAnchorFailed.name,
                    QuestionAnswered.name,
                    ApprovalGiven.name,
                    SentBack.name,
                )

        private val REQUEST_ID = Regex("[0-9a-fA-F]{8}")

        private val WORD = Regex("""[\p{L}\p{N}]+""")

        /** True when [token] has the shape of a request id, 8 hex characters ([ApprovalRequests.randomId]). */
        fun isRequestId(token: String): Boolean = REQUEST_ID.matches(token)

        private val NEAR_ID = Regex("[0-9a-fA-F]{6,10}")

        /**
         * True when [token], the id of an exact approval or denial, may be a request id mistyped (op-11): 6 to 10 hex
         * characters, a digit among them, so `loop: approve 3f9a1c2` is never read by a wait as the approval of its result,
         * and `loop: approve facade` still is. 8 hex characters always are.
         */
        fun looksLikeId(token: String): Boolean = isRequestId(token) || (NEAR_ID.matches(token) && token.any(Char::isDigit))

        /**
         * The words of the shape of a request id in [text], a comment addressed to Loop, whatever its first word (op-11):
         * `loop: approve <id>.`, `loop: approved <id>`, `loop: lgtm <id>`, `loop: deny <id>, reason`, or a reply followed
         * by a signature or a quoted block. Punctuation and backticks around a word are no part of it. None for a comment
         * not addressed to Loop.
         */
        fun named(text: String): List<String> {
            val said = CommentAnswers.addressed(text) ?: return emptyList()
            return WORD
                .findAll(said)
                .map { it.value }
                .filter(::isRequestId)
                .distinct()
                .toList()
        }

        /** The key of the anchor of [request] (op-12), `r.<id>`, which its marker carries, any other character a `_`. */
        fun anchorKey(request: ApprovalRequest): String = "r.${request.id.replace(NOT_KEY, "_")}"

        private val NOT_KEY = Regex("[^A-Za-z0-9._:-]")

        /** How long past its deadline a request nobody dismissed is still read: a reply then is a dismissal. */
        val STALE_AFTER: Duration = 6.hours

        /** The most posts of one reply, the first included. */
        const val REPLY_TRIES = 3

        private const val REASON_MAX = 500

        /**
         * The anchor of [request], as Loop posts it on its issue: the request id, the action, the two replies that decide
         * it, the deadline, then the agent's reason. What the agent supplied is one printable line, the reason cut, as the
         * notice shows it, and set in a code span ([inert]), so no markdown, HTML, link or mention of it renders: a reason
         * cannot hide Loop's replies or show other ones. The replies come before the reason all the same, and so does the
         * line that mentions [approvers] when they are written (op-07). When the guard advised deny (m5-42), its advice
         * follows the reason, a printable line in a code span too (op-11), as the notice shows it.
         */
        fun anchorText(
            request: ApprovalRequest,
            approvers: List<String>? = null,
        ): String =
            "Approval request ${request.id}: the agent asks for ${what(request)}.\n\n" +
                "To approve, reply with exactly `$PREFIX approve ${request.id}`. To deny, reply with `$PREFIX deny ${request.id}`, " +
                "followed by your reason if you want. Any other reply decides nothing.\n\n" +
                "Deadline: ${request.deadline}, ${request.timeoutMinutes} minutes after the request, on Loop's clock. " +
                "With no answer by then the request is denied.\n\n" +
                ApproverMentions.line(approvers)?.let { "$it\n\n" }.orEmpty() +
                "The agent's reason, as it wrote it: ${inert(shown(request.reason))}" +
                request.advice?.let { "\n\nThe guard's advice: ${inert(shown(it))}" }.orEmpty()

        /**
         * The reply to [by], a comment that names [request], already answered: by whom it was approved or denied, or that
         * it was denied when its deadline passed with no answer (op-11).
         */
        internal fun alreadyAnswered(
            request: ApprovalRequest,
            by: String,
        ): String {
            val answer = request.answer
            if (answer == null) {
                return "Request ${request.id} had no answer in ${request.timeoutMinutes} minutes, so it was already denied, " +
                    "and $by changed nothing."
            }
            val was = if (answer.approved) "approved" else "denied"
            return "Request ${request.id} was already $was by ${answer.by}, so $by changed nothing."
        }

        private const val PREFIX = CommentAnswers.PREFIX

        /** The action of [request] as a human reads it, one printable line, the agent's part in a code span. */
        private fun what(request: ApprovalRequest): String = "${request.kind.wire} ${inert(PrintableText.oneLine(request.shownAction))}"

        /**
         * [line], one printable line the agent wrote, as a GitHub code span, which renders its text as it is: each
         * backtick, which could end the span, becomes a quote. A blank line is said to be none.
         */
        internal fun inert(line: String): String {
            val text = line.replace('`', '\'')
            return if (text.isBlank()) "none" else "` $text `"
        }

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
                ApprovalKind.Host ->
                    "When an attempt runs in the sandbox, its network proxy lets it reach the host. " +
                        "The host stays approved for this issue until it is delivered or closed."
                ApprovalKind.Command -> "Loop runs the command in the attempt's workspace when the agent asks again."
            }

        private fun nothingDone(kind: ApprovalKind): String =
            when (kind) {
                ApprovalKind.Host -> "no host is added."
                ApprovalKind.Command -> "no command runs."
            }
    }
}
