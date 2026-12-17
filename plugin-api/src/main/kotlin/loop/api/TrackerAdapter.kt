package loop.api

import kotlin.time.Instant

/**
 * Reads and moves issues in one tracker. Every call returns a [Result] whose
 * failure is a [TrackerError]; implementations do not throw for expected failures.
 * [updateLabels] is optional: a tracker without labels keeps its default, which fails
 * with [TrackerError.Unsupported]. [completeIssue] is optional too: its default returns the issue unchanged.
 * [createIssue] is optional like [updateLabels] (m4-33): its default fails with [TrackerError.Unsupported].
 *
 * The core writes through the versions of [moveIssue] and [addComment] that take the current [Issue] (m4-14, spec 11
 * and 17.5): a tracker whose writes need a provider id beyond [Issue.id], such as a project item id, reads it from
 * [Issue.nativeRef]. Their defaults call the id versions, so a tracker that writes by id overrides only those.
 */
public interface TrackerAdapter {
    /** Every state this tracker defines, in the tracker's own spelling. */
    public val definedStates: List<String>

    /** Issues in any of [states]. Malformed issues are skipped, not failed. */
    public suspend fun fetchIssuesByStates(states: List<String>): Result<List<Issue>>

    /** Issues with the given ids. A malformed issue among them fails the call. */
    public suspend fun fetchIssuesByIds(ids: List<String>): Result<List<Issue>>

    /** Moves the issue [issueId] to [toState], which must be in [definedStates]. */
    public suspend fun moveIssue(
        issueId: String,
        toState: String,
    ): Result<Unit>

    /**
     * Appends [comment] to the issue [issueId]. Fails with [TrackerError.NotFound] when
     * there is no such issue, [TrackerError.Malformed] when the issue cannot be read, and
     * [TrackerError.BlankComment] when the text is blank. The text is written as given:
     * redaction is the caller's job. The posted comment's id and the tracker's own creation time (op-01), null for a
     * tracker that gives none, such as the files tracker.
     */
    public suspend fun addComment(
        issueId: String,
        comment: IssueComment,
    ): Result<PostedComment?>

    /**
     * Moves the current [issue] to [toState], like the id version, which the default calls with [Issue.id]. The
     * [issue] is the one the core holds, its [Issue.nativeRef] included, with the tracker's own id (m4-14).
     */
    public suspend fun moveIssue(
        issue: Issue,
        toState: String,
    ): Result<Unit> = moveIssue(issue.id, toState)

    /**
     * Appends [comment] to the current [issue], like the id version, which the default calls with [Issue.id]. The
     * [issue] is the one the core holds, its [Issue.nativeRef] included, with the tracker's own id (m4-14).
     */
    public suspend fun addComment(
        issue: Issue,
        comment: IssueComment,
    ): Result<PostedComment?> = addComment(issue.id, comment)

    /**
     * The comment thread of the issue [issueId] (op-01), which the comment channel reads, or null when this tracker has
     * none, the default: only a tracker that gives every comment an id and its own creation time can tell a comment
     * written after Loop's from one written before, so the channel reads no other tracker.
     */
    public fun commentThread(issueId: String): CommentThread? = null

    /**
     * Completes [issue] just before a prompt is rendered (bl-06): a tracker that keeps what the agent must see
     * outside the issue it lists, such as GitHub comments, adds it to the returned issue, for example to its
     * [Issue.description]. It is called once per dispatch, where a failure means the prompt cannot be rendered
     * with all of it, so the attempt does not start. It is called again at each rotation of the agent session,
     * after the old session's [AgentSession.stop] with its usage callback, on the issue read again by id
     * (bl-132): there a failure starts the new session anyway, with the issue as the turn end read it (bl-152).
     * The default returns [issue] unchanged, for a tracker whose issue is already complete, like the files
     * tracker whose comments are part of the body.
     */
    public suspend fun completeIssue(issue: Issue): Result<Issue> = Result.success(issue)

