package loop.core.broker

import loop.api.AttemptId
import loop.api.DenyEntry
import loop.api.ProjectId
import loop.api.ResourceDeclaration
import loop.api.RunId
import loop.api.SessionId
import loop.api.TurnId
import loop.core.approvals.ApprovalsConfig
import loop.core.approvals.GuardConfig
import loop.core.approvals.IssueFacts
import loop.core.sandbox.DenyList
import loop.core.sandbox.NetworkConfig
import loop.core.verify.CheckRunner
import loop.core.workflow.CheckConfig
import java.nio.file.Path
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/** The ids of one turn, always taken together, so no reader sees the session of one turn with the id of another. */
data class TurnIds(
    val sessionId: SessionId,
    val turnId: TurnId,
)

/**
 * What `loop run` knows of one live attempt (m5-15), the only source of the attempt and the issue a broker request
 * acts on: [issueId] is the core id, [issueIdentifier] the one a reply names, [attemptDir] the attempt directory its
 * requests are queued in, and [definedStates] the states of the issue's own tracker, which a `move` must name. Since
 * m5-16 [resources] are the `resources:` of the workflow the attempt started with, the ones its tool config snapshot
 * lists, which `request_resource` and `release_resource` may name. Since m5-30 [runner] is the attempt's runner kind,
 * [approvals] the `approvals:` and [deny] the deny list of that workflow, which `request_approval` reads. Since m5-31
 * [workspace] gives the attempt's workspace once it exists, where an approved command runs, and [checks] the check
 * runner of the attempt's workflow, which runs it. Since m5-33 [network] is the `sandbox.network` of that workflow when
 * its processes run in the sandbox, null when they do not: the attempt then gets a network proxy ([NetworkProxyBroker]).
 * Since m5-36 [guard] is that workflow's `guard:`, which judges its approval requests first, null for none. Since m5-44
 * the guard reads the [issue]'s title and criteria, and [changedFiles], the files the agent changed in the workspace
 * since the attempt started, null when they cannot be read.
 */
data class AttemptGrant(
    val projectId: ProjectId,
    val runId: RunId,
    val attemptId: AttemptId,
    val issueId: String,
    val issueIdentifier: String,
    val attemptDir: Path,
    val definedStates: List<String>,
    val resources: List<ResourceDeclaration> = emptyList(),
    val runner: String = "",
    val approvals: ApprovalsConfig = ApprovalsConfig(),
    val deny: List<DenyEntry> = DenyList.BUILT_IN,
    val workspace: () -> Path? = { null },
    val checks: () -> CheckRunner? = { null },
    val network: NetworkConfig? = null,
    val guard: GuardConfig? = null,
    val issue: IssueFacts = IssueFacts.NONE,
    val changedFiles: suspend () -> List<String>? = { emptyList() },
    /** The first `ios_ui_test` check configured for this attempt's kind, null when none is configured. */
    val iosUiTestCheck: CheckConfig.IosUiTest? = null,
    /**
     * The turn that runs now, the one a call is recorded with. Between two turns it is still the one that ended last;
     * null before the first turn of the attempt, or of the session after a rotation, started.
     */
    val activeTurn: () -> TurnIds? = { null },
)

/**
 * What the orchestrator asks of the broker (m5-15): a token for an attempt when it starts, revoked when it ends.
 * [grant] returns the env through which the attempt's processes reach the broker, [BrokerEnv.SOCKET] and
 * [BrokerEnv.TOKEN].
 */
interface AttemptBroker {
    fun grant(grant: AttemptGrant): Map<String, String>

    fun revoke(attemptId: AttemptId)

    /** m5-31: a turn of the attempt starts, so a command a human approved may start again. */
    fun turnStarting(attemptId: AttemptId) {}

    /**
     * m5-31: a turn of the attempt ended. The approved commands it started and still running are stopped, and this
     * returns once they ended or a bound passed, before Loop applies the turn's requests and verifies.
     */
    suspend fun turnEnded(attemptId: AttemptId) {}
}

/**
 * The tokens of `loop run` (m5-15): one random token of [TOKEN_BYTES] bytes per live attempt, held in memory only,
 * never written. A second grant of an attempt replaces its first token, and [revoke] forgets the attempt's token, so
 * [of] gives null for it from then on, like for a token it never gave.
 */
class AttemptTokens(
    private val random: SecureRandom = SecureRandom(),
) {
    private val grants = ConcurrentHashMap<String, AttemptGrant>()

    /** A new token for [grant], its hex text. */
    fun grant(grant: AttemptGrant): String {
        revoke(grant.attemptId)
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        val token = HexFormat.of().formatHex(bytes)
        grants[token] = grant
        return token
    }

    fun revoke(attemptId: AttemptId) {
        grants.entries.removeIf { it.value.attemptId == attemptId }
    }

    /** The grant of [token], null when the token is unknown or revoked. */
    fun of(token: String): AttemptGrant? = grants[token]

    companion object {
        /** 256 bits, over the 128 the spec asks for. */
        const val TOKEN_BYTES = 32
    }
}

/**
 * The broker of `loop run` as the orchestrator sees it: [tokens] reached through the socket at [socket]. A revoke
 * also tells [revoked], the [ToolBroker]'s `forget`, so what the broker kept of the attempt goes with its token (m5-16).
 * The turns' ends and starts go to [turns], the [ToolBroker] (m5-31).
 */
class SocketBroker(
    private val socket: Path,
    private val tokens: AttemptTokens,
    private val revoked: (AttemptId) -> Unit = {},
    private val turns: ToolBroker? = null,
) : AttemptBroker {
    override fun turnStarting(attemptId: AttemptId) {
        turns?.turnStarting(attemptId)
    }

    override suspend fun turnEnded(attemptId: AttemptId) {
        turns?.turnEnded(attemptId)
    }

    override fun grant(grant: AttemptGrant): Map<String, String> =
        mapOf(BrokerEnv.SOCKET to socket.toString(), BrokerEnv.TOKEN to tokens.grant(grant))

    override fun revoke(attemptId: AttemptId) {
        tokens.revoke(attemptId)
        revoked(attemptId)
    }
}
