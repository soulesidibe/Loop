package loop.core.approvals

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.AttemptId
import loop.api.DenyEntry
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.core.broker.AttemptGate
import loop.core.broker.BrokerResources
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.PolicyDenied
import loop.core.events.PrintableText
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkConfig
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
 * names, and from the workflow it started with the [commands] of `approvals.commands` and the [deny] list. [network] is
 * that workflow's `sandbox.network` when the attempt runs in the sandbox behind a network proxy (m5-33), null when not.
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
    val network: NetworkConfig? = null,
)

/** One answer to `request_approval`: its JSON text, the one the agent reads, and the error code of a structured failure. */
data class ApprovalReply(
    val json: String,
    val error: String? = null,
)

/**
 * Approvals in the middle of a run, the request (m5-30, stories 161 and 162): an agent asks with
 * `request_approval(action, reason)`, served by the broker of `loop run` and answered inside the turn, never queued.
 * An operator answers with `loop approve <issue> --request <id>` or `loop deny <issue> --request <id> [reason]`, see
 * [RequestAnswers].
 *
 * The requests are the store's events ([ApprovalLog]), read through [history], so a restart keeps them. A request:
 *
 * 1. An action on the deny list ([denied], the attempt's list) is refused at once, `deny_list`, and recorded as a
 *    `policy_denied` of the attempt's runner: no approval lifts it.
 * 2. The action, its ends trimmed, must be a command of `approvals.commands` exactly as written, or else a network host
 *    [ApprovalHosts] takes, asked for the rest of the attempt. A local, loopback, link local or private host and
 *    anything else are `not_askable`, and so is a host `sandbox.network.ask` does not list when it lists any (m5-33).
 * 3. The same action asked again in the same attempt is the same request, a poll: it answers `pending` until a human
 *    answered it, then `approved` or `denied`, and records nothing.
 * 4. A new one past [MAX_PER_ATTEMPT] in the attempt is `too_many_approvals`. Otherwise it is recorded as
 *    `approval_requested_mid_run`, its reason made one printable line ([PrintableText]) so the human sees what is
 *    asked and nothing else, and it answers `pending`. The human is told through [notify], once, after the request is
 *    recorded and outside the lock, so a slow `on_human_needed` hook holds no other request; a notice that fails is
 *    told to [warn]. Given [notices], the notice runs there once the request answers (Loop-179), so a hook that hangs
 *    past the client's timeout never delays the answer.
 *
 * Every record goes through the attempt's [AttemptGate] (Loop-160): once the attempt ended, a request records nothing,
 * tells no one and answers `ended`. The gate is entered only once the lock every attempt shares is held (Loop-179), so
 * a request that waits for another attempt's record holds no slot of its own gate, and the gate's close never waits
 * for it. A request whose own store write outlasts [AttemptGate.CLOSE_WAIT] at the attempt's end can still land after
 * the close and stay pending for an attempt that can no longer poll it, until a human answers it.
 *
 * An approved host opens at once to the attempt's network proxy, for the rest of the attempt (m5-33, [NetworkProxyBroker
 * reads the approvals][loop.core.broker.NetworkProxyBroker]). An approved command is not acted on yet: Loop runs
 * commands from m5-31, and the answer says so.
 */
