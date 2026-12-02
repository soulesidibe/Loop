package loop.core.approvals

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.AttemptId
import loop.api.DenyEntry
import loop.api.EventSink
import loop.api.HumanTouch
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.HumanTouched
import loop.core.events.PolicyDenied
import java.security.SecureRandom
import java.util.HexFormat
import kotlin.time.Clock

/**
 * Which deny list entry an action matches (m5-30), its id, null when it matches none. `loop run` gives the runners'
 * matcher, the one every runner states its policy with, so a request is refused exactly where a call would be denied.
 */
fun interface DeniedAction {
    fun idOf(
        entries: List<DenyEntry>,
        action: String,
    ): String?
}

/**
 * The attempt that asks (m5-30), as the broker's grant knows it: its ids, its [runner] kind, which a `policy_denied`
 * names, and from the workflow it started with the [commands] of `approvals.commands` and the [deny] list.
 */
data class ApprovalAttempt(
    val projectId: ProjectId,
    val runId: RunId,
    val issueId: String,
    val identifier: String,
    val attemptId: AttemptId,
    val runner: String,
    val commands: List<String>,
    val deny: List<DenyEntry>,
)

/** One answer to `request_approval`: its JSON text, the one the agent reads, and the error code of a structured failure. */
data class ApprovalReply(
    val json: String,
    val error: String? = null,
)

/** What an operator's answer did (m5-30). */
sealed interface ApprovalAnswerOutcome {
    /** The answer is recorded; [touchFailure] says why its `human_touch` was not, null when it was. */
    data class Answered(
        val request: ApprovalRequest,
        val touchFailure: Throwable? = null,
    ) : ApprovalAnswerOutcome

    /** The request was answered before, and that first answer stands: nothing changed. */
    data class AlreadyAnswered(
        val request: ApprovalRequest,
    ) : ApprovalAnswerOutcome

    /** No request of that id for that issue: nothing changed. */
    data object Unknown : ApprovalAnswerOutcome
}

/**
 * Approvals in the middle of a run, the request and the human side (m5-30, stories 161 and 162): an agent asks with
 * `request_approval(action, reason)`, served by the broker of `loop run` and answered inside the turn, never queued,
 * and an operator answers with `loop approve <issue> --request <id>` or `loop deny <issue> --request <id> [reason]`.
 *
 * The requests are the store's events ([ApprovalLog]), read through [history], so a restart keeps them. A request:
 *
 * 1. An action on the deny list ([denied], the attempt's list) is refused at once, `deny_list`, and recorded as a
 *    `policy_denied` of the attempt's runner: no approval lifts it.
 * 2. The action must be a command of `approvals.commands`, its blanks collapsed, or else a network host, a name with
 *    an optional port, asked for the rest of the attempt. Anything else is `not_askable`.
 * 3. The same action asked again in the same attempt is the same request, a poll: it answers `pending` until a human
 *    answered it, then `approved` or `denied`, and records nothing.
 * 4. A new one past [MAX_PER_ATTEMPT] in the attempt is `too_many_approvals`. Otherwise it is recorded as
 *    `approval_requested_mid_run`, the human is told through [notify], once, and it answers `pending`.
 *
 * An approved host or command is not acted on yet: the proxy adds hosts (m5-33) and Loop runs commands (m5-31), and the
 * answer says so. A request is not a human touch until it is answered: an answer records `approval_request_answered`,
 * then a `human_touch` of `approve` or `deny`.
 */
