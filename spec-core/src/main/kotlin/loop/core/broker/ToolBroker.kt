package loop.core.broker

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.SessionId
import loop.api.TurnId
import loop.core.approvals.ApprovalAttempt
import loop.core.approvals.ApprovalRequests
import loop.core.approvals.RunStop
import loop.core.events.BrokerCall
import loop.core.events.EventDefinition
import loop.core.events.FollowupRequested
import loop.core.events.IssueCommentRequested
import loop.core.events.IssueMoveRequested
import loop.core.events.ResultRequested
import loop.core.events.Results
import loop.core.events.Tracker
import loop.core.orchestrator.QueuedRequest
import loop.core.orchestrator.REQUESTS_DIR
import loop.core.orchestrator.SavedToolOutput
import loop.core.orchestrator.TOOL_OUTPUTS_DIR
import loop.core.orchestrator.ToolOutputQueue
import loop.core.orchestrator.ToolRequest
import loop.core.orchestrator.ToolRequestQueue
import loop.core.trackers.Followups
import loop.core.verify.ResultFile
import loop.core.verify.SubmittedResult
import loop.core.workflow.IosTestIdentifiers
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

/**
 * The server side of the tools (m5-15, m5-16): sent by `loop tool` over the broker's socket instead of written by the
 * tool process in the store and the attempt directory itself. m5-15 moved the queued tools, `move`, `comment` and
 * `submit_result`; m5-16 the ones the tool process still answered from the store, `ask`, `file_followup`,
 * `request_resource` and `release_resource` (through [resources]), and `tool_output`, the full text of a trimmed reply,
 * so the tool process writes nothing under `LOOP_HOME`. Since m5-30 it serves `request_approval` through [approvals].
 *
 * The attempt, and so the issue, the project and the attempt directory, come from the request's token through
 * [grantOf], never from a field of the request: a token [grantOf] does not know, never given or revoked when its
 * attempt ended, is refused with exit 5, changes nothing and is not recorded, since it names no attempt.
 *
 * Every request is hostile (m5-16), since the agent can reach the socket without the tool process. In order: the
 * attempt's rate limit ([BrokerRules.RATE_LIMIT] requests in [BrokerRules.RATE_WINDOW]), a [BrokerRequest.requestId]
 * whose replay gets the first reply back and changes nothing, every key known and belonging to the tool, the operator's
 * tools ([BrokerRules.HUMAN_TOOLS]) refused as a human's call, a size cap per request ([BrokerRules.maxBytes]), the
 * issue precondition, then the checks of the tool itself, among them a move only to [BrokerRules.AGENT_STATES]. Every
 * call of a live attempt is recorded as [BrokerCall], a flood past the rate limit once per window.
 *
 * A queued request goes in the grant's attempt directory, where the drain takes it when the turn ends, and is recorded
 * through [sink] as the tool process recorded it before (`issue_move_requested`, `issue_comment_requested`,
 * `result_requested`, `followup_requested`). A failed record still queues the request and says so in the reply's
 * warning.
 */