    /**
     * Adds the labels [add] to the issue [issueId] and removes the labels [remove] in one write
     * (m2-11). Labels are compared trimmed and case insensitively, like the normalized
     * [Issue.labels]: a label already there is not added twice, a label not there is not an error,
     * and a blank one is ignored. Fails with [TrackerError.NotFound] when there is no such issue,
     * [TrackerError.Malformed] when the issue cannot be read, and [TrackerError.Unsupported] when the
     * tracker has no label write.
     */
    public suspend fun updateLabels(
        issueId: String,
        add: List<String> = emptyList(),
        remove: List<String> = emptyList(),
    ): Result<Unit> = Result.failure(TrackerError.Unsupported("labels"))

    /**
     * Creates an issue with [title], the [body] as its description and the [labels], in the tracker's first active
     * state or its equivalent, such as an `open` GitHub issue (m4-33, a follow up filed by an agent). Returns the new
     * issue as a read by id would give it, with the id the tracker gave it. Fails with [TrackerError.Rejected] when
     * the title is blank, with nothing written, and with [TrackerError.Unsupported] when the tracker cannot create
     * issues, the default.
     */
    public suspend fun createIssue(
        title: String,
        body: String,
        labels: List<String>,
    ): Result<Issue> = Result.failure(TrackerError.Unsupported("issues"))
}

/** A comment on an issue: who wrote it, when, and the [text] as final, already redacted. */
public data class IssueComment(
    public val author: String,
    public val at: Instant,
    public val text: String,
)

/**
 * A comment a tracker posted (op-01): its [id] in the tracker and when the tracker created it, [at], on the tracker's own
 * clock, never the host's.
 */
public data class PostedComment(
    public val id: String,
    public val at: Instant,
)

/**
 * One comment of an issue's thread as the tracker returns it (op-01): its [id], its [author]'s login, when the tracker
 * created it ([createdAt]) and last updated it ([updatedAt]), both on the tracker's clock, and its [text] as written.
 * [byLoop] is true when this process posted it.
 */
public data class ThreadComment(
    public val id: String,
    public val author: String,
    public val createdAt: Instant,
    public val updatedAt: Instant,
    public val text: String,
    public val byLoop: Boolean = false,
) {
    /** True when the comment was changed after it was created. */
    public val edited: Boolean get() = updatedAt != createdAt
}

/** The comment thread of one issue (op-01), which the comment channel reads. */
public interface CommentThread {
    /** Every comment of the issue, oldest first. */
    public suspend fun comments(): Result<List<ThreadComment>>

    /**
     * The comments of the issue, oldest first, that the tracker changed at or after [since], every comment when [since] is
     * null (op-16). A hint that spares a long thread: the list may hold older comments too, so a reader still compares
     * each with its anchor. The default reads every comment.
     */
    public suspend fun comments(since: Instant?): Result<List<ThreadComment>> = comments()

    /**
     * The host the ids of this thread's comments belong to, such as `api.github.com`, or null for the tracker's own
     * (op-16). Two threads of different origins number their comments apart, so the same id names two comments.
     */
    public val origin: String? get() = null

    /** The login of the account whose token the tracker writes with, the default approver (op-01). */
    public suspend fun tokenOwner(): Result<String>

    /**
     * True when the tracker posts as a bot of its own, a GitHub App (op-07), whose comments then mention the approvers
     * so GitHub notifies them. False by default: a comment posted with a person's token mentions no one.
     */
    public val postsAsBot: Boolean get() = false

    /**
     * The login Loop's own comments are written by (op-12): the token's owner by default, the GitHub App's own bot login
     * when the tracker posts as one, so a lost anchor is adopted only when Loop wrote it, never when another App did.
     */
    public suspend fun author(): Result<String> = tokenOwner()
}

/**
 * Loop's marker (op-01): a hidden HTML comment the tracker adapter appends to every comment it posts, so the comment
 * channel never reads a comment that carries it, even one a Loop on another machine posted with the same token.
 */
