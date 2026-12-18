package loop.core.approvals

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.AttemptId
import loop.api.DenyEntry
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import loop.core.broker.AttemptGate
import loop.core.broker.BrokerResources
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.ApprovedCommandRan
import loop.core.events.ApprovedCommandRefused
import loop.core.events.GuardDecided
import loop.core.events.PolicyDenied
import loop.core.events.PrintableText
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkConfig
import loop.core.verify.CheckRunner
import java.nio.file.Path
import java.security.SecureRandom
import java.util.HexFormat
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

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
 * names, and from the workflow it started with the [commands] of `approvals.commands` and the [deny] list. Since m5-31
 * the [timeout] of `approvals.timeout_minutes`, after which a request nobody answered is denied, its [workspace],
 * where an approved command runs, null before it exists, and its [checks], the check runner an approved command runs
 * through, null for none. [network] is that workflow's `sandbox.network` when the attempt runs in the sandbox behind a
 * network proxy (m5-33), null when not. [guard] is that workflow's `guard:` (m5-36), null for none. Since m5-44 the
 * guard also reads the [issue]'s title and criteria, and [changedFiles], the files the agent changed in the workspace
 * since the attempt started, null when they cannot be read.
 */
data class ApprovalAttempt(
    val projectId: ProjectId,
    val runId: RunId,
    val issueId: String,
    val identifier: String,
    val attemptId: AttemptId,
    val runner: String,
    val commands: List<ApprovalCommand>,
    val deny: List<DenyEntry>,
    val timeout: Duration = ApprovalRequest.DEFAULT_TIMEOUT,
    val workspace: Path? = null,
    val checks: () -> CheckRunner? = { null },
    val network: NetworkConfig? = null,
    val guard: GuardConfig? = null,
    val issue: IssueFacts = IssueFacts.NONE,
    val changedFiles: suspend () -> List<String>? = { emptyList() },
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
 *    [ApprovalHosts] takes, asked for the issue until it is delivered or closed (Loop-499). A local, loopback, link
 *    local or private host and anything else are `not_askable`, and so is a host `sandbox.network.ask` does not list
 *    when it lists any (m5-33).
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
 * Since m5-31 a request nobody answered is denied at its deadline, [ApprovalAttempt.timeout] after it was asked on
 * [clock], recorded with it so a restart keeps it: the agent is told `denied: no answer in <n> minutes`, and the request
 * stays listed until an operator answers it late, see [RequestAnswers]. An approved command is run by Loop through
 * [runs], started by the first poll that finds it approved, and the polls after it end get its output; without [runs]
 * it is not run. An approved host opens at once to the attempt's network proxy, for the rest of the attempt (m5-33,
 * [NetworkProxyBroker reads the approvals][loop.core.broker.NetworkProxyBroker]) and since Loop-499 for every later attempt
 * of the issue until it is delivered or closed, and the answer says so. A host request the issue's approvals already cover
 * ([HostApprovals]) is approved at once by Loop, recorded with the request it reuses, told to no one and takes no slot.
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
    /** The runs of approved commands (m5-31); null runs none. */
    private val runs: ApprovedRuns? = null,
    /** The guard models (m5-36), which judge a request of an attempt whose workflow names a guard; null runs none. */
    private val guards: GuardModels? = null,
    /** Redacts what the guard answered before it is recorded or shown (m5-36). */
    private val redactor: Redactor = Redactor.NONE,
    /**
     * The store transaction an operator's answer runs in ([RequestAnswers]), which the guard's answer runs in too
     * (m5-36); null reads [history] and records through [sink], which only a store of one process may use.
     */
    transaction: ApprovalTransaction? = null,
    /**
     * The events the guard counts the attempt's denials in (m5-44), at least those of [AttemptDenials.KINDS]: [history]
     * when it holds every event, as the tests' does.
     */
    private val denials: suspend (ProjectId) -> Result<List<RecordedEvent>> = history,
) {
    /** Held while a request counts and records, so two at once cannot both pass the bound. Never held by a notice. */
    private val serial = Mutex()

    /** The guard questions running at once, at most [GUARD_CALLS_MAX] (Loop-361). */
    private val guardCalls = Semaphore(GUARD_CALLS_MAX)

    /** The store transaction of the answers, and of the guard decisions a restart records (m5-43). */
    private val transaction: ApprovalTransaction =
        transaction ?: ApprovalTransaction { projectId, decide ->
            history(projectId).mapCatching { events -> decide(events).forEach { sink.record(it).getOrThrow() } }
        }

    /** The guard's answers, in the transaction of an operator's (m5-36). */
    private val answers = RequestAnswers(this.transaction, clock)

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
                    // m5-31: a request whose approved command Loop refused to start is over, so the same action asked
                    // again is a new request, which a human answers anew.
                    mine
                        .lastOrNull { it.kind == kind && it.action == wanted }
                        ?.takeIf { it.refused == null && !(it.reuses != null && it.answer == null) }
                        ?.let { return@write answerOf(it, attempt, gate) }
                    val ids = events.mapNotNull { it.data[ApprovalRequestedMidRun.REQUEST] }.toSet()
                    // Loop-499: a host already approved for the issue is approved at once, and takes no slot.
                    if (kind == ApprovalKind.Host) {
                        HostApprovals.covering(HostApprovals.of(events, attempt.issueId), wanted)?.let { earlier ->
                            return@write reuse(attempt, wanted, why, earlier, ids, gate)
                        }
                    }
                    if (mine.count { it.reuses == null } >= MAX_PER_ATTEMPT) return@write tooMany()
                    val id = generateSequence { newId() }.first { it !in ids }
                    val at = clock.now()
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
                            at = at,
                            deadline = at + attempt.timeout,
                            // m5-45: a guard in shadow mode never holds the request back from the operator.
                            guard = attempt.guard?.takeIf { it.mode == GuardMode.Enforce }?.model,
                            issueScoped = kind == ApprovalKind.Host,
                        )
                    record(requested(request))?.let { return@write storeFailure(it) }
                    recorded = request
                    answerOf(request, attempt, gate)
                }
            } ?: return ended()
        recorded?.let { request -> notices?.launch { settle(request, attempt, gate) } ?: settle(request, attempt, gate) }
        return reply
    }

    /**
     * Records the host request of [attempt] for [action] and [reason] as approved at once by Loop, reusing [earlier], an
     * approval of the same issue that covers it (Loop-499): its `approval_requested_mid_run` and its
     * `approval_request_answered` by [LOOP_BY], both with the reused request, the first human approved one, so the record
     * says whose approval it stands on. Both are written in one store [transaction], so no reader sees the request pending
     * and a failed write leaves neither. Nobody is told and no guard is asked. Called under the lock, through the gate.
     */
    private suspend fun reuse(
        attempt: ApprovalAttempt,
        action: String,
        reason: String,
        earlier: ApprovalRequest,
        ids: Set<String>,
        gate: AttemptGate,
    ): ApprovalReply {
        val at = clock.now()
        val reused = earlier.reuses ?: earlier.id
        val answer = ApprovalAnswer(approved = true, by = LOOP_BY, reason = null, at = at)
        val request =
            ApprovalRequest(
                id = generateSequence { newId() }.first { it !in ids },
                projectId = attempt.projectId,
                runId = attempt.runId,
                issueId = attempt.issueId,
                identifier = attempt.identifier,
                attemptId = attempt.attemptId,
                kind = ApprovalKind.Host,
                action = action,
                reason = reason,
                at = at,
                answer = answer,
                deadline = at + attempt.timeout,
                reuses = reused,
                issueScoped = true,
            )
        val data =
            mapOf(
                ApprovalRequestAnswered.REQUEST to request.id,
                ApprovalRequestAnswered.ANSWER to ApprovalRequestAnswered.APPROVED,
                ApprovalRequestAnswered.BY to LOOP_BY,
                ApprovalRequestAnswered.REUSES to reused,
            )
        val answered = ApprovalRequestAnswered.event(ts = at, projectId = request.projectId, data = data).of(request)
        val written =
            try {
                transaction.run(request.projectId) { listOf(requested(request), answered) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        written.exceptionOrNull()?.let { return storeFailure(it) }
        return answerOf(request, attempt, gate)
    }

    /**
     * Stops the approved commands of [attemptId] still running, for [why], and waits for them within a bound, so none
     * writes in the workspace once the attempt's turn or the attempt ended (m5-31). Its runs start again at [resumeRuns]
     * after a turn's end, never after the attempt's.
     */
    suspend fun stopRuns(
        attemptId: AttemptId,
        why: RunStop,
    ) {
        runs?.stop(attemptId, why)
    }

    /** Lets the approved commands of [attemptId] start again: its next turn starts (m5-31). */
    fun resumeRuns(attemptId: AttemptId) {
        runs?.resume(attemptId)
    }

    /** Drops what the approved commands of [attemptId] gave, once [stopRuns] ran for its end (m5-31). */
    fun forget(attemptId: AttemptId) {
        runs?.forget(attemptId)
    }

    /**
     * What happens to [request] of [attempt] once recorded (m5-36): with no guard the human is told at once. With one,
     * the guard judges it first ([ApprovalGuard]). An `approve` or a `deny` Loop takes answers the request as the guard,
     * with no notice, unless an operator answered first. Its decision is then recorded as `guard_decided` through [gate],
     * after the answer, so it says what the store kept. An `ask_human`, a guard whose runtime cannot run, and an answer
     * the store could not keep tell the human; since m5-42 a `deny` Loop did not take tells the guard's reason with it.
     *
     * Since m5-45 a guard in shadow mode takes nothing: the human is told at once, as with no guard, then the guard
     * judges the request and its decision, the one Loop would have taken, is recorded as a `guard_decided` marked shadow.
     *
     * Loop-361: an answer the store did not take records the decision `none`, and when the request's deadline passed
     * while the guard ran the human is told that it passed, since no one else will be. At most [GUARD_CALLS_MAX] guard
     * questions run at once; the others wait. A failure past the guard's answer, an exception the store did not turn
     * into a failure, is told to [warn] and the human is told, unless the guard's answer was kept, the request was
     * settled already (an operator answered first or the attempt ended) or the human was told already, as a request
     * of a shadow guard is. A cancellation is passed on.
     */
    private suspend fun settle(
        request: ApprovalRequest,
        attempt: ApprovalAttempt,
        gate: AttemptGate,
    ) {
        val config = attempt.guard ?: return tell(request)
        val model = config.model
        val shadow = config.mode == GuardMode.Shadow
        if (shadow) tell(request)
        val runtime = runCatching { guards?.of(model) }.getOrNull()
        val guard = runtime?.let { ApprovalGuard(model, it, denied, redactor) }
        val decision =
            try {
                guard?.let { guardCalls.withPermit { it.decide(attempt, request, facts(attempt, request)) } }
                    ?: GuardDecision(GuardVerdict.AskHuman, null, "the runtime of the guard model $model cannot run")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                GuardDecision(GuardVerdict.AskHuman, null, "the guard failed: ${describe(e)}")
            }
        // Whether the guard's answer was kept, the request settled or the human told, so a failure past it tells no one
        // again. A shadow guard's request was told before the guard ran.
        var done = shadow
        try {
            if (shadow) return recordShadow(request, guard, model, decision, gate)
            // The answer first, then its guard_decided, so the event says what the store kept.
            val answer = if (decision.verdict == GuardVerdict.AskHuman) GuardAnswer.Recorded else answerAsGuard(request, decision, gate)
            // Settled: an operator answered first or the attempt ended, so no one is left to answer a notice.
            done = answer == GuardAnswer.Settled || (answer == GuardAnswer.Recorded && decision.verdict != GuardVerdict.AskHuman)
            val taken =
                when (answer) {
                    GuardAnswer.Recorded -> decision
                    GuardAnswer.Settled -> decision.copy(taken = false, ignored = decision.ignored ?: SETTLED_FIRST)
                    GuardAnswer.TimedOut -> decision.copy(taken = false, ignored = DEADLINE_PASSED)
                    GuardAnswer.Failed -> decision.copy(verdict = GuardVerdict.AskHuman, ignored = decision.ignored ?: NOT_KEPT)
                }
            val data =
                guard?.data(request, taken)
                    ?: GuardDecided.data(model, GuardDecided.APPROVAL_REQUEST, request.id, null, taken.verdict.wire, taken.reason)
            recordThrough(gate, GuardDecided.event(ts = clock.now(), projectId = request.projectId, data = data).of(request))?.let {
                warn("the guard decision of approval request ${request.id} of ${request.identifier} was not recorded: $it")
            }
            // m5-43: the human reads why the guard sent the request on, as the event keeps it; m5-42: a deny Loop did not
            // take reaches the human as the guard's advice.
            if (taken.verdict == GuardVerdict.AskHuman || answer == GuardAnswer.TimedOut) {
                done = true
                tell(request.copy(guardDecision = ApprovalLog.ruling(data), advice = ApprovalLog.advice(data)))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn("the guard's answer to approval request ${request.id} of ${request.identifier} failed: ${describe(e)}")
            if (!done) tell(request)
        }
    }

    /** Records [decision] of the guard [model] for [request] as a `guard_decided` marked shadow, which Loop never takes. */
    private suspend fun recordShadow(
        request: ApprovalRequest,
        guard: ApprovalGuard?,
        model: String,
        decision: GuardDecision,
        gate: AttemptGate,
    ) {
        val data =
            guard?.data(request, decision, shadow = true)
                ?: GuardDecided.data(
                    model,
                    GuardDecided.APPROVAL_REQUEST,
                    request.id,
                    null,
                    decision.verdict.wire,
                    decision.reason,
                    shadow = true,
                )
        recordThrough(gate, GuardDecided.event(ts = clock.now(), projectId = request.projectId, data = data).of(request))?.let {
            warn("the shadow guard decision of approval request ${request.id} of ${request.identifier} was not recorded: $it")
        }
    }

    /**
     * Settles at `loop run`'s start the requests of [projectId] whose guard never decided (m5-43): the guard runs in the
     * scope of the notices, which `loop run` cancels at its end, so a stop or a crash while it ran leaves a request with
     * no answer, no `guard_decided` and no notice. Each such request still pending before its deadline gets a
     * `guard_decided` of `ask_human` saying the guard was stopped ([GUARD_STOPPED]), recorded in the answers'
     * transaction so a request is taken once, then the operator is told, once. The guard is not asked again: its
     * attempt ended with the run. A request past its deadline is left denied, as it stands, and one no guard judges was
     * told when it was asked. A store that fails is told to [warn].
     */
    suspend fun settleStopped(projectId: ProjectId) {
        var stopped = emptyList<ApprovalRequest>()
        transaction
            .run(projectId) { events ->
                val now = clock.now()
                val settled =
                    ApprovalLog
                        .requests(events)
                        .filter { it.guardChecking && it.pending && !it.timedOut(now) }
                        .map { request ->
                            val data =
                                GuardDecided.data(
                                    model = request.guard.orEmpty(),
                                    subjectKind = GuardDecided.APPROVAL_REQUEST,
                                    subject = request.id,
                                    answer = null,
                                    decision = GuardDecided.ASK_HUMAN,
                                    reason = GUARD_STOPPED,
                                )
                            GuardDecided.event(ts = now, projectId = projectId, data = data).of(request) to
                                request.copy(guardDecision = ApprovalLog.ruling(data))
                        }
                stopped = settled.map { it.second }
                settled.map { it.first }
            }.onFailure {
                warn("the approval requests whose guard was stopped by the end of the last loop run were not settled: ${describe(it)}")
                return
            }
        stopped.forEach { tell(it) }
    }

    /**
     * What the guard reads of [attempt] besides [request] (m5-44): the issue, the files the agent changed, the attempt's
     * denials and its other requests. A fact that cannot be read is null, which the guard is told.
     */
    private suspend fun facts(
        attempt: ApprovalAttempt,
        request: ApprovalRequest,
    ): ApprovalFacts {
        val changed =
            try {
                attempt.changedFiles()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        val denied = denials(attempt.projectId).getOrNull()?.let { AttemptDenials.of(it, attempt.attemptId) }
        val earlier =
            history(attempt.projectId)
                .getOrNull()
                ?.let(ApprovalLog::requests)
                .orEmpty()
                .filter { it.attemptId == attempt.attemptId && it.id != request.id }
        return ApprovalFacts(attempt.issue, changed, denied, earlier)
    }

    /** What became of the guard's answer to a request. */
    private enum class GuardAnswer { Recorded, Settled, TimedOut, Failed }

    /**
     * Records the guard's answer to [request], [decision] `approve` or `deny`, through [gate], under the lock every request
     * takes, in the store transaction of an operator's answer ([RequestAnswers.answerAsGuard]), so of the guard's answer
     * and an operator's at once exactly one is recorded. Nothing is recorded when the request is no longer pending or the
     * attempt ended, [GuardAnswer.Settled], no one is told, or when its deadline passed, [GuardAnswer.TimedOut].
     */
    private suspend fun answerAsGuard(
        request: ApprovalRequest,
        decision: GuardDecision,
        gate: AttemptGate,
    ): GuardAnswer =
        serial.withLock {
            gate.write {
                answers
                    .answerAsGuard(request.projectId, request.id, decision.verdict == GuardVerdict.Approve, decision.reason)
                    .fold(
                        onSuccess = { kept ->
                            when (kept) {
                                GuardAnswerKept.Recorded -> GuardAnswer.Recorded
                                GuardAnswerKept.Answered -> GuardAnswer.Settled
                                GuardAnswerKept.TimedOut -> GuardAnswer.TimedOut
                            }
                        },
                        onFailure = { GuardAnswer.Failed },
                    )
            } ?: GuardAnswer.Settled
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
     * `sandbox.network.ask`; else when an entry covers it, a host asked without its port at both 443 and 80, the ports
     * it then covers.
     */
    private fun listed(
        attempt: ApprovalAttempt,
        host: String,
    ): Boolean {
        val network = attempt.network ?: return true
        val (name, port) = HostPattern.normalize(host) ?: return false
        if (port != null) return network.askable(name, port)
        return HostPattern.DEFAULT_PORTS.all { network.askable(name, it) }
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
        if (attempt.commands.any { it.run == action }) return Askable.Yes(ApprovalKind.Command, action)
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
                "The commands that can be asked for, each exactly as written, are: ${attempt.commands.joinToString("; ") { it.run }}."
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

    /**
     * The answer the agent gets for [request] of [attempt] as it stands: pending, approved, denied, or denied for want of
     * an answer once its deadline passed (m5-31). An approved command is run through [runs], its run's records through
     * [gate].
     */
    private suspend fun answerOf(
        request: ApprovalRequest,
        attempt: ApprovalAttempt,
        gate: AttemptGate,
    ): ApprovalReply {
        val what = "${request.kind.wire} ${request.shownAction}"
        val answer = request.answer
        val ids = arrayOf("request" to request.id, "kind" to request.kind.wire, "action" to request.action)
        // The agent is told a human answered, never who: the operator's user name is not the agent's to know.
        return when {
            answer == null && request.timedOut(clock.now()) -> {
                val minutes = request.timeoutMinutes
                ApprovalReply(
                    json(
                        STATUS_DENIED,
                        "denied: no answer in $minutes minutes. Nobody answered the request for $what, request ${request.id}, " +
                            "within $minutes minutes, so Loop denied it. $GO_ON",
                        *ids,
                        TIMED_OUT to "true",
                    ),
                )
            }
            answer == null ->
                ApprovalReply(
                    json(
                        STATUS_PENDING,
                        "${asked(attempt)} to approve $what, request ${request.id}. Nothing is done until it is answered. " +
                            "Go on with the rest of your work, then call request_approval again later with the same action to " +
                            "get the answer.",
                        *ids,
                    ),
                )
            !answer.approved -> {
                val reason = answer.reason?.let { ": $it" }.orEmpty()
                ApprovalReply(json(STATUS_DENIED, "${who(answer)} denied $what, request ${request.id}$reason. $GO_ON", *ids))
            }
            request.kind == ApprovalKind.Command && runs != null -> commandAnswer(request, attempt, gate, ids, runs)
            // Loop-499: approved at once on an earlier approval of the issue, which the agent is told.
            request.reuses != null -> {
                val acted = actedOn(request.kind, proxied = attempt.network != null)
                ApprovalReply(
                    json(
                        STATUS_APPROVED,
                        "The $what was already approved for this issue, request ${request.reuses}, so Loop approved it at " +
                            "once as request ${request.id}, with no one asked. $acted",
                        *ids,
                        REUSES to request.reuses,
                    ),
                )
            }
            else -> {
                val acted = actedOn(request.kind, proxied = attempt.network != null)
                ApprovalReply(json(STATUS_APPROVED, "${who(answer)} approved $what, request ${request.id}. $acted", *ids))
            }
        }
    }

    /**
     * The answer for an approved command (m5-31): its run starts at the first poll that finds it approved, unless the
     * store says Loop ran it already, the attempt is between two turns, or Loop refuses it: a command not of the
     * attempt's list, or an approval older than the request's own timeout, so an approval never starts a command long
     * after it was given. Its end is recorded as `approved_command_ran` through [gate], a refusal as
     * `approved_command_refused` when the agent is told it. Then the agent is told it runs, or what it gave.
     */
    private suspend fun commandAnswer(
        request: ApprovalRequest,
        attempt: ApprovalAttempt,
        gate: AttemptGate,
        ids: Array<Pair<String, String>>,
        runs: ApprovedRuns,
    ): ApprovalReply {
        val approved = "${request.answer?.let(::who) ?: "A human"} approved command ${request.action}, request ${request.id}"
        val run =
            runs.of(request.id) ?: run {
                request.ran?.let { return ranBefore(approved, it, ids) }
                (expired(request) ?: runs.refusal(attempt, request.action))?.let { return refused(request, approved, it, gate, ids) }
                runs.start(attempt, request) { outcome -> recordEnd(request, outcome, gate) }
                    ?: return ApprovalReply(
                        json(
                            STATUS_APPROVED,
                            "$approved. Loop starts an approved command only during your turn, and it did not start it. Call " +
                                "request_approval again with the same action during your next turn.",
                            *ids,
                            RUN to RUN_NOT_STARTED,
                        ),
                    )
            }
        if (!run.outcome.isCompleted) {
            val timeout =
                attempt.commands
                    .firstOrNull { it.run == request.action }
                    ?.timeoutMs
                    ?.milliseconds
            val stop = timeout?.let { ", and stops it after $it" }.orEmpty()
            return ApprovalReply(
                json(
                    STATUS_APPROVED,
                    "$approved. Loop is running it in your workspace, as it runs a check$stop. Loop also stops it when " +
                        "your turn ends, so call request_approval again with the same action before you end your turn to " +
                        "get its output, and go on with the rest of your work meanwhile.",
                    *ids,
                    RUN to RUN_RUNNING,
                ),
            )
        }
        return when (val outcome = run.outcome.await()) {
            is ApprovedOutcome.Refused -> refused(request, approved, outcome.reason, gate, ids)
            is ApprovedOutcome.Stopped ->
                ApprovalReply(
                    json(
                        STATUS_APPROVED,
                        "$approved. Loop ran it in your workspace and stopped it when ${stopped(outcome.why)}, after " +
                            "${outcome.durationMs.milliseconds}, so it did not finish and its output is not kept. Loop runs an " +
                            "approved command once.",
                        *ids,
                        RUN to RUN_STOPPED,
                    ),
                )
            is ApprovedOutcome.Ran -> {
                val end =
                    if (outcome.timedOut) {
                        "Loop ran it in your workspace, as it runs a check, and stopped it at its timeout, after " +
                            "${outcome.durationMs.milliseconds}"
                    } else {
                        "Loop ran it in your workspace, as it runs a check, and it exited with code ${outcome.exitCode}"
                    }
                val cut = if (outcome.outputCut) " Only its last ${ApprovedCommand.OUTPUT_MAX} characters are kept." else ""
                ApprovalReply(
                    json(
                        STATUS_APPROVED,
                        "$approved. $end. What it printed is in output.$cut Loop runs an approved command once.",
                        *ids,
                        RUN to RUN_FINISHED,
                        EXIT_CODE to outcome.exitCode?.toString().orEmpty(),
                        TIMED_OUT to outcome.timedOut.toString(),
                        OUTPUT to outcome.output,
                    ),
                )
            }
        }
    }

    /** The answer for a command the store says Loop ran already, in a `loop run` before a restart. */
    private fun ranBefore(
        approved: String,
        ran: CommandRan,
        ids: Array<Pair<String, String>>,
    ): ApprovalReply {
        val end =
            when {
                ran.stopped != null -> "Loop stopped it when ${stopped(RunStop.entries.firstOrNull { it.wire == ran.stopped })}"
                ran.timedOut -> "Loop stopped it at its timeout"
                else -> "it exited with code ${ran.exitCode}"
            }
        return ApprovalReply(
            json(
                STATUS_APPROVED,
                "$approved. Loop ran it already, and $end, but no longer keeps its output since loop run restarted. " +
                    "Loop runs an approved command once.",
                *ids,
                RUN to RUN_FINISHED,
            ),
        )
    }

    /** Who the agent is told answered: the guard model (m5-36), or a human, never which one. */
    private fun who(answer: ApprovalAnswer): String = if (answer.guard) "Loop's guard model" else "A human"

    /** Who a pending request waits for: a human, or with a guard (m5-36) in enforce mode (m5-45) the guard first. */
    private fun asked(attempt: ApprovalAttempt): String =
        if (attempt.guard?.mode == GuardMode.Enforce) {
            "Loop's guard model, then a human if it cannot settle it, was asked"
        } else {
            "A human was asked"
        }

    private fun stopped(why: RunStop?): String = if (why == RunStop.AttemptEnded) "your attempt ended" else "your turn ended"

    /** Why the approval of [request] is too old to start its command, null when it is not (m5-31). */
    private fun expired(request: ApprovalRequest): String? {
        val answer = request.answer ?: return null
        val window = request.deadline - request.at
        val age = clock.now() - answer.at
        if (age < window) return null
        return "the approval is ${age.inWholeMinutes} minutes old, and Loop starts an approved command only within " +
            "${window.inWholeMinutes} minutes of its approval"
    }

    /**
     * Tells the agent Loop did not start the command of [request], for [reason], and records it as
     * `approved_command_refused` through [gate], which ends the request: the same action asked again is a new one.
     */
    private suspend fun refused(
        request: ApprovalRequest,
        approved: String,
        reason: String,
        gate: AttemptGate,
        ids: Array<Pair<String, String>>,
    ): ApprovalReply {
        val data =
            mapOf(
                ApprovedCommandRefused.REQUEST to request.id,
                ApprovedCommandRefused.COMMAND to request.action,
                ApprovedCommandRefused.REASON to reason,
            )
        val event = ApprovedCommandRefused.event(ts = clock.now(), projectId = request.projectId, data = data).of(request)
        val again =
            when (val failure = recordThrough(gate, event)) {
                null -> "Call request_approval again with the same action to ask a human again"
                else -> {
                    warn("the refusal of approved command request ${request.id} of ${request.identifier} was not recorded: $failure")
                    "Call request_approval again with the same action later"
                }
            }
        return ApprovalReply(
            json(
                STATUS_APPROVED,
                "$approved, but Loop did not run it: $reason. Do not run it yourself. $again, or go on without it, or end " +
                    "with needs_info if your issue cannot be done without it.",
                *ids,
                RUN to RUN_FAILED,
            ),
        )
    }

    /**
     * Records the end of the run of [request]'s command through [gate], a refusal aside, which the poll that tells it
     * records. A record that fails, or that the attempt's end refuses, is told to [warn].
     */
    private suspend fun recordEnd(
        request: ApprovalRequest,
        outcome: ApprovedOutcome,
        gate: AttemptGate,
    ) {
        if (outcome is ApprovedOutcome.Refused) return
        if (outcome is ApprovedOutcome.Stopped && !outcome.joined) {
            warn(
                "approved command request ${request.id} of ${request.identifier} had not ended within the wait of its stop, " +
                    "when ${stopped(outcome.why).replace("your", "its")}, so its processes may still run",
            )
        }
        recordThrough(gate, ran(request, outcome))?.let {
            warn("the end of approved command request ${request.id} of ${request.identifier} was not recorded: $it")
        }
    }

    /** Records [event] through [gate]: why it was not recorded, one sentence without its final period, null when it was. */
    private suspend fun recordThrough(
        gate: AttemptGate,
        event: RecordedEvent,
    ): String? {
        val written = gate.write { record(event)?.let(::describe) ?: "" } ?: return "the attempt had ended"
        return written.ifEmpty { null }
    }

    /**
     * What Loop does with an approval of [kind] in this version, said plainly: a host opens to the attempt's network
     * proxy when it has one ([proxied]), a command is run only by [runs], so not without it.
     */
    private fun actedOn(
        kind: ApprovalKind,
        proxied: Boolean,
    ): String =
        when (kind) {
            ApprovalKind.Host ->
                if (proxied) {
                    "Loop's network proxy lets your attempt reach it from now on, and every later attempt of this issue too: " +
                        "the host stays approved for this issue until it is delivered or closed, so you need not ask for it again."
                } else {
                    "Your attempt runs with no network proxy, so Loop neither blocks nor opens a host for it."
                }
            ApprovalKind.Command ->
                "Loop does not act on an approval yet: it does not run the command for you, and your own process may not " +
                    "be allowed to. Go on without it if it is refused."
        }

    private fun ran(
        request: ApprovalRequest,
        outcome: ApprovedOutcome,
    ): RecordedEvent {
        val data =
            buildMap {
                put(ApprovedCommandRan.REQUEST, request.id)
                put(ApprovedCommandRan.COMMAND, request.action)
                when (outcome) {
                    is ApprovedOutcome.Refused -> Unit
                    is ApprovedOutcome.Ran -> {
                        outcome.exitCode?.let { put(ApprovedCommandRan.EXIT_CODE, it.toString()) }
                        put(ApprovedCommandRan.TIMED_OUT, outcome.timedOut.toString())
                        put(ApprovedCommandRan.DURATION_MS, outcome.durationMs.toString())
                    }
                    is ApprovedOutcome.Stopped -> {
                        put(ApprovedCommandRan.TIMED_OUT, "false")
                        put(ApprovedCommandRan.DURATION_MS, outcome.durationMs.toString())
                        put(ApprovedCommandRan.STOPPED, outcome.why.wire)
                        put(ApprovedCommandRan.STOP_JOINED, outcome.joined.toString())
                    }
                }
            }
        return ApprovedCommandRan.event(ts = clock.now(), projectId = request.projectId, data = data).of(request)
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
                    buildMap {
                        put(ApprovalRequestedMidRun.REQUEST, request.id)
                        put(ApprovalRequestedMidRun.ACTION_KIND, request.kind.wire)
                        put(ApprovalRequestedMidRun.ACTION, request.action)
                        put(ApprovalRequestedMidRun.REASON, request.reason)
                        put(ApprovalRequestedMidRun.DEADLINE, request.deadline.toString())
                        // m5-43: so loop status shows the guard checking it, and a restart finds it when the guard never ended.
                        request.guard?.let { put(ApprovalRequestedMidRun.GUARD, it) }
                        request.reuses?.let { put(ApprovalRequestedMidRun.REUSES, it) }
                        // Loop-499: a host approval of this request holds for the issue, not only the attempt.
                        if (request.issueScoped) put(ApprovalRequestedMidRun.SCOPE, ApprovalRequestedMidRun.SCOPE_ISSUE)
                    },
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

        /** Who an answer of the guard model is by (m5-36). */
        const val GUARD_BY = "guard"

        /** Who approves a host request at once on an earlier approval of the issue (Loop-499). */
        const val LOOP_BY = "loop"

        /** The field of an answer that names the request whose approval it reuses (Loop-499). */
        const val REUSES = ApprovalRequestedMidRun.REUSES

        /** Why the guard's answer to a request was not recorded: an operator answered first, or its attempt ended. */
        const val SETTLED_FIRST = "the request was answered or its attempt ended before the guard answered"

        /** Why the guard's answer to a request was not recorded: its deadline passed while the guard ran (Loop-361). */
        const val DEADLINE_PASSED = "the request's deadline passed before the guard answered, so the operator is told"

        /** Why the guard's answer counts as `ask_human`: the store did not keep it. */
        const val NOT_KEPT = "the store did not keep the guard's answer"

        /**
         * The most guard questions about approval requests that run at once in a run (Loop-361); the others wait for a
         * slot. The guard's own time limit starts once it is asked, never while it waits.
         */
        const val GUARD_CALLS_MAX = 4

        /** Why a request whose guard a stop of `loop run` cut short goes to the operator (m5-43). */
        const val GUARD_STOPPED = "the guard was stopped before it answered, when loop run ended"

        /** The fields of a timed out denial and of an approved command's run (m5-31). */
        const val TIMED_OUT = "timed_out"
        const val RUN = "run"
        const val EXIT_CODE = "exit_code"
        const val OUTPUT = "output"

        /**
         * The values of [RUN]: the command runs, it ended, Loop stopped it when the turn or the attempt ended, Loop did
         * not run it, or did not start it yet since the attempt was between two turns.
         */
        const val RUN_RUNNING = "running"
        const val RUN_FINISHED = "finished"
        const val RUN_STOPPED = "stopped"
        const val RUN_FAILED = "failed"
        const val RUN_NOT_STARTED = "not_started"

        /** What an agent does next without the action. */
        private const val WITHOUT_IT = "Go on without it, or end with needs_info if your issue cannot be done without it."

        /** What a denied agent does next. */
        private const val GO_ON =
            "Do not try it another way: go on without it, or end with needs_info if your issue cannot be done without it."

        /**
         * The error code of a store failure, the broker's own (Loop-179): the broker keeps no reply of it for its request
         * id, so a retry runs again.
         */
        const val STORE_ERROR = BrokerResources.STORE_ERROR

        /** The error code of an empty or too long action or reason. */
        const val INVALID = "invalid"

        /** The longest action, like the command of a `policy_denied`. */
        const val ACTION_MAX = PolicyDenied.COMMAND_MAX

        /** The longest reason kept. */
        const val REASON_MAX = 2000

        private const val ID_BYTES = 4

        private val random = SecureRandom()

        /** A new request id, 8 hex characters, short enough to type after `--request`. */
        fun randomId(): String = HexFormat.of().formatHex(ByteArray(ID_BYTES).also(random::nextBytes))
    }
}