class ApprovalRequests(
    private val history: suspend (ProjectId) -> Result<List<RecordedEvent>>,
    private val sink: EventSink,
    private val clock: Clock,
    private val denied: DeniedAction,
    private val notify: suspend (ApprovalRequest) -> Unit = {},
    private val newId: () -> String = ::randomId,
) {
    /** Held while a request counts and records, so two at once cannot both pass the bound. */
    private val serial = Mutex()

    /** One `request_approval` of [action] for [reason] by [attempt], both already redacted. */
    suspend fun request(
        attempt: ApprovalAttempt,
        action: String,
        reason: String,
    ): ApprovalReply {
        val asked = ApprovalsConfig.collapse(action)
        if (asked.isEmpty()) return failure("invalid", "The action is empty. Name the host or the command you need approved.")
        if (asked.length > ACTION_MAX) return failure("invalid", "The action is longer than $ACTION_MAX characters.")
        val why = reason.trim().take(REASON_MAX)
        if (why.isEmpty()) return failure("invalid", "The reason is empty. Say why your issue needs $asked.")
        denied.idOf(attempt.deny, asked)?.let { id -> return refusedByDenyList(attempt, asked, id) }
        val (kind, wanted) = askable(attempt, asked) ?: return notAskable(attempt, asked)
        return serial.withLock {
            val events = history(attempt.projectId).getOrElse { return@withLock storeFailure(it) }
            val mine = ApprovalLog.requests(events).filter { it.attemptId == attempt.attemptId }
            mine.firstOrNull { it.kind == kind && it.action == wanted }?.let { return@withLock answerOf(it) }
            if (mine.size >= MAX_PER_ATTEMPT) return@withLock tooMany()
            val ids = events.mapNotNull { it.data[ApprovalRequestedMidRun.REQUEST] }.toSet()
            val id = generateSequence { newId() }.first { it !in ids }
            val request =
                ApprovalRequest(
                    id = id,
                    projectId = attempt.projectId,
                    runId = attempt.runId,
                    issueId = attempt.issueId,
                    identifier = attempt.identifier,
                    attemptId = attempt.attemptId,
                    kind = kind,
                    action = wanted,
                    reason = why,
                    at = clock.now(),
                )
            record(requested(request))?.let { return@withLock storeFailure(it) }
            try {
                notify(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The request stands and `loop status` lists it: a notice that failed changes nothing for the agent.
            }
            answerOf(request)
        }
    }

    /**
     * Answers the request [requestId] of [projectId], [approved] or denied, as [by], with the [reason] of a denial,
     * when [belongs] holds for it, the issue the operator named. A failure is a store that could not be read or did
     * not record the answer.
     */
    suspend fun answer(
        projectId: ProjectId,
        requestId: String,
        approved: Boolean,
        by: String,
        reason: String?,
        belongs: (ApprovalRequest) -> Boolean,
    ): Result<ApprovalAnswerOutcome> {
        val events = history(projectId).getOrElse { return Result.failure(it) }
        val request =
            ApprovalLog.requests(events).firstOrNull { it.id == requestId && belongs(it) }
                ?: return Result.success(ApprovalAnswerOutcome.Unknown)
        if (!request.pending) return Result.success(ApprovalAnswerOutcome.AlreadyAnswered(request))
        val now = clock.now()
        val said = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(REASON_MAX)
        val data =
            buildMap {
                put(ApprovalRequestAnswered.REQUEST, request.id)
                put(ApprovalRequestAnswered.ANSWER, if (approved) ApprovalRequestAnswered.APPROVED else ApprovalRequestAnswered.DENIED)
                put(ApprovalRequestAnswered.BY, by)
                said?.let { put(ApprovalRequestAnswered.REASON, it) }
            }
        record(
            event(request, ApprovalRequestAnswered.event(ts = now, projectId = projectId, data = data)),
        )?.let { return Result.failure(it) }
        // An answer is a human touch, counted by the next ledger row of the issue (m2-19); the request was not.
        val touch = HumanTouched.event(ts = now, projectId = projectId, data = mapOf(HumanTouched.TOUCH to touchOf(approved)))
        val touchFailure = record(event(request, touch))
        val answered = request.copy(answer = ApprovalAnswer(approved, by, said, now))
        return Result.success(ApprovalAnswerOutcome.Answered(answered, touchFailure))
    }

    /** [action] as a request may ask it, with its kind: a command of the attempt's list first, else a host. */
    private fun askable(
        attempt: ApprovalAttempt,
        action: String,
    ): Pair<ApprovalKind, String>? {
        if (attempt.commands.any { ApprovalsConfig.collapse(it) == action }) return ApprovalKind.Command to action
        if (action.length <= HOST_MAX && HOST.matches(action)) return ApprovalKind.Host to action.lowercase()
        return null
    }

    private suspend fun refusedByDenyList(
        attempt: ApprovalAttempt,
        action: String,
        id: String,
    ): ApprovalReply {
        val event =
            PolicyDenied.event(
                ts = clock.now(),
                projectId = attempt.projectId,
                data = PolicyDenied.data(attempt.runner, id, action),
                runId = attempt.runId,
                issueId = attempt.issueId,
                issueIdentifier = attempt.identifier,
                attemptId = attempt.attemptId,
            )
        record(event)
        return failure(
            "deny_list",
            "$action matches the deny list entry $id, which no approval can lift. Loop recorded it as a policy denial. " +
                "Do not try it another way: go on without it.",
            "entry" to id,
        )
    }

    private fun notAskable(
        attempt: ApprovalAttempt,
        action: String,
    ): ApprovalReply {
        val commands =
            if (attempt.commands.isEmpty()) {
                "The workflow lists no command under approvals.commands, so only a host can be asked for."
            } else {
                "The commands that can be asked for are: ${attempt.commands.joinToString("; ")}."
            }
        return failure(
            "not_askable",
            "\"$action\" is neither a network host nor a command of the workflow's approvals.commands, so no one can approve " +
                "it. Ask for a host name, such as registry.npmjs.org or a host with its port. $commands",
        )
    }

    private fun tooMany(): ApprovalReply =
        failure(
            "too_many_approvals",
            "You already asked for $MAX_PER_ATTEMPT approvals in this attempt, and Loop takes at most $MAX_PER_ATTEMPT per " +
                "attempt. Call request_approval again with one of those actions to get its answer, or go on without it.",
        )

    private fun storeFailure(error: Throwable): ApprovalReply {
        val reason = (error.message ?: error::class.simpleName ?: "unknown error").trimEnd('.')
        return failure("store", "The store could not keep the request: $reason. Nothing was asked; call again.")
    }

    /** The answer the agent gets for [request] as it stands: pending, approved or denied. */
    private fun answerOf(request: ApprovalRequest): ApprovalReply {
        val what = "${request.kind.wire} ${request.action}"
        val answer = request.answer
        val (status, message) =
            when {
                answer == null ->
                    STATUS_PENDING to
                        "A human was asked to approve $what, request ${request.id}. Nothing is done until they answer. " +
                        "Go on with the rest of your work, then call request_approval again later with the same action to " +
                        "get the answer."
                answer.approved ->
                    STATUS_APPROVED to "${answer.by} approved $what, request ${request.id}. ${notActedOn(request.kind)}"
                else -> {
                    val reason = answer.reason?.let { ": $it" }.orEmpty()
                    STATUS_DENIED to
                        "${answer.by} denied $what, request ${request.id}$reason. Do not try it another way: go on without it, " +
                        "or end with needs_info if your issue cannot be done without it."
                }
            }
        return ApprovalReply(
            json(
                status,
                message,
                "request" to request.id,
                "kind" to request.kind.wire,
                "action" to request.action,
            ),
        )
    }

    /** What Loop does with an approval of [kind] in this version: nothing yet, said plainly. */
    private fun notActedOn(kind: ApprovalKind): String =
        when (kind) {
            ApprovalKind.Host ->
                "Loop does not act on an approval yet: it does not open the host to your attempt, so a call to it may still " +
                    "fail. Go on without it if it does."
            ApprovalKind.Command ->
                "Loop does not act on an approval yet: it does not run the command for you, and your own process may not " +
                    "be allowed to. Go on without it if it is refused."
        }

    private fun failure(
        code: String,
        message: String,
        vararg fields: Pair<String, String>,
    ): ApprovalReply = ApprovalReply(json(STATUS_ERROR, message, "error" to code, *fields), error = code)

    private fun json(
        status: String,
        message: String,
        vararg fields: Pair<String, String>,
    ): String {
        val all = listOf("status" to status) + fields + ("message" to message)
        return JsonObject(all.associate { (key, value) -> key to JsonPrimitive(value) }).toString()
    }

    private fun requested(request: ApprovalRequest): RecordedEvent =
        event(
            request,
            ApprovalRequestedMidRun.event(
                ts = request.at,
                projectId = request.projectId,
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to request.id,
                        ApprovalRequestedMidRun.ACTION_KIND to request.kind.wire,
                        ApprovalRequestedMidRun.ACTION to request.action,
                        ApprovalRequestedMidRun.REASON to request.reason,
                    ),
            ),
        )

    /** [event] with the ids of [request]: its run, its issue and its attempt. */
    private fun event(
        request: ApprovalRequest,
        event: RecordedEvent,
    ): RecordedEvent =
        event.copy(runId = request.runId, issueId = request.issueId, issueIdentifier = request.identifier, attemptId = request.attemptId)

    /** Records [event]; the failure, null when it was recorded. */
    private suspend fun record(event: RecordedEvent): Throwable? =
        try {
            sink.record(event).exceptionOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }

    private fun touchOf(approved: Boolean): String = if (approved) HumanTouch.APPROVE else HumanTouch.DENY

    companion object {
        /** The most requests one attempt makes, like `file_followup`. */
        const val MAX_PER_ATTEMPT = 3

        const val STATUS_PENDING = "pending"
        const val STATUS_APPROVED = "approved"
        const val STATUS_DENIED = "denied"
        const val STATUS_ERROR = "error"

        /** The longest action, like the command of a `policy_denied`. */
        const val ACTION_MAX = PolicyDenied.COMMAND_MAX

        /** The longest reason kept. */
        const val REASON_MAX = 2000

        /** The longest host name with its port. */
        private const val HOST_MAX = 260

        /** A host name or an IPv4 address, its labels of letters, digits and inner `-`, with an optional port. */
        private val HOST =
            Regex("""[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*(:[0-9]{1,5})?""")

        private const val ID_BYTES = 4

        private val random = SecureRandom()

        /** A new request id, 8 hex characters, short enough to type after `--request`. */
        fun randomId(): String = HexFormat.of().formatHex(ByteArray(ID_BYTES).also(random::nextBytes))
    }
}