public object LoopMarker {
    /** The marker, as it ends a comment. */
    public const val TEXT: String = "<!-- loop:posted -->"

    /**
     * [text] ending with the marker as its own last line (op-11): appended unless [text] already ends with it, so a text
     * that only quotes the marker gets it too.
     */
    public fun mark(text: String): String = if (carries(text)) text else "$text\n\n$TEXT"

    /**
     * True when the last line of [text] that is not blank is the marker, unquoted (op-11), or the marker of an anchor
     * ([anchored]). A reply that quotes a comment of Loop, `> <!-- loop:posted -->`, or names the marker inside a line,
     * is a human's.
     */
    public fun carries(text: String): Boolean {
        val last = lastLine(text) ?: return false
        return last == TEXT || ANCHORED.matches(last)
    }

    /**
     * The marker of the anchor of one wait or request (op-12), [key] its key, such as `r.0a1b2c3d`: the marker with the
     * key inside it, so a Loop that lost the id of an anchor it posted finds it again on the thread instead of posting a
     * second one. Letters, digits, `.`, `_`, `:` and `-` only.
     */
    public fun anchored(key: String): String {
        require(KEY.matches(key)) { "an anchor key holds only letters, digits, '.', '_', ':' and '-': $key" }
        return "<!-- loop:posted anchor=$key -->"
    }

    /** The key of the anchor marker ([anchored]) that ends [text], null when it ends with another line (op-12). */
    public fun anchorOf(text: String): String? = lastLine(text)?.let { ANCHORED.matchEntire(it)?.groupValues?.get(1) }

    private val KEY = Regex("[A-Za-z0-9._:-]+")
    private val ANCHORED = Regex("<!-- loop:posted anchor=([A-Za-z0-9._:-]+) -->")

    private fun lastLine(text: String): String? = text.lines().lastOrNull { it.isNotBlank() }?.trim()
}

/** Why a tracker call failed. */
public sealed class TrackerError(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /** [state] is not one of the tracker's [definedStates]. */
    public class UndefinedState(
        public val state: String,
        public val definedStates: List<String>,
    ) : TrackerError("\"$state\" is not a state of the tracker. Valid states: ${definedStates.joinToString()}")

    /** No issue with [issueId] in the tracker. */
    public class NotFound(
        public val issueId: String,
    ) : TrackerError("No issue \"$issueId\" in the tracker")

    /** The issue at [source] cannot be read into an [Issue]. */
    public class Malformed(
        public val source: String,
        cause: Throwable? = null,
    ) : TrackerError("Malformed issue at $source", cause)

    /** The comment text has nothing in it once trimmed. */
    public class BlankComment : TrackerError("The comment is empty")

    /** The tracker does not implement the optional write [operation]. */
    public class Unsupported(
        public val operation: String,
    ) : TrackerError("The tracker does not support writing $operation")

    /**
     * The tracker refused a write before sending it (m2-23), such as a comment over the provider's length limit;
     * the message says why and what was not written. No request is made.
     */
    public class Rejected(
        detail: String,
    ) : TrackerError(detail)

    /** The provider answered a request with the non success HTTP [status] (spec 11.4 `tracker_status`). */
    public class Status(
        public val status: Int,
        detail: String,
    ) : TrackerError("The tracker answered $status: $detail")

    /**
     * The provider refused a request for its rate limit (spec 11.4 `tracker_rate_limited`). [retryAt] is when
     * requests may start again, null when the provider did not say.
     */
    public class RateLimited(
        public val retryAt: Instant?,
    ) : TrackerError("The tracker rate limit is exhausted" + (retryAt?.let { ", requests resume at $it" } ?: ""))

    /** A paged read could not be completed consistently (spec 11.4 `tracker_pagination`). */
    public class Pagination(
        detail: String,
    ) : TrackerError("The tracker pages are inconsistent: $detail")

    /** The tracker could not be reached or read. */
    public class Unavailable(
        cause: Throwable,
    ) : TrackerError(cause.message ?: "Tracker unavailable", cause)
}