class ApprovalRequests(
    private val history: suspend (ProjectId) -> Result<List<RecordedEvent>>,
    private val sink: EventSink,
    private val clock: Clock,
    private val denied: DeniedAction,
    private val notify: suspend (ApprovalRequest) -> Unit = {},
    /** Told a notice that failed, as one sentence without its final period. */
    private val warn: (String) -> Unit = {},
    private val newId: () -> String = ::randomId,
    /** Where each notice runs once its request answered; null tells the human before the answer, as the tests read it. */
    private val notices: CoroutineScope? = null,
) {
    /** Held while a request counts and records, so two at once cannot both pass the bound. Never held by a notice. */
    private val serial = Mutex()

    /**
     * One `request_approval` of [action] for [reason] by [attempt], both already redacted, its records through [gate].
     * A deny list refusal of the entry its id names is recorded only when [recordDenial] says so: the broker's once per
     * window rule (Loop-179), so a flood of refused requests records one `policy_denied` per entry and window.
     */
    suspend fun request(
        attempt: ApprovalAttempt,
        action: String,
        reason: String,
        gate: AttemptGate = AttemptGate(),
        recordDenial: (String) -> Boolean = { true },
    ): ApprovalReply {
        val asked = action.trim()
        // What the agent's own messages and a policy_denied show of the action, one printable line.
        val shown = PrintableText.cut(PrintableText.oneLine(asked), ACTION_MAX)
        if (asked.isEmpty()) return failure(INVALID, "The action is empty. Name the host or the command you need approved.")
        if (asked.length > ACTION_MAX) return failure(INVALID, "The action is longer than $ACTION_MAX characters.")
        val why = PrintableText.cut(PrintableText.oneLine(reason), REASON_MAX)
        if (why.isEmpty()) return failure(INVALID, "The reason is empty. Say why your issue needs $shown.")
        denied.idOf(attempt.deny, asked)?.let { id -> return refusedByDenyList(attempt, shown, id, gate, recordDenial(id)) }
        val (kind, wanted) =
            when (val check = askable(attempt, asked)) {
                is Askable.Yes -> check.kind to check.action
                is Askable.Local -> return local(shown, check.why)
                Askable.Unlisted -> return unlisted(attempt, shown)
                Askable.No -> return notAskable(attempt, shown)
            }
        var recorded: ApprovalRequest? = null
        // Loop-179: the lock first, then the gate, so waiting for another attempt's record holds no slot of this gate.
        val reply =
            serial.withLock {
                gate.write {
                    val events = history(attempt.projectId).getOrElse { return@write storeFailure(it) }
                    val mine = ApprovalLog.requests(events).filter { it.attemptId == attempt.attemptId }
                    val proxied = attempt.network != null
                    mine.firstOrNull { it.kind == kind && it.action == wanted }?.let { return@write answerOf(it, proxied) }
                    if (mine.size >= MAX_PER_ATTEMPT) return@write tooMany()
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
                    record(requested(request))?.let { return@write storeFailure(it) }
                    recorded = request
                    answerOf(request, proxied)
                }
            } ?: return ended()
        recorded?.let { request -> notices?.launch { tell(request) } ?: tell(request) }
        return reply
    }

    /** Tells the human about [request] through [notify]. The request stands and `loop status` lists it whatever happens. */
    private suspend fun tell(request: ApprovalRequest) {
        try {
            notify(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn("the notice of approval request ${request.id} of ${request.identifier} failed: ${describe(e)}")
        }
    }

    /** Whether a request may ask for an action, and as what. */
    private sealed interface Askable {
        data class Yes(
            val kind: ApprovalKind,
            val action: String,
        ) : Askable

        data class Local(
            val why: String,
        ) : Askable

        data object No : Askable

        /** A host, but not one of `sandbox.network.ask`, which lists the only hosts an agent may ask for. */
        data object Unlisted : Askable
    }

    /**
     * Whether the attempt may ask for [host], as [ApprovalHosts] recorded it: always without a proxy or with an empty
     * `sandbox.network.ask`; else when an entry covers it, a host asked without its port by an entry for every port.
     */
    private fun listed(
        attempt: ApprovalAttempt,
        host: String,
    ): Boolean {
        val network = attempt.network ?: return true
        val (name, port) = HostPattern.normalize(host) ?: return false
        if (port != null) return network.askable(name, port)
        return network.ask.isEmpty() || network.ask.any { it.host.port == null && it.host.matches(name, ANY_PORT) }
    }

    private fun unlisted(
        attempt: ApprovalAttempt,
        action: String,
    ): ApprovalReply {
        val hosts =
            attempt.network
                ?.ask
                .orEmpty()
                .joinToString(", ") { it.host.toString() }
        return failure(
            "not_askable",
            "$action is not a host the workflow lets an agent ask for. The hosts that can be asked for are under " +
                "sandbox.network.ask: $hosts. Go on without it, or end with needs_info if your issue cannot be done without it.",
        )
    }

    /** [action] as a request may ask it: a command of the attempt's list exactly as written first, else a host. */
    private fun askable(
        attempt: ApprovalAttempt,
        action: String,
    ): Askable {
        if (action in attempt.commands) return Askable.Yes(ApprovalKind.Command, action)
        return when (val host = ApprovalHosts.parse(action)) {
            is HostCheck.Askable -> if (listed(attempt, host.host)) Askable.Yes(ApprovalKind.Host, host.host) else Askable.Unlisted
            is HostCheck.Local -> Askable.Local(host.why)
            HostCheck.NotHost -> Askable.No
        }
    }

    private suspend fun refusedByDenyList(
        attempt: ApprovalAttempt,
        action: String,
        id: String,
        gate: AttemptGate,
        keep: Boolean,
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
        val kept = if (keep && gate.write { record(event) == null } == true) " Loop recorded it as a policy denial." else ""
        return failure(
            "deny_list",
            "$action matches the deny list entry $id, which no approval can lift.$kept Do not try it another way: go on without it.",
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
                "The commands that can be asked for, each exactly as written, are: ${attempt.commands.joinToString("; ")}."
            }
        return failure(
            "not_askable",
            "\"$action\" is neither a network host nor a command of the workflow's approvals.commands, so no one can approve " +
                "it. Ask for a host name with a dot, such as registry.npmjs.org, or a public IP address, with a port from 1 " +
                "to 65535 when it needs one. $commands",
        )
    }

    private fun local(
        action: String,
        why: String,
    ): ApprovalReply =
        failure(
            "not_askable",
            "$why. Loop never opens a local, loopback, link local or private address, nor a metadata service, so no one can " +
                "approve \"$action\". Ask for a public host, or go on without it.",
        )

    private fun tooMany(): ApprovalReply =
        failure(
            "too_many_approvals",
            "You already asked for $MAX_PER_ATTEMPT approvals in this attempt, and Loop takes at most $MAX_PER_ATTEMPT per " +
                "attempt. Call request_approval again with one of those actions to get its answer, or go on without it.",
        )

    private fun ended(): ApprovalReply =
        failure(
            "ended",
            "This attempt ended before the request was recorded: Loop takes no request once an attempt's last turn is " +
                "over. Nothing was asked.",
        )

    private fun storeFailure(error: Throwable): ApprovalReply =
        failure(STORE_ERROR, "The store could not keep the request: ${describe(error)}. Nothing was asked; call again.")

    /** The answer the agent gets for [request] as it stands: pending, approved or denied. */
    private fun answerOf(
        request: ApprovalRequest,
        proxied: Boolean,
    ): ApprovalReply {
        val what = "${request.kind.wire} ${request.action}"
        val answer = request.answer
        // The agent is told a human answered, never who: the operator's user name is not the agent's to know.
        val (status, message) =
            when {
                answer == null ->
                    STATUS_PENDING to
                        "A human was asked to approve $what, request ${request.id}. Nothing is done until they answer. " +
                        "Go on with the rest of your work, then call request_approval again later with the same action to " +
                        "get the answer."
                answer.approved ->
                    STATUS_APPROVED to "A human approved $what, request ${request.id}. ${actedOn(request.kind, proxied)}"
                else -> {
                    val reason = answer.reason?.let { ": $it" }.orEmpty()
                    STATUS_DENIED to
                        "A human denied $what, request ${request.id}$reason. Do not try it another way: go on without it, " +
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

    /**
     * What Loop does with an approval of [kind] in this version, said plainly: a host opens to the attempt's network
     * proxy when it has one ([proxied]), a command is not run yet.
     */
    private fun actedOn(
        kind: ApprovalKind,
        proxied: Boolean,
    ): String =
        when (kind) {
            ApprovalKind.Host ->
                if (proxied) {
                    "Loop's network proxy lets your attempt reach it from now on, until the attempt ends."
                } else {
                    "Your attempt runs with no network proxy, so Loop neither blocks nor opens a host for it."
                }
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
        ApprovalRequestedMidRun
            .event(
                ts = request.at,
                projectId = request.projectId,
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to request.id,
                        ApprovalRequestedMidRun.ACTION_KIND to request.kind.wire,
                        ApprovalRequestedMidRun.ACTION to request.action,
                        ApprovalRequestedMidRun.REASON to request.reason,
                    ),
            ).of(request)

    /** Records [event]; the failure, null when it was recorded. */
    private suspend fun record(event: RecordedEvent): Throwable? =
        try {
            sink.record(event).exceptionOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }

    private fun describe(error: Throwable): String = (error.message ?: error::class.simpleName ?: "unknown error").trimEnd('.')

    companion object {
        /** The most requests one attempt makes, like `file_followup`. */
        const val MAX_PER_ATTEMPT = 3

        const val STATUS_PENDING = "pending"
        const val STATUS_APPROVED = "approved"
        const val STATUS_DENIED = "denied"
        const val STATUS_ERROR = "error"

        /**
         * The error code of a store failure, the broker's own (Loop-179): the broker keeps no reply of it for its request
         * id, so a retry runs again.
         */
        const val STORE_ERROR = BrokerResources.STORE_ERROR

        /** The error code of an empty or too long action or reason. */
        const val INVALID = "invalid"

        /** The longest action, like the command of a `policy_denied`. */
        const val ACTION_MAX = PolicyDenied.COMMAND_MAX

        /** A port for a host pattern with none: it covers every port, so any one is checked. */
        private const val ANY_PORT = 0

        /** The longest reason kept. */
        const val REASON_MAX = 2000

        private const val ID_BYTES = 4

        private val random = SecureRandom()

        /** A new request id, 8 hex characters, short enough to type after `--request`. */
        fun randomId(): String = HexFormat.of().formatHex(ByteArray(ID_BYTES).also(random::nextBytes))
    }
}
