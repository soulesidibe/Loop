package loop.core.broker

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import loop.api.EventSink
import loop.api.Redactor
import loop.api.SessionId
import loop.api.TurnId
import loop.core.events.EventDefinition
import loop.core.events.IssueCommentRequested
import loop.core.events.IssueMoveRequested
import loop.core.events.ResultRequested
import loop.core.events.Results
import loop.core.events.Tracker
import loop.core.orchestrator.ToolRequest
import loop.core.orchestrator.ToolRequestQueue
import loop.core.verify.ResultFile
import loop.core.verify.SubmittedResult
import java.nio.file.NoSuchFileException
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

/**
 * The server side of the queued tools (m5-15): `move`, `comment` and `submit_result`, sent by `loop tool` over the
 * broker's socket instead of written by the tool process in the store and the attempt directory itself.
 *
 * The attempt, and so the issue, the project and the attempt directory, come from the request's token through
 * [grantOf], never from a field of the request: a token [grantOf] does not know, never given or revoked when its
 * attempt ended, is refused with exit 5 and queues nothing. A request is then checked like `loop tool` checks it (a
 * state the issue's tracker defines, a comment that is not empty once redacted and trimmed, a valid result of at most
 * 1 MiB), queued in the grant's attempt directory, where the drain takes it when the turn ends, and recorded through
 * [sink] as `issue_move_requested`, `issue_comment_requested` or `result_requested`, the events the tool process
 * recorded before. A failed record still queues the request and says so in the reply's warning.
 */
