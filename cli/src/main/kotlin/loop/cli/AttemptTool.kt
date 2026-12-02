package loop.cli

import com.github.ajalt.clikt.core.ProgramResult
import loop.api.AttemptId
import loop.api.ProjectId
import loop.core.broker.BrokerClient
import loop.core.broker.BrokerEnv
import loop.core.broker.BrokerReply
import loop.core.broker.BrokerReplyLost
import loop.core.broker.BrokerRequest
import loop.core.trackers.NamespacedId
import loop.mcp.ToolReply
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What the `loop tool` commands share (plan D11, U2, m1-23): the attempt environment, the tool
 * config snapshot and the broker of `loop run`. It never reads `WORKFLOW.md` and builds no tracker:
 * a tool only validates and sends, and Loop applies the request host side when the turn ends. Since
 * m5-16 it never opens the store and writes nothing under `LOOP_HOME`: every call goes over the
 * broker, which checks the attempt is live, queues and records. [name] prefixes every refusal line, and every refusal that
 * queued nothing ends with `Nothing queued.`. A refusal prints one redacted line to stderr and exits
 * with its code. The redactor stays the fallback one (the Anthropic keys and the token patterns): no
 * credential is reachable inside an agent.
 */
internal class AttemptTool(
    private val name: String,
    private val host: Host,
    private val scope: RedactorScope,
    private val echoErr: (String) -> Unit,
) {
    /** The attempt of the environment, as the snapshot at [configPath] describes its project. */
    class Env(
        val attemptId: AttemptId,
        /** `LOOP_ISSUE_ID`, the native id of the issue (m4-12). */
        val issueId: String,
        val issueName: String,
        val configPath: Path,
        val config: ToolConfig,
        /** `LOOP_TRACKER_ID`, the tracker of the issue (m4-12), null when the attempt was started without it. */
        val trackerId: String? = null,
        /**
         * The issue as the core names it (m4-47), read from [trackerId] and [issueId] by the snapshot's trackers, null
         * with a snapshot written before m4-47.
         */
        val issue: NamespacedId? = null,
    ) {
        val projectId: ProjectId get() = config.projectId

        /**
         * True when the core id [issueId] of an `attempt_started` event is this issue. Since m4-47 the core reads it
         * with [issue], a bare id being the primary tracker's. With a snapshot written before m4-47: its namespaced id
         * `<LOOP_TRACKER_ID>:<LOOP_ISSUE_ID>` (m4-12), or the bare id an attempt started before m4-12 carries.
         */
        fun owns(issueId: String): Boolean {
            val ids = config.ids
            if (ids != null && issue != null) return ids.isIssue(issueId, issue)
            return issueId == this.issueId || (trackerId != null && issueId == "$trackerId:${this.issueId}")
        }

        /**
         * The core ids [owns] takes for this issue, which a broker request carries as its precondition (m5-15): the
         * namespaced id and, for the primary tracker's issue, its bare id; with a snapshot written before m4-47,
         * `LOOP_ISSUE_ID` and `<LOOP_TRACKER_ID>:<LOOP_ISSUE_ID>`.
         */
        fun coreIds(): List<String> {
            val ids = config.ids
            if (ids != null && issue != null) return listOfNotNull(issue.value, issue.bareFor(ids.primary))
            return listOfNotNull(issueId, trackerId?.let { "$it:$issueId" })
        }

        /** The attempt directory, the folder of the snapshot, which holds the request queue. */
        val attemptDir: Path get() = configPath.parent
    }

    fun refuse(
        message: String,
        code: Int,
    ): Nothing {
        echoErr(scope.redactor.redact("loop tool $name: $message"))
        throw ProgramResult(code)
    }

    fun redact(text: String): String = scope.redactor.redact(text)

    /** Prints one redacted warning line to stderr, which fails nothing (m4-25). */
    fun warn(message: String) {
        echoErr(redact("loop tool $name: $message"))
    }

    /** Reads the attempt environment and the tool config snapshot at `LOOP_TOOL_CONFIG`. */
    fun env(): Env {
        val attemptId = host.env(ENV_ATTEMPT_ID) ?: refuse(NOT_IN_ATTEMPT, EXIT_NOT_IN_ATTEMPT)
        val issueId = host.env(ENV_ISSUE_ID) ?: refuse(NOT_IN_ATTEMPT, EXIT_NOT_IN_ATTEMPT)
        val configPath = host.env(ENV_TOOL_CONFIG)?.let { Path(it) } ?: refuse(NOT_IN_ATTEMPT, EXIT_NOT_IN_ATTEMPT)
        val config =
            readToolConfig(configPath).getOrElse { error ->
                when (error) {
                    is ToolConfigError.UnknownVersion ->
                        refuse(
                            "the attempt config at $configPath has version ${error.version}, " +
                                "this loop reads version $TOOL_CONFIG_VERSION. Update the loop launcher on PATH. $NOTHING_QUEUED",
                            EXIT_NOT_IN_ATTEMPT,
                        )
                    else ->
                        refuse(
                            "cannot read the attempt config at $configPath: ${error.sentence()}. " +
                                "The attempt may have ended; Loop removes this file when an attempt finishes. $NOTHING_QUEUED",
                            EXIT_NOT_IN_ATTEMPT,
                        )
                }
            }
        val trackerId = host.env(ENV_TRACKER_ID)
        // m4-47: no LOOP_TRACKER_ID means the primary tracker, and a tracker the project does not have is refused.
        val issue = config.ids?.ofAgent(trackerId, issueId)?.getOrElse { refuse("${it.message}. $NOTHING_QUEUED", EXIT_NOT_LIVE) }
        return Env(AttemptId(attemptId), issueId, host.env(ENV_ISSUE_IDENTIFIER) ?: issueId, configPath, config, trackerId, issue)
    }

    /**
     * Sends [request] to the broker of `loop run` (m5-15) with the attempt's token, `LOOP_BROKER_TOKEN`, over the socket
     * at `LOOP_BROKER_SOCKET`, and returns its reply once the request is handled. Each call carries a fresh request id
     * (m5-16), so a replay of the line changes nothing. The broker picks the attempt and the issue from the token alone;
     * the issue of [env] is a precondition, refused when the token is of another issue. A refusal of the broker is
     * refused here with the broker's message and exit code; a broker that cannot be reached, its `loop run` gone, exits
     * 5. A store that did not record the request warns.
     *
     * Since Loop-160 a reply lost once the request was sent is asked again once, with the same request id and within
     * the same [timeout], so the broker gives the first reply instead of queueing twice. When that fails too, the
     * refusal says the request may have been queued, never that nothing was, and ends with [lost], what to do next:
     * since m5-32 `request_approval` says its request stands and a repeat call only polls it.
     */
    suspend fun send(
        env: Env,
        request: BrokerRequest,
        timeout: Duration = BrokerClient.TIMEOUT,
        lost: String = MAY_APPLY_TWICE,
    ): BrokerReply {
        val socket = host.env(ENV_BROKER_SOCKET)?.takeIf { it.isNotBlank() } ?: refuse(NO_BROKER, EXIT_NOT_IN_ATTEMPT)
        val token = host.env(ENV_BROKER_TOKEN)?.takeIf { it.isNotBlank() } ?: refuse(NO_BROKER, EXIT_NOT_IN_ATTEMPT)
        val sent =
            request.copy(
                token = token,
                sessionId = host.env(ENV_SESSION_ID),
                turnId = host.env(ENV_TURN_ID),
                expectIssueIds = env.coreIds(),
                expectIssue = env.issueName,
                requestId = UUID.randomUUID().toString(),
            )
        val deadline = TimeSource.Monotonic.markNow() + timeout
        var result = BrokerClient(Path(socket), timeout).send(sent)
        val left = -deadline.elapsedNow()
        if (result.exceptionOrNull() is BrokerReplyLost && left >= MIN_RETRY) result = BrokerClient(Path(socket), left).send(sent)
        val reply =
            result.getOrElse { error ->
                if (error is BrokerReplyLost) {
                    refuse(
                        "loop run got the request over its socket at $socket but its reply was lost: ${error.sentence()}. $lost",
                        EXIT_FAILURE,
                    )
                }
                refuse(
                    "cannot reach loop run over its socket at $socket: ${error.sentence()}. " +
                        "The attempt may have ended. $NOTHING_QUEUED",
                    EXIT_NOT_LIVE,
                )
            }
        if (!reply.ok) refuse(reply.message ?: "loop run refused the request. $NOTHING_QUEUED", reply.exit ?: EXIT_FAILURE)
        reply.warning?.let { warn("queued, but $it.") }
        return reply
    }

    /**
     * Sends [request] to the broker (m5-16) for a tool that answers JSON, `ask`, `file_followup` and the resource
     * tools: the broker's answer as the reply, a tool error when it is a structured failure.
     */
    suspend fun answer(
        env: Env,
        request: BrokerRequest,
        timeout: Duration = BrokerClient.TIMEOUT,
        lost: String = MAY_APPLY_TWICE,
    ): ToolReply {
        val reply = send(env, request, timeout, lost)
        val answer = reply.answer ?: refuse("loop run answered the ${request.tool} call without an answer. $NOTHING_QUEUED", EXIT_FAILURE)
        return ToolReply(answer, isError = reply.answerError == true)
    }

    companion object {
        const val EXIT_FAILURE = 1
        const val EXIT_REJECTED_ARGUMENT = 2
        const val EXIT_STORE = 3
        const val EXIT_NOT_IN_ATTEMPT = 4
        const val EXIT_NOT_LIVE = 5

        /** What every tool prints after a successful queue. */
        const val APPLIED_WHEN_TURN_ENDS = "Loop applies this in the tracker when this turn ends. Do not run it again."

        /** What a reply lost once the request was sent tells the agent, unless the tool says otherwise. */
        const val MAY_APPLY_TWICE = "The request may have been queued, so calling again may apply it twice."

        /** How every refusal ends: a tool only ever queues, so nothing else could have happened. */
        const val NOTHING_QUEUED = "Nothing queued."
        private const val ENV_ATTEMPT_ID = "LOOP_ATTEMPT_ID"
        private const val ENV_ISSUE_ID = "LOOP_ISSUE_ID"
        private const val ENV_ISSUE_IDENTIFIER = "LOOP_ISSUE_IDENTIFIER"
        private const val ENV_TRACKER_ID = "LOOP_TRACKER_ID"
        private const val ENV_SESSION_ID = "LOOP_SESSION_ID"
        private const val ENV_TURN_ID = "LOOP_TURN_ID"
        private const val ENV_TOOL_CONFIG = "LOOP_TOOL_CONFIG"
        private const val ENV_BROKER_SOCKET = BrokerEnv.SOCKET
        private const val ENV_BROKER_TOKEN = BrokerEnv.TOKEN

        /** The least time left for the one retry of a lost reply. */
        private val MIN_RETRY = 1.seconds
        private const val NO_BROKER =
            "not inside an attempt. Run it from the agent process Loop started, " +
                "where LOOP_BROKER_SOCKET and LOOP_BROKER_TOKEN are set. $NOTHING_QUEUED"
        private const val NOT_IN_ATTEMPT =
            "not inside an attempt. Run it from the agent process Loop started, " +
                "where LOOP_ATTEMPT_ID, LOOP_ISSUE_ID and LOOP_TOOL_CONFIG are set. $NOTHING_QUEUED"
    }
}