class ToolBroker(
    private val grantOf: suspend (String) -> AttemptGrant?,
    private val sink: EventSink,
    /** The run's redactor, applied to every text before it is queued or answered. */
    private val redactor: Redactor,
    private val clock: Clock,
    private val io: CoroutineContext = Dispatchers.IO,
    /** The resource calls (m5-16); null serves none, and `request_resource` and `release_resource` are refused. */
    private val resources: BrokerResources? = null,
    /** The mid run approvals (m5-30); null serves none, and `request_approval` is refused. */
    private val approvals: ApprovalRequests? = null,
    /** Mid-turn iOS UI tests over the host broker; null refuses `run_ui_tests`. */
    private val uiTests: BrokerUiTests? = null,
) {
    private val ledgers = AttemptLedgers(clock)

    /**
     * Drops what the broker kept of [attemptId], once its token is revoked. Its writes are closed first, and this
     * returns once the ones in flight are done (Loop-160), so a later request queues nothing.
     */
    fun forget(attemptId: AttemptId) {
        // m5-31: the approved commands of the attempt still running are stopped first and waited for, within a bound,
        // while its gate still takes the record of their end. The revoke runs on Loop's io, so this blocks no loop.
        approvals?.let { requests -> runBlocking { requests.stopRuns(attemptId, RunStop.AttemptEnded) } }
        uiTests?.let { runner -> runBlocking { runner.stopRuns(attemptId) } }
        ledgers.forget(attemptId)
        approvals?.forget(attemptId)
        uiTests?.forget(attemptId)
    }

    /**
     * The turn of [attemptId] ended (m5-31): its approved commands still running are stopped and waited for, within a
     * bound, and none starts until [turnStarting], so none writes in the workspace while Loop applies the turn's
     * requests or verifies.
     */
    suspend fun turnEnded(attemptId: AttemptId) {
        approvals?.stopRuns(attemptId, RunStop.TurnEnded)
        uiTests?.stopRuns(attemptId)
    }

    /** A turn of [attemptId] starts (m5-31): its approved commands may start again. */
    fun turnStarting(attemptId: AttemptId) {
        approvals?.resumeRuns(attemptId)
        uiTests?.resumeRuns(attemptId)
    }

    /** Answers one protocol [line], always with one reply line. */
    suspend fun answer(line: String): String {
        val json =
            try {
                brokerJson.parseToJsonElement(line) as? JsonObject
            } catch (e: SerializationException) {
                null
            } ?: return encodeReply(BrokerReply.refused(NOT_A_REQUEST, BrokerReply.EXIT_REJECTED_ARGUMENT))
        return encodeReply(handle(json, line.toByteArray().size))
    }

    /** Answers [request] as if it came as its protocol line. */
    suspend fun handle(request: BrokerRequest): BrokerReply {
        val line = encodeRequest(request)
        return handle(brokerJson.parseToJsonElement(line) as JsonObject, line.toByteArray().size)
    }

    private suspend fun handle(
        json: JsonObject,
        bytes: Int,
    ): BrokerReply {
        val live = json.string("token")?.let { grantOf(it) } ?: return BrokerReply.refused(NOT_LIVE, BrokerReply.EXIT_NOT_LIVE)
        // Read once: a call that is still answered when the next turn starts belongs to the turn it came in.
        val turn = live.activeTurn()
        val grant = live.copy(activeTurn = { turn })
        // Loop-160: a token revoked while this request was on its way has no ledger any more.
        val ledger = ledgers.of(grant.attemptId) ?: return BrokerReply.refused(NOT_LIVE, BrokerReply.EXIT_NOT_LIVE)
        val call = Call(grant, json, BrokerRules.label(json.string("tool").orEmpty()), json.string("request_id"))
        when (val admission = ledger.admit(clock.now())) {
            is AttemptLedger.Admission.Limited -> {
                val outcome = refuse(RATE_LIMITED, "rate_limited", BrokerReply.EXIT_FAILURE)
                if (admission.record) record(call, outcome)
                return outcome.reply
            }
            AttemptLedger.Admission.Admitted -> Unit
        }
        val requestId =
            call.requestId?.takeIf(BrokerRules::isRequestId)
                ?: return refuse(NO_REQUEST_ID, "invalid_request_id", BrokerReply.EXIT_REJECTED_ARGUMENT)
                    .also { recordOnce(ledger, call, it) }
                    .reply
        when (val replay = ledger.replayOf(requestId)) {
            AttemptLedger.Replay.First -> Unit
            AttemptLedger.Replay.Full ->
                return refuse(TOO_MANY_IDS, "too_many_requests", BrokerReply.EXIT_FAILURE).also { recordOnce(ledger, call, it) }.reply
            is AttemptLedger.Replay.Of -> {
                if (ledger.records(BrokerCall.REPLAYED, clock.now())) record(call, Outcome(replay.reply, null), BrokerCall.REPLAYED)
                return replay.reply
            }
        }
        var outcome: Outcome? = null
        try {
            outcome = decide(grant, ledger, json, call.tool, bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            outcome = refuse("the broker failed: ${describe(e)}. $NOTHING_QUEUED", FAILURE, BrokerReply.EXIT_FAILURE)
        } finally {
            // Loop-160: a transient failure, or a request stopped on its way, is not kept, so a retry runs again.
            val settled = outcome
            if (settled == null) {
                ledger.settle(requestId, BrokerReply.refused(STOPPED, BrokerReply.EXIT_FAILURE), keep = false)
            } else {
                ledger.settle(requestId, settled.reply, keep = settled.reason !in TRANSIENT)
            }
        }
        if (outcome.reason == null) record(call, outcome) else recordOnce(ledger, call, outcome)
        return outcome.reply
    }

    /** Records the refusal [outcome] of [call] when it is the first of its reason in the window (Loop-160). */
    private suspend fun recordOnce(
        ledger: AttemptLedger,
        call: Call,
        outcome: Outcome,
    ) {
        if (ledger.records(outcome.reason ?: BrokerCall.REFUSED, clock.now())) record(call, outcome)
    }

    /** The checks every request goes through, then its tool's. */
    private suspend fun decide(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        json: JsonObject,
        tool: String,
        bytes: Int,
    ): Outcome {
        BrokerRules.unknownKey(json)?.let { key ->
            return refuse(
                "the field \"${BrokerRules.label(key)}\" is not one of the broker protocol: a request never names an issue, " +
                    "an attempt or a project, its token does. $NOTHING_QUEUED",
                "unknown_field",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        val name = json.string("tool")
        if (name in BrokerRules.HUMAN_TOOLS) {
            return refuse(
                "$tool is a human's call, never an agent's. Ask with ask, or comment on the issue. $NOTHING_QUEUED",
                "human_only",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        if (name == null || name !in BrokerTools.ALL) {
            return refuse(
                "the broker serves no tool \"$tool\", only ${BrokerTools.ALL.joinToString(", ")}. $NOTHING_QUEUED",
                "unknown_tool",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        BrokerRules.foreignKey(name, json)?.let { key ->
            return refuse(
                "the field \"$key\" does not belong to a $name request. $NOTHING_QUEUED",
                "foreign_field",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        val max = BrokerRules.maxBytes(name)
        if (bytes > max) {
            return refuse(
                "the $name request is larger than ${max shr KIB_SHIFT} KiB. $NOTHING_QUEUED",
                "too_large",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        val request =
            try {
                brokerJson.decodeFromJsonElement(BrokerRequest.serializer(), json)
            } catch (e: SerializationException) {
                return refuse(WRONG_TYPE, "invalid", BrokerReply.EXIT_REJECTED_ARGUMENT)
            } catch (e: IllegalArgumentException) {
                return refuse(WRONG_TYPE, "invalid", BrokerReply.EXIT_REJECTED_ARGUMENT)
            }
        request.expectIssueIds?.let { expected ->
            if (grant.issueId !in expected) return Outcome(otherIssue(grant, request), "other_issue")
        }
        return when (name) {
            BrokerTools.MOVE -> move(grant, ledger, request)
            BrokerTools.COMMENT -> comment(grant, ledger, request)
            BrokerTools.SUBMIT_RESULT -> submit(grant, ledger, request)
            BrokerTools.ASK -> ask(grant, ledger, request)
            BrokerTools.FILE_FOLLOWUP -> followup(grant, ledger, request)
            BrokerTools.REQUEST_RESOURCE, BrokerTools.RELEASE_RESOURCE -> resource(grant, ledger, request, name)
            BrokerTools.REQUEST_APPROVAL -> approval(grant, ledger, request)
            BrokerTools.RUN_UI_TESTS -> runUiTests(grant, request)
            else -> toolOutput(grant, ledger, request)
        }
    }

    private suspend fun move(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        request: BrokerRequest,
    ): Outcome {
        val state = request.state ?: return missing("state")
        if (state !in grant.definedStates) {
            return refuse(
                "\"${redactor.redact(state.take(STATE_MAX))}\" is not a state of the issue's tracker. " +
                    "Valid states: ${grant.definedStates.joinToString(", ")}. $NOTHING_QUEUED",
                "undefined_state",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        val legal = BrokerRules.AGENT_STATES.filter { it in grant.definedStates }
        if (state !in legal) {
            return refuse(
                "an agent moves its issue to ${legal.joinToString(" or ")} only, never to \"$state\": every other move is a " +
                    "human's or Loop's. $NOTHING_QUEUED",
                "illegal_move",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        return queue(grant, ledger, request, ToolRequest.Move(state), IssueMoveRequested, mapOf(Tracker.TO to state)) {
            BrokerReply(ok = true, issue = grant.issueIdentifier)
        }
    }

    private suspend fun comment(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        request: BrokerRequest,
    ): Outcome {
        val text = request.text ?: return missing("text")
        val written = redactor.redact(text).trim()
        if (written.isEmpty()) return refuse("the comment is empty. $NOTHING_QUEUED", "invalid", BrokerReply.EXIT_REJECTED_ARGUMENT)
        val chars = written.length
        return queue(
            grant,
            ledger,
            request,
            ToolRequest.Comment(written),
            IssueCommentRequested,
            mapOf(Tracker.CHARS to chars.toString()),
        ) {
            BrokerReply(ok = true, issue = grant.issueIdentifier, chars = chars)
        }
    }

    private suspend fun submit(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        request: BrokerRequest,
    ): Outcome {
        val text = request.result ?: return missing("result")
        if (text.toByteArray().size > ResultFile.MAX_BYTES) {
            return refuse("the result is larger than 1 MiB. $NOTHING_QUEUED", "too_large", BrokerReply.EXIT_REJECTED_ARGUMENT)
        }
        val result =
            SubmittedResult.parse(text).getOrElse { error ->
                return refuse(
                    "the result is invalid: ${error.message}. Fix it and call submit_result again. $NOTHING_QUEUED",
                    "invalid",
                    BrokerReply.EXIT_REJECTED_ARGUMENT,
                )
            }
        val status = result.status.value
        return queue(grant, ledger, request, ToolRequest.Result(text), ResultRequested, mapOf(Results.STATUS to status)) {
            BrokerReply(ok = true, issue = grant.issueIdentifier, status = status)
        }
    }

    /**
     * An `ask` (m4-31): its question and options redacted and trimmed, blank options dropped, queued like a comment. A
     * second ask of the attempt, one already queued, is the structured failure `already_asked`.
     */
    private suspend fun ask(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        request: BrokerRequest,
    ): Outcome {
        val kind = request.kind ?: return missing("kind")
        if (kind !in BrokerRules.ASK_KINDS) {
            return refuse(
                "kind must be one of ${BrokerRules.ASK_KINDS.joinToString(", ")}. $NOTHING_QUEUED",
                "invalid",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        val question = redactor.redact(request.question ?: return missing("question")).trim()
        if (question.isEmpty()) return refuse("the question is empty. $NOTHING_QUEUED", "invalid", BrokerReply.EXIT_REJECTED_ARGUMENT)
        val options =
            request.options
                .orEmpty()
                .map { redactor.redact(it).trim() }
                .filter { it.isNotEmpty() }
        val recommendation = request.recommendation?.let { redactor.redact(it).trim() }?.takeIf { it.isNotEmpty() }
        return ledger.serial.withLock {
            if (alreadyAsked(grant)) {
                return@withLock structuredFailure(
                    grant,
                    "already_asked",
                    "You already asked a question in this attempt, and Loop posts one question per attempt. End your turn now.",
                )
            }
            queue(grant, ledger, request, ToolRequest.Ask(kind, question, options, recommendation), null, emptyMap()) {
                answered(
                    grant,
                    STATUS_PENDING,
                    "Queued your $kind question for ${grant.issueIdentifier}. End your turn now: when it ends, Loop posts the " +
                        "question on the issue, ends this attempt without verification and keeps your workspace, and the issue " +
                        "waits for a human's answer. Do not call ask again.",
                )
            }
        }
    }

    /** True when the attempt's queue already holds an `ask`. A queue that cannot be read holds none. */
    private suspend fun alreadyAsked(grant: AttemptGrant): Boolean =
        try {
            withContext(io) {
                ToolRequestQueue(grant.attemptDir).pending().any { it is QueuedRequest.Valid && it.request is ToolRequest.Ask }
            }
        } catch (e: IOException) {
            false
        }

    /**
     * A `file_followup` (m4-33): its title and body redacted and trimmed, queued and recorded as `followup_requested`.
     * Past [Followups.MAX_PER_ATTEMPT] in the attempt it is the structured failure `too_many_followups`.
     */
    private suspend fun followup(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        request: BrokerRequest,
    ): Outcome {
        val title = redactor.redact(request.title ?: return missing("title")).trim()
        if (title.isEmpty()) return refuse("the title is empty. $NOTHING_QUEUED", "invalid", BrokerReply.EXIT_REJECTED_ARGUMENT)
        val body = redactor.redact(request.body.orEmpty()).trim()
        return ledger.serial.withLock {
            val filed = ledger.followups
            if (Followups.refusal(filed) != null) {
                return@withLock structuredFailure(
                    grant,
                    "too_many_followups",
                    "You already filed $filed follow ups in this attempt, and Loop files at most ${Followups.MAX_PER_ATTEMPT} " +
                        "per attempt. Go on with your issue.",
                )
            }
            val chars = mapOf(Tracker.CHARS to title.length.toString())
            queue(grant, ledger, request, ToolRequest.Followup(title, body), FollowupRequested, chars) {
                answered(
                    grant,
                    STATUS_QUEUED,
                    "Queued a follow up of ${grant.issueIdentifier}. When this turn ends, Loop files it labelled " +
                        "${Followups.LABEL} and comments its id on ${grant.issueIdentifier}. Do not call file_followup again for it.",
                )
            }.also { if (it.reason == null) ledger.followups = filed + 1 }
        }
    }

    private suspend fun resource(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        request: BrokerRequest,
        tool: String,
    ): Outcome {
        val resources =
            resources ?: return refuse("loop run serves no resource. $NOTHING_QUEUED", "no_resources", BrokerReply.EXIT_REJECTED_ARGUMENT)
        val name = request.name ?: return missing("name")
        val answer =
            if (tool == BrokerTools.REQUEST_RESOURCE) {
                resources.request(grant, name, redactor, ledger.gate)
            } else {
                resources.release(grant, name, redactor, ledger.gate)
            }
        return Outcome(
            BrokerReply(ok = true, issue = grant.issueIdentifier, answer = answer.json, answerError = answer.error != null),
            answer.error,
        )
    }

    /**
     * A `request_approval` (m5-30): its action and reason redacted, then asked through [approvals], which answers inside
     * the turn, never through the request queue, and records through the attempt's gate (Loop-160). A deny list refusal
     * records its `policy_denied` once per entry in a window (Loop-179), the rule every refusal of the broker follows.
     */
    private suspend fun approval(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        request: BrokerRequest,
    ): Outcome {
        val approvals =
            approvals ?: return refuse("loop run serves no approval. $NOTHING_QUEUED", "no_approvals", BrokerReply.EXIT_REJECTED_ARGUMENT)
        val action = request.action ?: return missing("action")
        val reason = request.reason ?: return missing("reason")
        val attempt =
            ApprovalAttempt(
                projectId = grant.projectId,
                runId = grant.runId,
                issueId = grant.issueId,
                identifier = grant.issueIdentifier,
                attemptId = grant.attemptId,
                runner = grant.runner,
                commands = grant.approvals.commands,
                deny = grant.deny,
                timeout = grant.approvals.timeout,
                workspace = grant.workspace(),
                checks = grant.checks,
                network = grant.network,
                guard = grant.guard,
                issue = grant.issue,
                changedFiles = grant.changedFiles,
            )
        val answer =
            approvals.request(attempt, redactor.redact(action), redactor.redact(reason), ledger.gate) { entry ->
                ledger.records("$POLICY_DENIED_KEY$entry", clock.now())
            }
        return Outcome(
            BrokerReply(
                ok = true,
                issue = grant.issueIdentifier,
                answer = redactor.redact(answer.json),
                answerError = answer.error != null,
            ),
            answer.error,
        )
    }

    /** Runs the attempt's configured `ios_ui_test` check inside the turn over the host broker. */
    private suspend fun runUiTests(
        grant: AttemptGrant,
        request: BrokerRequest,
    ): Outcome {
        val runner =
            uiTests
                ?: return refuse(
                    "run_ui_tests is not enabled for this workflow. $NOTHING_QUEUED",
                    "no_ui_tests",
                    BrokerReply.EXIT_REJECTED_ARGUMENT,
                )
        val filters = request.onlyTesting.orEmpty()
        if (filters.size > IosTestIdentifiers.MAX_COUNT) {
            return refuse(
                "only_testing holds more than ${IosTestIdentifiers.MAX_COUNT} entries. $NOTHING_QUEUED",
                "invalid",
                BrokerReply.EXIT_REJECTED_ARGUMENT,
            )
        }
        val validated =
            filters.map { raw ->
                val trimmed = raw.trim()
                if (!IosTestIdentifiers.isValid(trimmed)) {
                    return refuse(
                        "only_testing holds invalid test identifier \"${redactor.redact(raw.take(60))}\". $NOTHING_QUEUED",
                        "invalid",
                        BrokerReply.EXIT_REJECTED_ARGUMENT,
                    )
                }
                trimmed
            }
        val answer = runner.run(grant, validated, redactor)
        return Outcome(
            BrokerReply(
                ok = true,
                issue = grant.issueIdentifier,
                answer = redactor.redact(answer.json),
                answerError = answer.error != null,
            ),
            answer.error,
        )
    }

    /** The full text of a reply the tool process trimmed (m3-14), kept for the attempt file. */
    private suspend fun toolOutput(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        request: BrokerRequest,
    ): Outcome {
        val tool = request.name ?: return missing("name")
        if (BrokerRules.label(tool) != tool || tool.isEmpty()) {
            return refuse("name must be the name of a tool. $NOTHING_QUEUED", "invalid", BrokerReply.EXIT_REJECTED_ARGUMENT)
        }
        val text = request.text ?: return missing("text")
        try {
            val saved =
                ledger.gate.write {
                    withContext(io) {
                        if (queueFull(grant.attemptDir)) return@withContext false
                        ToolOutputQueue(grant.attemptDir).save(SavedToolOutput(tool, redactor.redact(text)))
                        true
                    }
                } ?: return ended(grant)
            if (!saved) return full(grant)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NoSuchFileException) {
            return notLive(grant)
        } catch (e: Exception) {
            return refuse("cannot keep the full reply of $tool: ${describe(e)}. $NOTHING_QUEUED", QUEUE_FAILED, BrokerReply.EXIT_FAILURE)
        }
        return Outcome(BrokerReply(ok = true, issue = grant.issueIdentifier), null)
    }

    /**
     * Queues [toolRequest] in the grant's attempt directory, records [definition] with [data] when there is one, then
     * answers [ok]. An attempt whose gate is closed, at its end, queues nothing (Loop-160).
     */
    private suspend fun queue(
        grant: AttemptGrant,
        ledger: AttemptLedger,
        request: BrokerRequest,
        toolRequest: ToolRequest,
        definition: EventDefinition?,
        data: Map<String, String>,
        ok: () -> BrokerReply,
    ): Outcome {
        try {
            val queued =
                ledger.gate.write {
                    withContext(io) {
                        if (queueFull(grant.attemptDir)) return@withContext false
                        ToolRequestQueue(grant.attemptDir).enqueue(toolRequest)
                        true
                    }
                } ?: return ended(grant)
            if (!queued) return full(grant)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NoSuchFileException) {
            return notLive(grant)
        } catch (e: Exception) {
            return refuse(
                "cannot queue the ${toolRequest.kind} of ${grant.issueIdentifier}: ${describe(e)}. $NOTHING_QUEUED",
                QUEUE_FAILED,
                BrokerReply.EXIT_FAILURE,
            )
        }
        val reply = ok()
        definition ?: return Outcome(reply, null)
        val failure = record(event(grant, request.sessionId, request.turnId, definition, data))
        return Outcome(if (failure == null) reply else reply.copy(warning = "the store did not record it: ${describe(failure)}"), null)
    }

    /**
     * True when the queue of [attemptDir], its requests and its full replies, holds [BrokerRules.MAX_QUEUED_FILES]
     * files or more than [BrokerRules.MAX_QUEUED_BYTES] (Loop-160). Only the folders are listed and the sizes read,
     * never a file, and the count stops at the cap.
     */
    private fun queueFull(attemptDir: Path): Boolean {
        var files = 0
        var bytes = 0L
        for (name in listOf(REQUESTS_DIR, TOOL_OUTPUTS_DIR)) {
            val folder = attemptDir.resolve(name)
            if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) continue
            Files.newDirectoryStream(folder).use { entries ->
                for (entry in entries) {
                    files++
                    bytes += sizeOf(entry)
                    if (files >= BrokerRules.MAX_QUEUED_FILES || bytes > BrokerRules.MAX_QUEUED_BYTES) return true
                }
            }
        }
        return false
    }

    /** The size of [file], without following a link; 0 once it is gone, applied meanwhile. */
    private fun sizeOf(file: Path): Long =
        try {
            Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).size()
        } catch (e: IOException) {
            0L
        }

    /** The refusal of a request whose attempt queued what Loop takes in one turn, transient: the drain empties it. */
    private fun full(grant: AttemptGrant): Outcome =
        refuse(
            "attempt ${grant.attemptId.value.take(SHORT_ID)} already queued what Loop takes in one turn, " +
                "${BrokerRules.MAX_QUEUED_FILES} requests or ${BrokerRules.MAX_QUEUED_BYTES shr MIB_SHIFT} MiB: Loop applies " +
                "them when this turn ends, call again then. $NOTHING_QUEUED",
            QUEUE_FULL,
            BrokerReply.EXIT_FAILURE,
        )

    /** The refusal of a request that came once its attempt ended, after the last drain of its queue (Loop-160). */
    private fun ended(grant: AttemptGrant): Outcome =
        refuse(
            "attempt ${grant.attemptId.value.take(SHORT_ID)} ended before this request was queued: Loop applies no request " +
                "once an attempt's last turn is over. $NOTHING_QUEUED",
            "ended",
            BrokerReply.EXIT_NOT_LIVE,
        )

    private fun notLive(grant: AttemptGrant): Outcome =
        refuse(
            "attempt ${grant.attemptId.value.take(SHORT_ID)} is not live (its attempt directory is gone). $NOTHING_QUEUED",
            "not_live",
            BrokerReply.EXIT_NOT_LIVE,
        )

    /** Records the [BrokerCall] of [call]: [outcome] accepted or refused with its reason, or [kind] when given. */
    private suspend fun record(
        call: Call,
        outcome: Outcome,
        kind: String? = null,
    ) {
        val data =
            buildMap {
                put(BrokerCall.TOOL, call.tool)
                call.requestId?.let { put(BrokerCall.REQUEST_ID, BrokerRules.label(it, BrokerRules.REQUEST_ID_MAX)) }
                put(BrokerCall.OUTCOME, kind ?: if (outcome.reason == null) BrokerCall.ACCEPTED else BrokerCall.REFUSED)
                if (kind == null) outcome.reason?.let { put(BrokerCall.REASON, it) }
            }
        record(event(call.grant, call.json.string("session_id"), call.json.string("turn_id"), BrokerCall, data))
    }

    /** An event of [grant]'s active turn; [sessionId] and [turnId], the client's, count only when no turn started yet. */
    private fun event(
        grant: AttemptGrant,
        sessionId: String?,
        turnId: String?,
        definition: EventDefinition,
        data: Map<String, String>,
    ): RecordedEvent {
        val turn = grant.activeTurn()
        return definition.event(
            ts = clock.now(),
            projectId = grant.projectId,
            data = data,
            runId = grant.runId,
            issueId = grant.issueId,
            issueIdentifier = grant.issueIdentifier,
            attemptId = grant.attemptId,
            sessionId = if (turn != null) turn.sessionId else sessionId?.takeIf(::isLabel)?.let(::SessionId),
            turnId = if (turn != null) turn.turnId else turnId?.takeIf(::isLabel)?.let(::TurnId),
        )
    }

    /** Records [event]; the failure, null when it was recorded. */
    private suspend fun record(event: RecordedEvent): Throwable? =
        try {
            sink.record(event).exceptionOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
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

    /** The answer of a tool that answers JSON (m4-31, m4-33), redacted: [status], then [message]. */
    private fun answered(
        grant: AttemptGrant,
        status: String,
        message: String,
    ): BrokerReply = BrokerReply(ok = true, issue = grant.issueIdentifier, answer = json(status, message))

    /** A structured failure of a tool that answers JSON: status `error`, its [code] and [message], nothing queued. */
    private fun structuredFailure(
        grant: AttemptGrant,
        code: String,
        message: String,
    ): Outcome =
        Outcome(
            BrokerReply(
                ok = true,
                issue = grant.issueIdentifier,
                answer = json(STATUS_ERROR, "$message $NOTHING_QUEUED", "error" to code),
                answerError = true,
            ),
            code,
        )

    private fun json(
        status: String,
        message: String,
        vararg fields: Pair<String, String>,
    ): String {
        val all = listOf("status" to status) + fields + ("message" to message)
        return redactor.redact(JsonObject(all.associate { (key, value) -> key to JsonPrimitive(value) }).toString())
    }

    private fun missing(field: String): Outcome =
        refuse("$field is required, a string. $NOTHING_QUEUED", "missing_field", BrokerReply.EXIT_REJECTED_ARGUMENT)

    private fun refuse(
        message: String,
        reason: String,
        exit: Int,
    ): Outcome = Outcome(BrokerReply.refused(message, exit), reason)

    private fun describe(error: Throwable): String =
        redactor.redact((error.message ?: error::class.simpleName ?: "unknown error").trimEnd('.'))

    /** A session or turn id the event can carry: short, letters, digits, `-` and `_` only. */
    private fun isLabel(value: String): Boolean =
        value.length <= LABEL_MAX && value.isNotEmpty() && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    /** The reply to a request, and the reason of a refusal or structured failure, null when it was accepted. */
    private data class Outcome(
        val reply: BrokerReply,
        val reason: String?,
    )

    /** One call of a live attempt, as it came: what its [BrokerCall] records. */
    private class Call(
        val grant: AttemptGrant,
        val json: JsonObject,
        val tool: String,
        val requestId: String?,
    )

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
        const val NOTHING_QUEUED = "Nothing queued."
        const val NOT_A_REQUEST = "the request is not a broker request. $NOTHING_QUEUED"
        const val NOT_LIVE =
            "the token is not one of a live attempt: the attempt ended, or the token is not one Loop gave. $NOTHING_QUEUED"
        val RATE_LIMITED =
            "more than ${BrokerRules.RATE_LIMIT} requests in ${BrokerRules.RATE_WINDOW.inWholeSeconds} s from this attempt: " +
                "wait, then call again. $NOTHING_QUEUED"
        val NO_REQUEST_ID =
            "request_id is required, letters, digits, - and _, at most ${BrokerRules.REQUEST_ID_MAX} characters. $NOTHING_QUEUED"
        val TOO_MANY_IDS = "this attempt sent ${BrokerRules.REQUESTS_PER_ATTEMPT} requests already, the most it may. $NOTHING_QUEUED"
        const val WRONG_TYPE =
            "a field of the request has the wrong type: every field is a string, expect_issue_ids and options lists of strings. " +
                NOTHING_QUEUED
        const val STOPPED = "the broker stopped before it answered. $NOTHING_QUEUED"
        const val FAILURE = "failure"
        const val QUEUE_FAILED = "queue_failed"
        const val QUEUE_FULL = "queue_full"
        private const val MIB_SHIFT = 20

        /**
         * The reasons of a failure a retry may not meet, never kept for a replay (Loop-160). A store failure of the
         * resources and of the approvals shares one code (Loop-179).
         */
        val TRANSIENT = setOf(FAILURE, QUEUE_FAILED, QUEUE_FULL, BrokerResources.STORE_ERROR, ApprovalRequests.STORE_ERROR)

        /** What a recorded `policy_denied` of a deny list entry is kept under in the ledger's window, before the entry id. */
        const val POLICY_DENIED_KEY = "policy_denied:"
        const val STATUS_PENDING = "pending"
        const val STATUS_QUEUED = "queued"
        const val STATUS_ERROR = "error"
        const val SHORT_ID = 8
        const val STATE_MAX = 80
        const val LABEL_MAX = 128
        const val KIB_SHIFT = 10
    }
}