class ToolBroker(
    private val grantOf: suspend (String) -> AttemptGrant?,
    private val sink: EventSink,
    /** The run's redactor, applied to a comment before it is queued. */
    private val redactor: Redactor,
    private val clock: Clock,
    private val io: CoroutineContext = Dispatchers.IO,
) {
    /** Answers one protocol [line], always with one reply line. */
    suspend fun answer(line: String): String {
        val request =
            try {
                brokerJson.decodeFromString(BrokerRequest.serializer(), line)
            } catch (e: IllegalArgumentException) {
                return encodeReply(BrokerReply.refused(NOT_A_REQUEST, BrokerReply.EXIT_REJECTED_ARGUMENT))
            }
        return encodeReply(handle(request))
    }

    suspend fun handle(request: BrokerRequest): BrokerReply {
        val grant = grantOf(request.token) ?: return BrokerReply.refused(NOT_LIVE, BrokerReply.EXIT_NOT_LIVE)
        request.expectIssueIds?.let { expected ->
            if (grant.issueId !in expected) return otherIssue(grant, request)
        }
        return when (request.tool) {
            BrokerTools.MOVE -> move(grant, request)
            BrokerTools.COMMENT -> comment(grant, request)
            BrokerTools.SUBMIT_RESULT -> submit(grant, request)
            else ->
                BrokerReply.refused(
                    "the broker serves no tool \"${request.tool.take(
                        TOOL_NAME_MAX,
                    )}\", only ${BrokerTools.ALL.joinToString(", ")}. $NOTHING_QUEUED",
                    BrokerReply.EXIT_REJECTED_ARGUMENT,
                )
        }
    }

    private suspend fun move(
        grant: AttemptGrant,
        request: BrokerRequest,
    ): BrokerReply {
        val state = request.state ?: return missing("state")
        if (state !in grant.definedStates) {
            return BrokerReply.refused(
                "\"${redactor.redact(state.take(STATE_MAX))}\" is not a state of the issue's tracker. " +
                    "Valid states: ${grant.definedStates.joinToString(", ")}. $NOTHING_QUEUED",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        return queue(grant, request, ToolRequest.Move(state), IssueMoveRequested, mapOf(Tracker.TO to state)) {
            BrokerReply(ok = true, issue = grant.issueIdentifier)
        }
    }

    private suspend fun comment(
        grant: AttemptGrant,
        request: BrokerRequest,
    ): BrokerReply {
        val text = request.text ?: return missing("text")
        val written = redactor.redact(text).trim()
        if (written.isEmpty()) return BrokerReply.refused("the comment is empty. $NOTHING_QUEUED", BrokerReply.EXIT_REJECTED_ARGUMENT)
        val chars = written.length
        return queue(grant, request, ToolRequest.Comment(written), IssueCommentRequested, mapOf(Tracker.CHARS to chars.toString())) {
            BrokerReply(ok = true, issue = grant.issueIdentifier, chars = chars)
        }
    }

    private suspend fun submit(
        grant: AttemptGrant,
        request: BrokerRequest,
    ): BrokerReply {
        val text = request.result ?: return missing("result")
        if (text.toByteArray().size > ResultFile.MAX_BYTES) {
            return BrokerReply.refused("the result is larger than 1 MiB. $NOTHING_QUEUED", BrokerReply.EXIT_REJECTED_ARGUMENT)
        }
        val result =
            SubmittedResult.parse(text).getOrElse { error ->
                return BrokerReply.refused(
                    "the result is invalid: ${error.message}. Fix it and call submit_result again. $NOTHING_QUEUED",
                    BrokerReply.EXIT_REJECTED_ARGUMENT,
                )
            }
        val status = result.status.value
        return queue(grant, request, ToolRequest.Result(text), ResultRequested, mapOf(Results.STATUS to status)) {
            BrokerReply(ok = true, issue = grant.issueIdentifier, status = status)
        }
    }

    /** Queues [toolRequest] in the grant's attempt directory, records [definition] with [data], then answers [ok]. */
    private suspend fun queue(
        grant: AttemptGrant,
        request: BrokerRequest,
        toolRequest: ToolRequest,
        definition: EventDefinition,
        data: Map<String, String>,
        ok: () -> BrokerReply,
    ): BrokerReply {
        try {
            withContext(io) { ToolRequestQueue(grant.attemptDir).enqueue(toolRequest) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NoSuchFileException) {
            return BrokerReply.refused(
                "attempt ${grant.attemptId.value.take(SHORT_ID)} is not live (its attempt directory is gone). $NOTHING_QUEUED",
                BrokerReply.EXIT_NOT_LIVE,
            )
        } catch (e: Exception) {
            return BrokerReply.refused(
                "cannot queue the ${toolRequest.kind} of ${grant.issueIdentifier}: ${describe(e)}. $NOTHING_QUEUED",
                BrokerReply.EXIT_FAILURE,
            )
        }
        val event =
            definition.event(
                ts = clock.now(),
                projectId = grant.projectId,
                data = data,
                runId = grant.runId,
                issueId = grant.issueId,
                issueIdentifier = grant.issueIdentifier,
                attemptId = grant.attemptId,
                sessionId = request.sessionId?.takeIf(::isLabel)?.let(::SessionId),
                turnId = request.turnId?.takeIf(::isLabel)?.let(::TurnId),
            )
        val failure =
            try {
                sink.record(event).exceptionOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
        val reply = ok()
        return if (failure == null) reply else reply.copy(warning = "the store did not record it: ${describe(failure)}")
    }

    /** The refusal of a request whose client takes its issue for another one than the token's (m5-15). */
    private fun otherIssue(
        grant: AttemptGrant,
        request: BrokerRequest,
    ): BrokerReply {
        val expected = (request.expectIssue ?: request.expectIssueIds?.firstOrNull()).orEmpty().take(LABEL_MAX)
        return BrokerReply.refused(
            "attempt ${grant.attemptId.value.take(SHORT_ID)} belongs to issue ${grant.issueIdentifier}, " +
                "not ${redactor.redact(expected)}. $NOTHING_QUEUED",
            BrokerReply.EXIT_NOT_LIVE,
        )
    }

    private fun missing(field: String): BrokerReply =
        BrokerReply.refused("$field is required, a string. $NOTHING_QUEUED", BrokerReply.EXIT_REJECTED_ARGUMENT)

    private fun describe(error: Throwable): String =
        redactor.redact((error.message ?: error::class.simpleName ?: "unknown error").trimEnd('.'))

    /** A session or turn id the event can carry: short, letters, digits, `-` and `_` only. */
    private fun isLabel(value: String): Boolean =
        value.length <= LABEL_MAX && value.isNotEmpty() && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    private companion object {
        const val NOTHING_QUEUED = "Nothing queued."
        const val NOT_A_REQUEST = "the request is not a broker request. $NOTHING_QUEUED"
        const val NOT_LIVE =
            "the token is not one of a live attempt: the attempt ended, or the token is not one Loop gave. $NOTHING_QUEUED"
        const val SHORT_ID = 8
        const val TOOL_NAME_MAX = 40
        const val STATE_MAX = 80
        const val LABEL_MAX = 128
    }
}
