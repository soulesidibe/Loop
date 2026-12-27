package loop.runner.codex

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import loop.api.AgentRunner
import loop.api.AgentSession
import loop.api.AttemptContext
import loop.api.DenyEntry
import loop.api.PluginProfile
import loop.api.ProfileKey
import loop.api.ProfileType
import loop.api.RunnerCapabilities
import loop.api.RunnerConfigException
import loop.api.RunnerEvent
import loop.api.RunnerEvent.Output.Stream
import loop.api.RunnerSandbox
import loop.api.SessionId
import loop.api.TurnId
import loop.runner.codex.protocol.CodexJson
import loop.runner.codex.protocol.v2.CodexErrorInfo
import loop.runner.codex.protocol.v2.TurnCompletedNotification
import loop.runner.codex.protocol.v2.TurnError
import loop.runner.codex.protocol.v2.TurnStatus
import loop.runner.process.DeniedCommands
import loop.runner.process.HoldoutFolder
import loop.runner.process.KeychainProbes
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEnding
import loop.runner.process.ProcessEvent
import loop.runner.process.ProcessGroupLauncher
import loop.runner.process.SandboxLaunch
import loop.runner.process.UnreportedEndings
import loop.runner.process.agentEnvironment
import loop.runner.process.resolveAddedEnv
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.isDirectory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The settings of the Codex runner, from `runners.codex` ([of], m3-17): [command] is split into [argv], its words, and
 * run with no shell (m3-20). [readTimeout] (`read_timeout_ms`) is how long the runner waits for the answer to each
 * request it writes, [turnTimeout] (`turn_timeout_ms`) how long a started turn may go without a protocol message
 * (m3-19, spec 10.6). [strictMcp] (`strict_mcp`, m3-20 after bl-72) starts every thread with each MCP server of the
 * Codex config disabled and the `apps`, `plugins` and `computer_use` features off, so the agent gets no MCP server.
 * [holdoutDir] is Loop's holdout folder (m2-14), given by the host through plugin loading, whose reads and edits the
 * approval rules refuse (m3-20); null refuses none. [model] (`model`, bl-141) is sent as the `model` of `thread/start`, so the thread runs the model
 * the workflow names rather than the one of the operator's Codex config; null sends none and keeps Codex's choice.
 * [readOnly] (bl-214, no profile key) is the posture of the merge risk reviewer, [CodexRiskReviewer]: the thread runs
 * on the `read-only` sandbox and every command and file change approval is declined, see [ServerRequestPolicy].
 * [noTools] (Loop-361, no profile key) is the guard model's: a read only thread whose `config` turns off the shell, the
 * image viewer and the web search, so the model reads only its prompt, see [StartupHandshake].
 * [denyList] is the deny list the core hands over (m5-09), which the approval answers and the exec policy rules check
 * state and each `policy_denied` event names an entry of; the shared [DeniedCommands] list when the runner is built
 * without it.
 */
data class CodexAppServerSettings(
    val command: String = DEFAULT_COMMAND,
    val turnTimeout: Duration = 1.hours,
    val readTimeout: Duration = 5.seconds,
    val strictMcp: Boolean = true,
    val holdoutDir: Path? = null,
    val model: String? = null,
    val readOnly: Boolean = false,
    val denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
    val noTools: Boolean = false,
) {
    /** [command] split into the words the runner launches, see [CommandWords]; throws [RunnerConfigException]. */
    val argv: List<String> get() = CommandWords.of(command, "runners.$SECTION.command")

    companion object {
        /** The `runner.kind` of the Codex runner. */
        const val KIND = "codex-app-server"

        /**
         * The host names Codex's runtime needs beside the basic ones (m5-11), declared by the runner: the folder of its
         * login, config and rules. The agent and the merge risk reviewer keep them, see [agentEnvironment].
         */
        val RUNTIME_ENV_NAMES: Set<String> = setOf("CODEX_HOME")

        /** The key of its section under `runners`, the spec's `codex` object (5.3.6). */
        const val SECTION = "codex"

        /** The spec's default `codex.command` (5.3.6). */
        const val DEFAULT_COMMAND = "codex app-server"

        /** The longest `turn_timeout_ms` and `read_timeout_ms`, one day, as for the claude-code runner. */
        const val MAX_TIMEOUT_MS: Long = 86_400_000

        /**
         * A `command` whose [argv] is [words] (bl-214): each word in single quotes, a single quote in a word written as
         * `'\''`, so a host can start the absolute path it resolved and keep the rest of the operator's command.
         */
        fun commandOf(words: List<String>): String = words.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }

        /**
         * The profile of `runners.codex`: `command` (m3-17), the two timeouts with the spec's defaults (5.3.6) and
         * their limits (m3-19), `strict_mcp`, true by default as for the claude-code runner (bl-72, m3-20), and
         * `model`, with no default (bl-141). No secret.
         */
        val PROFILE: PluginProfile =
            CodexAppServerSettings().let { defaults ->
                PluginProfile(
                    keys =
                        listOf(
                            ProfileKey("command", ProfileType.STRING, default = DEFAULT_COMMAND),
                            ProfileKey("turn_timeout_ms", ProfileType.INTEGER, default = "${defaults.turnTimeout.inWholeMilliseconds}"),
                            ProfileKey("read_timeout_ms", ProfileType.INTEGER, default = "${defaults.readTimeout.inWholeMilliseconds}"),
                            ProfileKey("strict_mcp", ProfileType.BOOLEAN, default = "${defaults.strictMcp}"),
                            ProfileKey("model", ProfileType.STRING),
                        ),
                    limits = mapOf("turn_timeout_ms" to 1L..MAX_TIMEOUT_MS, "read_timeout_ms" to 1L..MAX_TIMEOUT_MS),
                )
            }

        /**
         * Reads the section `runners.codex` as written: `command`, a string, [DEFAULT_COMMAND] when absent, null or
         * blank, as the profile check treats a blank value, refused when [CommandWords] cannot split it;
         * `turn_timeout_ms` and `read_timeout_ms`, positive integers, quoted or not, their defaults when absent, null or
         * blank; `strict_mcp`, `true` or `false` in any case, bare or quoted, true when absent, null or blank; `model`,
         * a string, trimmed, none when absent, null or blank. Throws [RunnerConfigException] naming the key.
         * [holdoutDir] is the host's holdout folder, [denyList] the deny list the core hands over (m5-09).
         */
        fun of(
            config: Map<String, Any?>,
            holdoutDir: Path? = null,
            denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
        ): CodexAppServerSettings {
            val defaults = CodexAppServerSettings()
            val command =
                when (val value = config["command"]) {
                    null -> DEFAULT_COMMAND
                    is String -> value.takeIf { it.isNotBlank() } ?: DEFAULT_COMMAND
                    else -> throw RunnerConfigException("runners.$SECTION.command must be a string")
                }
            CommandWords.of(command, "runners.$SECTION.command")
            return CodexAppServerSettings(
                command = command,
                turnTimeout = config.millis("turn_timeout_ms") ?: defaults.turnTimeout,
                readTimeout = config.millis("read_timeout_ms") ?: defaults.readTimeout,
                strictMcp = config.boolean("strict_mcp") ?: defaults.strictMcp,
                holdoutDir = holdoutDir,
                denyList = denyList,
                model =
                    when (val value = config["model"]) {
                        null -> null
                        is String -> value.trim().takeIf { it.isNotEmpty() }
                        else -> throw RunnerConfigException("runners.$SECTION.model must be a string")
                    },
            )
        }

        private fun Map<String, Any?>.boolean(key: String): Boolean? {
            val value = get(key)?.takeUnless { it is String && it.isBlank() } ?: return null
            return ProfileType.booleanOf(value) ?: throw RunnerConfigException("runners.$SECTION.$key must be a boolean")
        }

        private fun Map<String, Any?>.millis(key: String): Duration? {
            val text =
                when (val value = get(key)) {
                    null -> return null
                    is String -> value.takeIf { it.isNotBlank() }?.trim() ?: return null
                    is Int, is Long -> value.toString()
                    else -> null
                }
            return text?.toLongOrNull()?.takeIf { it > 0 }?.milliseconds
                ?: throw RunnerConfigException("runners.$SECTION.$key must be a positive integer")
        }
    }
}

/**
 * Runs the Codex app server (spec 10.1, m3-17): [CodexAppServerSettings.argv], the words of the command, in the
 * attempt's workspace, in its own process group through [ProcessGroupLauncher], with the agent env of the shared
 * policy, starts the session on it (m3-18) and runs its turns on one thread (m3-19). No shell runs it (m3-20): a login
 * shell, the spec's `bash -lc`, would read the user's profile after the env policy, and a profile export would bring
 * back a name the policy removed.
 *
 * Sessions (m3-19, spec 10.2 and 10.3): [openSession] gives a session that runs several turns on one long lived app
 * server and one thread; [run] is a session of one turn, stopped once the turn ended. Turn 1 starts the app server
 * and the session; each later turn writes one more `turn/start` on the thread of turn 1, with its input as the only
 * text, and keeps the thread id. Stdin stays open across turns. Between turns the app server is idle and no timer runs
 * on it: what it writes then is read by the next turn, right after that turn's start event.
 *
 * Respawn and resume (bl-212): a continuation turn whose app server is gone, because it exited during an earlier turn
 * or between turns, before it answered this turn's `turn/start`, or an earlier failure killed it, starts a new app
 * server with the same startup and resumes the session's thread with `thread/resume`, after a `loop:` line on stderr,
 * as the Claude Code runner respawns with `--resume` (m3-07). A turn does so at most once: a second exit fails it with
 * `port_exit`. A session whose thread Codex never named fails the turn at once with `port_exit: the app server of this
 * session is gone, ...`. [resumeSession] gives a session whose turn 1 resumes the thread of an earlier attempt the same
 * way (m4-46). A resume runs the workspace check and the exec policy rules first, as a start does, and a failed
 * `thread/resume` fails the turn with `response_error` and never starts a new thread in its place. Usage Codex replays
 * on a resumed thread for the earlier attempt's turns is left out, see [Telemetry].
 *
 * Streams: stdout is the protocol stream. Each stdout line is read with [ProtocolFraming], one JSON-RPC message per
 * line, and kept as [RunnerEvent.Output] as read, except an error response, whose data is left out (bl-240); a line
 * split across reads is whole once its line break arrives, since the launcher reads lines. A line longer than [ProtocolFraming.MAX_LINE_BYTES] is dropped by the launcher, which
 * writes a `loop:` line on stderr in its place (bl-128). A line that is not a protocol message is logged as a `loop:`
 * line on stderr naming the framing's fixed reason, never the line, and reading goes on: a bad line never ends the
 * turn. Stderr is kept apart, as diagnostics: each stderr line is a raw `Output` on stderr and never reaches the
 * framing. The client's messages go to stdin, one per line.
 *
 * Startup ([StartupHandshake], spec 10.2): `initialize` with Loop's identity, `initialized`, `thread/start`, or
 * `thread/resume` for a resume (bl-212), and `turn/start` with the prompt, each request written once the answer before it arrived, with the approval and sandbox
 * settings of `docs/spec-decisions.md`. An error answer, an answer to another request or an answer that is not its
 * method's response type fails the start with the [StartupFailure]'s `response_error` reason, and the process group
 * is killed at once. So does an `initialize` answer whose codex is not of the pinned major version (bl-128). A
 * continuation turn's `turn/start` is read the same way.
 *
 * Server requests (m3-20, spec 10.5): every request the app server sends, an approval, a user input request or a
 * dynamic tool call, is answered at once by [ServerRequestPolicy], which declines the commands of the
 * [CodexAppServerSettings.denyList] and the [CodexAppServerSettings.holdoutDir] folder; each answer adds a `loop:` line
 * on stderr, and each declined approval a [RunnerEvent.PolicyDenied] naming its deny list id or `other` (m5-09). A user
 * input request is not answered: the turn ends with [RunnerEvent.TurnInputRequired] and the process group is killed.
 *
 * Loop's tools (m3-22, 17.5 items 15 and 16): when the attempt env has `LOOP_LAUNCHER` and `LOOP_TOOL_CONFIG`, the
 * thread declares `submit_result`, `move` and `comment` as client tools, built by [LoopClientTools] from the tool
 * config snapshot, so they follow the workflow's tracker, and `request_resource` and `release_resource` when the
 * workflow declares `resources:` (m4-51). A call of one is run by [LoopToolCall] through `loop tool mcp`, the same
 * queue and drain as the Claude Code runner's MCP tools, or for a resource tool the same answer inside the turn
 * (m4-25), and its reply, or a structured failure, answers the call; the turn goes on either way. Reading waits for the call, so its time does not count
 * against the turn timeout.
 *
 * Telemetry (m3-21, 17.5 items 13 and 14): [Telemetry] reads `thread/tokenUsage/updated` into
 * [RunnerEvent.Usage], absolute for the session and with no cost, and `account/rateLimits/updated` into
 * [RunnerEvent.RateLimit], each emitted only when it changed.
 *
 * Occupancy (m3-23, plan 8.3): the same `thread/tokenUsage/updated` of the session's thread also gives
 * [RunnerEvent.ContextUsage], the input of its `last` request, never its cumulative `total`, with the model key
 * `<modelProvider>/<model>` of the `thread/start` answer, which Loop looks up in `context.windows`. [AgentSession.interrupt]
 * writes one `turn/interrupt` for the turn that runs, or at its start when it is asked before Codex named the turn;
 * Codex then reports the turn's last usage and ends it with `turn/completed` `interrupted`. A rotation (m3-11, m3-12) is
 * the orchestrator's: it stops the session, which ends its app server, and opens a new one, which starts a new app
 * server and a new thread.
 *
 * Turn end (spec 10.3): the `turn/completed` notification of the current turn ends it: `completed` with
 * [RunnerEvent.TurnCompleted] and exit code 0, since the app server still runs, `failed` with `turn_failed` and
 * `interrupted` with `turn_cancelled`, each followed by the turn error's message when there is one. A `turn/completed`
 * that does not match the pinned schema fails the turn with `response_error` and kills the group.
 *
 * Timeouts (m3-19, spec 10.6): each request the client writes gets [CodexAppServerSettings.readTimeout] for its answer,
 * else `response_timeout: no <method> response within <n> ms`; a started turn gets
 * [CodexAppServerSettings.turnTimeout] between two protocol messages, else `turn_timeout: no protocol message for <n>
 * ms`. Stderr lines and lines that are not protocol messages do not count. Both kill the process group, so the exit
 * code is null.
 *
 * Ids (spec 10.2): [RunnerEvent.SessionStarted] carries the thread id of the `thread/start` or `thread/resume` answer
 * and the turn id of the `turn/start` answer, and the session id `<thread_id>-<turn_id>`. Its runtime session id is the
 * same Codex thread id, the one [resumeSession] takes (bl-212); null when the turn ended before Codex named it. It comes first: what was read before it is
 * held and emitted right after it, in order. A run that ends before the turn started emits it with ids Loop minted,
 * two UUIDs, right before the terminal event. Turns 2..n emit [RunnerEvent.TurnStarted] the same way, with the thread
 * id of turn 1 and the turn id of their own answer, or one Loop minted. Exactly one terminal event comes last.
 *
 * Strict MCP (m3-20, bl-72): with [CodexAppServerSettings.strictMcp] the startup reads the Codex config with
 * `config/read` and starts the thread with each MCP server it lists disabled and the `apps`, `plugins` (bl-235) and
 * `computer_use` features off.
 *
 * Exec policy rules (bl-135): before a session starts an app server, its first or a respawned one, [ExecPolicyRules]
 * reads the Codex rules files it would load; one that allows a command of the [CodexAppServerSettings.denyList], or
 * cannot be read, fails the turn with `exec_policy_rule`.
 *
 * Failures: `invalid_workspace_cwd` (the workspace is not a directory, nothing is started), `exec_policy_rule` (a rules
 * file allows a denied command, nothing is started), `agent_not_found` (the
 * launcher could not spawn, or it exited 127, the command could not be run, before any stdout line), `response_error`,
 * `response_timeout`, `turn_timeout`, `turn_failed`, `turn_cancelled`, `port_exit: exit code N, before the <method>
 * response` (the server exited while a request waited for its answer), `port_exit: exit code N, no turn result` (it
 * exited during the turn) and `port_exit: the app server of this session is gone, ...`. Cancelling the collection
 * kills the process group.
 *
 * Env: [agentEnvironment], of [hostEnv] only the basic names, [allowedEnvNames] and the runtime's
 * [CodexAppServerSettings.RUNTIME_ENV_NAMES] (m5-11), plus [addedEnv] (`agent.env`, each `{workspace}` replaced by the
 * workspace), plus the context env, always minus `ANTHROPIC_API_KEY` and `ANTHROPIC_AUTH_TOKEN`.
 *
 * Stop: stdin is closed, the app server gets [stopGrace] to exit, then its group is killed.
 */
class CodexAppServerRunner internal constructor(
    internal val settings: CodexAppServerSettings,
    private val hostEnv: Map<String, String>,
    private val allowedEnvNames: Set<String>,
    private val addedEnv: Map<String, String>,
    private val launchProcess: (LaunchSpec) -> Flow<ProcessEvent>,
    /** Receives every frame read from stdout, in order; a seam for tests. */
    private val onFrame: (Frame) -> Unit = {},
    /** Sent as `clientInfo.version`. */
    private val loopVersion: String = LoopVersion.current(),
    /** Runs the reading of the app server, which outlives a turn; a seam for tests on virtual time. */
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Measures the timeouts; a seam for tests on virtual time. */
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val stopGrace: Duration = STOP_GRACE,
    /** m5-21: how every process starts in the host's sandbox, null when the workflow's `sandbox.kind` is `none`. */
    private val sandbox: CodexSandbox? = null,
    /** How long a client tool call may take, see [LoopToolCall]; a seam for tests. */
    private val toolTimeout: Duration = LoopToolCall.TIMEOUT,
    /** How long the denials of an ended process may take, see [ProcessEnding]; a seam for tests. */
    private val readLimit: Duration = ProcessEnding.READ_LIMIT,
) : AgentRunner {
    constructor(
        settings: CodexAppServerSettings,
        hostEnv: Map<String, String> = System.getenv(),
        allowedEnvNames: Set<String> = emptySet(),
        addedEnv: Map<String, String> = emptyMap(),
        runnerSandbox: RunnerSandbox? = null,
    ) : this(
        settings,
        hostEnv,
        allowedEnvNames,
        addedEnv,
        ProcessGroupLauncher(maxLineBytes = ProtocolFraming.MAX_LINE_BYTES)::launch,
        sandbox = runnerSandbox?.let { CodexSandbox(it) },
    )

    /**
     * Continuation on one thread (m3-19); Loop's tools as client tools the runner declares to the server, the Codex
     * way (plan 6.3, m3-22); usage from `thread/tokenUsage/updated` (m3-21); no cost, which Codex does not report, so dollar
     * budgets do not hold for this runner; occupancy from the `last` usage of the session's thread (m3-23); and the
     * sandbox (m5-21): given a [RunnerSandbox], every app server and every `loop tool mcp` child starts wrapped by it, and
     * its denials are reported. The thread keeps `danger-full-access`, since Loop's profile is the boundary.
     */
    override val capabilities: RunnerCapabilities = CAPABILITIES

    override fun run(
        ctx: AttemptContext,
        prompt: String,
    ): Flow<RunnerEvent> =
        flow {
            val session = CodexSession(ctx)
            try {
                if (sandbox == null) {
                    // Kind none: the terminal event first, then the stop in the finally, as before m5-21.
                    emitAll(session.runTurn(prompt, 1))
                } else {
                    session.runTurn(prompt, 1).collect { event ->
                        if (event.isTerminal()) {
                            // m5-21: what the sandbox denied the app server is known once it ended, so it comes before the end.
                            val reports = mutableListOf<RunnerEvent>()
                            session.stop { reports += it }
                            reports.forEach { emit(it) }
                        }
                        emit(event)
                    }
                }
            } finally {
                // After a cancel or a failure the collector is gone, so nothing can be reported any more.
                session.stop()
            }
        }

    override fun openSession(ctx: AttemptContext): AgentSession = CodexSession(ctx)

    /**
     * bl-212: a session of the attempt [ctx] whose turn 1 starts a new app server and resumes the Codex thread
     * [runtimeSessionId] of an earlier attempt with `thread/resume`, after a `loop:` line on stderr, so the agent goes
     * on with the thread's history (m4-46). A resume that fails fails turn 1 and never starts a new thread in its
     * place. Later turns and respawns behave as in any session.
     */
    override fun resumeSession(
        ctx: AttemptContext,
        runtimeSessionId: String,
    ): AgentSession = CodexSession(ctx, resumeFrom = runtimeSessionId)

    /**
     * The app server of a session while it runs: what it wrote, not read yet, its stdin, and the [handshake] of its
     * connection, whose request ids count from 1.
     */
    private class LiveProcess(
        val events: Channel<ProcessEvent>,
        val stdin: Channel<String>,
        val handshake: StartupHandshake,
        /** m5-21: the launch of its profile in the sandbox, which the `loop tool mcp` child of a tool call starts under too. */
        val launch: SandboxLaunch? = null,
        /** m5-21: its environment, which the `loop tool mcp` child of a tool call gets. */
        val environment: Map<String, String> = emptyMap(),
        readLimit: Duration = ProcessEnding.READ_LIMIT,
    ) {
        val ending = ProcessEnding(events, sandboxed = launch != null, readLimit)
        var stdoutLines = 0
    }

    /** One thread on one long lived app server, its turns run one after the other. */
    private inner class CodexSession(
        private val ctx: AttemptContext,
        /** The Codex thread of an earlier attempt that turn 1 resumes (bl-212), null for a new thread. */
        private val resumeFrom: String? = null,
    ) : AgentSession {
        // The reading of the app server lives here, not in a turn's flow, so the app server outlives the turn.
        private val scope = CoroutineScope(SupervisorJob() + dispatcher)

        // Loop's tools, declared to the thread when the attempt env gives the launcher and the tool config (m3-22).
        private val loopTools = LoopClientTools.load(ctx.env)
        private val ready = loopTools as? LoopClientTools.Loaded.Ready
        private val toolCall =
            ready?.let {
                LoopToolCall(
                    it.launcher,
                    scope,
                    launchProcess,
                    loopVersion,
                    toolTimeout,
                    readLimit = readLimit,
                )
            }
        private val requests =
            ServerRequestPolicy(
                ctx.workspace,
                settings.holdoutDir?.let { HoldoutFolder(it, hostEnv["HOME"]?.let(Path::of)) },
                ready?.tools?.names.orEmpty(),
                settings.readOnly,
                settings.denyList,
                ctx.env[LoopClientTools.ENV_LAUNCHER],
                // Loop-234: with no sandbox the agent's TMPDIR is the host's, shared, so only the workspace holds probes.
                KeychainProbes.of(ctx.workspace, hostEnv),
            )

        // Usage and rate limits of the whole session, kept across turns, so a later turn's usage replaces the earlier (m3-21).
        private val telemetry = Telemetry()

        // Loop's own thread id, kept only while Codex has not named its thread; once it did, the thread a respawn resumes.
        private var threadId = UUID.randomUUID().toString()
        private var threadKnown = false

        @Volatile private var live: LiveProcess? = null

        // The turn being collected, the one an interrupt ends (m3-23).
        @Volatile private var running: Turn? = null

        // m5-21: the ids of the latest turn, which the denials read at the stop are reported with.
        @Volatile private var latest: Pair<SessionId, TurnId>? = null

        // The app servers a turn killed, and the `loop tool mcp` children, whose denials no turn reported, for [stop].
        private val unreported = UnreportedEndings<Pair<SessionId, TurnId>>()

        // m5-21: the issue's own folder in the sandbox, made at the first start.
        private var folder: CodexSandbox.Folder? = null

        override fun runTurn(
            input: String,
            turn: Int,
        ): Flow<RunnerEvent> = flow { Turn(this, turn).run(input) }

        override fun interrupt() {
            running?.interrupt()
        }

        override suspend fun stop() = stop {}

        /**
         * m5-21: ends the session like [stop], and gives [report] what the sandbox denied the app server, with the ids of
         * the latest turn, and those an earlier turn killed, and the `loop tool mcp` children of a cancelled turn, with the
         * ids of that turn. An app server still there after the stop grace is killed, and its denials still come. All the
         * denials are waited for at the same time, at most [readLimit].
         */
        override suspend fun stop(report: suspend (RunnerEvent) -> Unit) {
            withContext(NonCancellable) {
                val process = live
                live = null
                val reports = mutableListOf<RunnerEvent>()
                if (process != null) {
                    process.stdin.close()
                    // A real app server ends once its stdin closes; the launcher then cleans its group up.
                    process.ending.exit(stopGrace)
                    latest?.let { unreported.add(process.ending, it) }
                }
                // At the same time, so their limits do not add up.
                val ended = unreported.take()
                ended
                    .map { (ending, _) ->
                        async {
                            ending.kill()
                            ending.drain()
                        }
                    }.awaitAll()
                ended.forEach { (ending, ids) -> reports += denials(ending).map { it(ids.first, ids.second) } }
                // Without a sandbox nothing is kept to report, and the collector ends here.
                process?.ending?.drain()
                scope.cancel()
                // m5-21: the review's own folder goes with its session; an issue's stays for its later attempts.
                if (settings.readOnly) {
                    folder?.let { own ->
                        folder = null
                        // Never through a link: the reviewer's profile writes the folder, so it may hold one.
                        runCatching { checkNotNull(sandbox).discard(own) }.onFailure {
                            reports +=
                                RunnerEvent.Output(
                                    Stream.Stderr,
                                    "${LOOP_PREFIX}could not delete the codex review folder ${own.root}: ${it.message ?: it::class.simpleName}",
                                )
                        }
                    }
                }
                reports.forEach { report(it) }
            }
        }

        /**
         * The reports, made with the ids of a turn, of what the sandbox denied the process of [ending], or that its denials
         * are not known when it never handed them back. Nothing when they were reported already.
         */
        private fun denials(ending: ProcessEnding): List<(SessionId, TurnId) -> RunnerEvent> {
            if (!ending.unsettled) return emptyList()
            return ending.exited?.let(CodexSandbox::denials)
                ?: listOf({ session, turn -> RunnerEvent.SandboxDenialsIncomplete(session, turn, null, DENIALS_UNREAD) })
        }

        /**
         * Starts the app server, with a handshake of its own, wrapped in the agent profile by [boxed] in the sandbox; its
         * events are read by the turns.
         */
        private fun spawn(boxed: Boxed?): LiveProcess {
            val handshake =
                StartupHandshake(
                    ctx.workspace,
                    loopVersion,
                    settings.strictMcp,
                    ready?.tools?.specs,
                    settings.model,
                    settings.readOnly,
                    sandboxed = boxed != null,
                    noTools = settings.noTools,
                )
            val environment = boxed?.environment ?: agentEnv()
            val process =
                LiveProcess(Channel(Channel.UNLIMITED), Channel(Channel.UNLIMITED), handshake, boxed?.launch, environment, readLimit)
            val spec =
                LaunchSpec(
                    argv = settings.argv,
                    cwd = ctx.workspace,
                    environment = environment,
                    stdinLines = process.stdin,
                    sandbox = boxed?.launch,
                    kill = process.ending.switch,
                )
            scope.collectInto(launchProcess(spec), process.ending, process.events)
            live = process
            return process
        }

        /**
         * m5-21: the profile and environment of a new app server in the sandbox, null without one: the agent's in the
         * issue's own folder, or with [CodexAppServerSettings.readOnly] the reviewer's in a folder of the review's, which
         * [stop] deletes. Throws when the folder or the profile cannot be made.
         */
        private fun boxed(): Boxed? {
            val box = sandbox ?: return null
            val own = folder ?: (if (settings.readOnly) box.reviewFolder() else box.issueFolder(ctx)).also { folder = it }
            box.prepare(
                own,
                reviewed = ctx.workspace.takeIf { settings.readOnly },
                workspace = ctx.workspace.takeUnless { settings.readOnly },
                strictMcp = settings.strictMcp,
            )
            val launch = if (settings.readOnly) box.reviewer(ctx.workspace, own) else box.agent(ctx, own)
            return Boxed(launch, box.environment(ctx.takeUnless { settings.readOnly }, agentEnv(), own))
        }

        /** The env of the app server, and of `loop tool mcp` for a client tool call, see [CodexAppServerRunner]. */
        private fun agentEnv(): Map<String, String> =
            agentEnvironment(
                ctx.env,
                allowedEnvNames + CodexAppServerSettings.RUNTIME_ENV_NAMES,
                hostEnv,
                resolveAddedEnv(addedEnv, ctx.workspace),
            )

        /**
         * Kills the group of [process] at once and returns once it is gone; no later turn uses it. Its denials are still
         * being read then: kept for [stop] under the [ids] of the turn that killed it, unless the turn reports them.
         */
        private suspend fun kill(
            process: LiveProcess,
            ids: Pair<SessionId, TurnId>,
        ) {
            withContext(NonCancellable) {
                if (live === process) live = null
                process.stdin.close()
                unreported.add(process.ending, ids)
                process.ending.kill()
            }
        }

        /** One turn, from its input to its terminal event, reported to [out]. */
        private inner class Turn(
            private val out: FlowCollector<RunnerEvent>,
            private val turn: Int,
        ) {
            // Loop's own turn id, kept only when the turn ends before Codex named it.
            private var turnId = TurnId(UUID.randomUUID().toString())
            private var started = false
            private var ended = false

            // bl-212: this turn started a new app server to resume the thread; a turn does so at most once.
            private var respawned = false

            // What was read before the start event, built at the start, so a telemetry event gets the turn's real ids.
            private val held = mutableListOf<() -> RunnerEvent>()

            // The processes whose denials are among those held: a cancel before the start leaves them to the stop.
            private val heldEndings = mutableListOf<ProcessEnding>()

            private val sessionId get() = SessionId("$threadId-${turnId.value}")

            private suspend fun kill(process: LiveProcess) = kill(process, sessionId to turnId)

            // m3-23: whether an interrupt was asked, and the app server it goes to once Codex named the turn. The lock
            // keeps the request to one, whichever of the two comes first.
            private val interruptLock = Any()
            private var interruptAsked = false
            private var interruptible: LiveProcess? = null

            /** Asks Codex to end this turn with `turn/interrupt`, once, at once when the turn started, else at its start. */
            fun interrupt() {
                synchronized(interruptLock) {
                    if (interruptAsked) return
                    interruptAsked = true
                    interruptible?.let(::sendInterrupt)
                }
            }

            /** The turn started on [process]: an interrupt asked before goes now, a later one at once. */
            private fun allowInterrupt(process: LiveProcess) {
                synchronized(interruptLock) {
                    interruptible = process
                    if (interruptAsked) sendInterrupt(process)
                }
            }

            private fun sendInterrupt(process: LiveProcess) {
                process.stdin.trySend(process.handshake.interrupt(threadId, turnId.value))
            }

            suspend fun run(input: String) {
                running = this
                try {
                    if (turn == 1) {
                        if (refused()) return
                        if (loopTools is LoopClientTools.Loaded.Unreadable) {
                            out(
                                RunnerEvent.Output(
                                    Stream.Stderr,
                                    "${LOOP_PREFIX}the thread declares no Loop tool: the attempt's tool config snapshot " +
                                        "cannot be read (${loopTools.reason})",
                                ),
                            )
                        }
                        if (resumeFrom != null) {
                            respawned = true
                            out(
                                RunnerEvent.Output(
                                    Stream.Stderr,
                                    "${LOOP_PREFIX}turn 1 resumes the thread $resumeFrom of an earlier attempt on a new app server",
                                ),
                            )
                        }
                        launch(input, resume = resumeFrom)
                    } else {
                        val process = live
                        when {
                            process != null && threadKnown && process.handshake.pendingMethod == null -> {
                                process.stdin.send(process.handshake.continueOn(threadId, input))
                                read(process, input)
                            }
                            threadKnown -> respawn(process, input)
                            else ->
                                fail(
                                    null,
                                    "port_exit: the app server of this session is gone, turn $turn cannot start on thread $threadId",
                                )
                        }
                    }
                } finally {
                    if (running === this) running = null
                    // A cancelled turn, or one that threw: nothing it started outlives it.
                    if (!ended) live?.let { kill(it) }
                }
            }

            /**
             * Fails the turn, and says so, when the workspace is not a directory or an exec policy rule allows a denied
             * command (bl-135). It runs before every app server starts, a respawn's too, since the agent could have
             * written a rules file during an earlier turn.
             */
            private suspend fun refused(): Boolean {
                if (!ctx.workspace.isDirectory()) {
                    fail(null, "invalid_workspace_cwd: ${ctx.workspace}")
                    return true
                }
                // bl-135: a rule that allows a denied command would run it with no approval request to decline.
                val refusal = ExecPolicyRules.refusal(ExecPolicyRules.folders(ctx.workspace, agentEnv()), settings.denyList) ?: return false
                fail(null, refusal)
                return true
            }

            /**
             * Starts a new app server and reads it: `thread/start`, or with [resume] `thread/resume` of that thread
             * (bl-212), then `turn/start` with [input].
             */
            private suspend fun launch(
                input: String,
                resume: String?,
            ) {
                if (resume != null) telemetry.resume(resume)
                // m5-21: in the sandbox, the app server starts in its profile, with the issue's own folder.
                val boxed =
                    try {
                        boxed()
                    } catch (e: Exception) {
                        return fail(null, "$SANDBOX_FAILED: ${e.message ?: e}")
                    }
                val process = spawn(boxed)
                process.stdin.send(process.handshake.start(input, resume))
                read(process, input)
            }

            /**
             * bl-212: the app server of this session is gone, [gone] when the session still holds it, so the turn starts
             * a new one and resumes the session's thread with `thread/resume`, once per turn, as the Claude Code runner
             * respawns with `--resume` (m3-07).
             */
            private suspend fun respawn(
                gone: LiveProcess?,
                input: String,
            ) {
                respawned = true
                gone?.let { kill(it) }
                if (refused()) return
                out(
                    RunnerEvent.Output(
                        Stream.Stderr,
                        "${LOOP_PREFIX}the app server of this session is gone, turn $turn starts a new one and resumes the thread $threadId",
                    ),
                )
                launch(input, resume = threadId)
            }

            /**
             * Reads the app server until the turn ends: its end, a failure, an exit or a timeout. An app server of an
             * earlier turn that exits before it answers this continuation turn's `turn/start`, so one that died between
             * turns, is replaced once with [respawn] (bl-212).
             */
            private suspend fun read(
                process: LiveProcess,
                input: String,
            ) {
                val handshake = process.handshake
                // Since the latest request was written, or, once the turn started, since the latest protocol message.
                var since = timeSource.markNow()
                while (true) {
                    val awaited = handshake.pendingMethod
                    val limit = if (awaited != null) settings.readTimeout else settings.turnTimeout
                    val next =
                        withTimeoutOrNull((limit - since.elapsedNow()).coerceAtLeast(Duration.ZERO)) {
                            process.events.receiveCatching()
                        }
                    if (next == null) {
                        val reason =
                            if (awaited != null) {
                                "response_timeout: no $awaited response within ${limit.inWholeMilliseconds} ms"
                            } else {
                                "turn_timeout: no protocol message for ${limit.inWholeMilliseconds} ms"
                            }
                        return killAndFail(process, reason)
                    }
                    if (next.isClosed) {
                        kill(process)
                        next.exceptionOrNull()?.let { throw it }
                        return fail(null, "port_exit: no exit code, no turn result")
                    }
                    when (val event = next.getOrThrow()) {
                        is ProcessEvent.Started, is ProcessEvent.Ended -> Unit
                        is ProcessEvent.SpawnFailed -> {
                            if (live === process) live = null
                            val wrapFailed = process.launch != null && SANDBOX_WRAP in event.message
                            return fail(null, if (wrapFailed) "$SANDBOX_FAILED: ${event.message}" else agentNotFound(event.message))
                        }
                        is ProcessEvent.Exited -> {
                            // m5-21: what the sandbox denied the app server, known once it ended.
                            reportDenials(process.ending)
                            if (live === process) live = null
                            if (!respawned && threadKnown && handshake.pendingMethod == TURN_START) return respawn(null, input)
                            val reason =
                                when {
                                    event.exitCode == EXIT_COMMAND_NOT_FOUND && process.stdoutLines == 0 ->
                                        agentNotFound("the launcher exited $EXIT_COMMAND_NOT_FOUND, the command could not be run")
                                    handshake.pendingMethod != null ->
                                        "port_exit: exit code ${event.exitCode}, before the ${handshake.pendingMethod} response"
                                    else -> "port_exit: exit code ${event.exitCode}, no turn result"
                                }
                            return fail(event.exitCode, reason)
                        }
                        is ProcessEvent.Line -> {
                            if (event.stream != Stream.Stdout) {
                                out(RunnerEvent.Output(event.stream, event.text))
                                continue
                            }
                            process.stdoutLines++
                            val frame = frame(event.text)
                            // bl-240: an error response's data stays in the frame, out of the echo.
                            out(RunnerEvent.Output(event.stream, ProtocolFraming.echo(frame)))
                            if (frame is Frame.Malformed) {
                                out(malformed(frame))
                                continue
                            }
                            if (handshake.pendingMethod == null) since = timeSource.markNow()
                            if (frame is Frame.Notification) {
                                requests.observe(frame)
                                telemetry.read(frame).forEach { signal -> out { signal.event(sessionId, turnId) } }
                            }
                            if (frame is Frame.Request) {
                                when (val answer = requests.answer(frame)) {
                                    is ServerRequestPolicy.Answer.Write -> {
                                        process.stdin.send(answer.line)
                                        out(RunnerEvent.Output(Stream.Stderr, answer.note))
                                        // m5-09: a declined approval is a policy denial, recorded with its deny list id.
                                        answer.denial?.let { denial ->
                                            out { RunnerEvent.PolicyDenied(sessionId, turnId, denial.id, denial.command) }
                                        }
                                    }
                                    is ServerRequestPolicy.Answer.InputRequired ->
                                        return killAndEnd(process, RunnerEvent.TurnInputRequired(sessionId, turnId, answer.reason))
                                    is ServerRequestPolicy.Answer.CallTool -> {
                                        callTool(process, answer)
                                        // Loop's own call is not the app server's silence.
                                        since = timeSource.markNow()
                                    }
                                }
                            }
                            when (val step = handshake.read(frame)) {
                                is StartupHandshake.Step.Write ->
                                    if (step.lines.isNotEmpty()) {
                                        step.lines.forEach { process.stdin.send(it) }
                                        since = timeSource.markNow()
                                    }
                                is StartupHandshake.Step.Started -> {
                                    threadId = step.threadId
                                    threadKnown = true
                                    turnId = TurnId(step.turnId)
                                    telemetry.startTurn(step.threadId, step.turnId, handshake.modelProvider, handshake.model)
                                    allowInterrupt(process)
                                    start()
                                    since = timeSource.markNow()
                                }
                                is StartupHandshake.Step.Failed -> return killAndFail(process, step.failure.reason)
                            }
                            if (started && handshake.pendingMethod == null && turnEnded(process, frame)) return
                        }
                    }
                }
            }

            /**
             * Runs the client tool call [call] through `loop tool mcp` (m3-22), with the agent env and the turn's
             * `LOOP_SESSION_ID` and `LOOP_TURN_ID`, as the Claude Code runner passes them to its MCP server, and writes
             * its reply as the answer. The note never quotes the arguments or the reply. The child is gone before the
             * answer goes out, and its denials are read and reported after it. A turn that ends in between, cancelled or
             * failed, kills the child and leaves its denials to the stop.
             */
            private suspend fun callTool(
                process: LiveProcess,
                call: ServerRequestPolicy.Answer.CallTool,
            ) {
                val runner = checkNotNull(toolCall) { "a tool call is answered only when the thread declared Loop's tools" }
                val env = process.environment + mapOf(ENV_SESSION_ID to sessionId.value, ENV_TURN_ID to turnId.value)
                // m5-21: in the sandbox, `loop tool mcp` starts in the app server's profile, so it reaches the broker's socket only.
                val child = runner.start(ctx.workspace, env, process.launch)
                // Before anything suspends, so no cancel can lose them.
                unreported.add(child.ending, sessionId to turnId)
                var over = false
                try {
                    val reply = runner.call(child, call.tool, call.arguments)
                    process.stdin.send(requests.toolResult(call.id, reply.success, reply.text))
                    val outcome = if (reply.success) "" else ", refused"
                    // Before the read of the denials, which can take a minute: the stall timer restarts on every event.
                    out(
                        RunnerEvent.Output(
                            Stream.Stderr,
                            "${LOOP_PREFIX}ran the Loop tool ${call.tool} for the tool call request ${call.id}$outcome",
                        ),
                    )
                    child.ending.drain()
                    // Once the call is answered, what the sandbox denied `loop tool mcp`, as the agent's.
                    reportDenials(child.ending)
                    over = true
                } finally {
                    if (!over) withContext(NonCancellable) { child.kill() }
                }
            }

            /**
             * Ends the turn when [frame] is the `turn/completed` notification of this turn; true when it did. Another
             * turn's completion is passed over.
             */
            private suspend fun turnEnded(
                process: LiveProcess,
                frame: Frame,
            ): Boolean {
                if (frame !is Frame.Notification || frame.message.method != TURN_COMPLETED) return false
                val completed = frame.message.params?.let(::turnCompleted)
                if (completed == null) {
                    killAndFail(process, "response_error: the $TURN_COMPLETED notification does not match the pinned schema")
                    return true
                }
                if (completed.turn.id != turnId.value) return false
                val detail =
                    completed.turn.error
                        ?.message
                        ?.let { ": $it" } ?: ""
                when (completed.turn.status) {
                    TurnStatus.COMPLETED -> end(RunnerEvent.TurnCompleted(sessionId, turnId, exitCode = 0))
                    TurnStatus.FAILED -> {
                        val hint = if (completed.turn.error?.codexErrorInfo == CodexErrorInfo.ModelNotFound) MODEL_NOT_FOUND_HINT else ""
                        fail(null, "turn_failed$detail$hint", category = categoryOf(completed.turn.error))
                    }
                    TurnStatus.INTERRUPTED -> fail(null, "turn_cancelled$detail")
                    TurnStatus.IN_PROGRESS ->
                        killAndFail(process, "response_error: the $TURN_COMPLETED notification says the turn is still in progress")
                }
                return true
            }

            /** Emits the turn's start event, then what was held before it. */
            private suspend fun start() {
                started = true
                latest = sessionId to turnId
                val event =
                    if (turn == 1) {
                        RunnerEvent.SessionStarted(sessionId, threadId, turnId, threadId.takeIf { threadKnown })
                    } else {
                        RunnerEvent.TurnStarted(sessionId, threadId, turnId, turn)
                    }
                out.emit(event)
                held.forEach { out.emit(it()) }
                held.clear()
                unreported.reported(heldEndings)
            }

            /**
             * Reports the denials of the process of [ending], ended; a cancel before they are emitted leaves them to the
             * stop. Those held until the start event get the ids the turn has then.
             */
            private suspend fun reportDenials(ending: ProcessEnding) {
                unreported.add(ending, sessionId to turnId)
                denials(ending).forEach { denial -> out { denial(sessionId, turnId) } }
                if (started) unreported.reported(ending) else heldEndings += ending
            }

            private suspend fun out(event: RunnerEvent) = out { event }

            private suspend fun out(event: () -> RunnerEvent) = if (started) out.emit(event()) else held += event

            private suspend fun end(event: RunnerEvent) {
                if (!started) start()
                latest = sessionId to turnId
                ended = true
                out.emit(event)
            }

            private suspend fun fail(
                exitCode: Int?,
                reason: String,
                category: RunnerEvent.TurnFailed.Category? = null,
            ) = end(RunnerEvent.TurnFailed(sessionId, turnId, exitCode, reason, category = category))

            /** Kills the group, keeps the lines read before the kill, and fails the turn with [reason]. */
            private suspend fun killAndFail(
                process: LiveProcess,
                reason: String,
            ) = killAndEnd(process, RunnerEvent.TurnFailed(sessionId, turnId, null, reason))

            /** Kills the group, keeps the lines read before the kill, reports the denials, and ends the turn with [event]. */
            private suspend fun killAndEnd(
                process: LiveProcess,
                event: RunnerEvent,
            ) {
                kill(process)
                // A cancel from here on leaves the denials to the stop.
                val events = process.ending.drain()
                events.forEach { if (it is ProcessEvent.Line) out(echoed(it)) }
                reportDenials(process.ending)
                end(event)
            }
        }
    }

    /**
     * The category of a turn that failed with [error]: `runner_unavailable` when its `codexErrorInfo` is a transport
     * failure with no HTTP answer at all, a lost network or a machine waking from sleep (m4-08, bl-123, bl-156), or
     * `modelNotFound`, the login refusing the thread's model before any work (bl-141); null otherwise. A transport
     * failure with an `httpStatusCode` reached the server, so it is an ordinary failure.
     */
    private fun categoryOf(error: TurnError?): RunnerEvent.TurnFailed.Category? {
        val unavailable =
            when (val info = error?.codexErrorInfo) {
                is CodexErrorInfo.HttpConnectionFailed -> info.httpStatusCode == null
                is CodexErrorInfo.ResponseStreamConnectionFailed -> info.httpStatusCode == null
                is CodexErrorInfo.ResponseStreamDisconnected -> info.httpStatusCode == null
                is CodexErrorInfo.ResponseTooManyFailedAttempts -> info.httpStatusCode == null
                CodexErrorInfo.ModelNotFound -> true
                else -> false
            }
        return if (unavailable) RunnerEvent.TurnFailed.Category.RunnerUnavailable else null
    }

    /** The params of a `turn/completed` notification, null when they are not its type in the pinned schema. */
    private fun turnCompleted(params: JsonElement): TurnCompletedNotification? =
        try {
            CodexJson.format.decodeFromJsonElement(TurnCompletedNotification.serializer(), params)
        } catch (e: IllegalArgumentException) {
            // SerializationException is an IllegalArgumentException, and so is a wrong JSON type for a member.
            null
        }

    /** m5-21: the profile an app server starts under in the sandbox, and its environment. */
    private class Boxed(
        val launch: SandboxLaunch,
        val environment: Map<String, String>,
    )

    private fun RunnerEvent.isTerminal(): Boolean =
        this is RunnerEvent.TurnCompleted || this is RunnerEvent.TurnFailed || this is RunnerEvent.TurnInputRequired

    /** Frames one stdout [line] and hands the frame to [onFrame]. */
    private fun frame(line: String): Frame = ProtocolFraming.decode(line).also(onFrame)

    /** The runner output of a [line] drained after the kill, a stdout line echoed as [ProtocolFraming.echo] gives it (bl-240). */
    private fun echoed(line: ProcessEvent.Line): RunnerEvent.Output =
        RunnerEvent.Output(
            line.stream,
            if (line.stream == Stream.Stdout) ProtocolFraming.echo(ProtocolFraming.decode(line.text)) else line.text,
        )

    /** The log line of a stdout line that is not a protocol message: its reason, never the line. */
    private fun malformed(frame: Frame.Malformed): RunnerEvent.Output =
        RunnerEvent.Output(Stream.Stderr, "${LOOP_PREFIX}an app server stdout line is not a protocol message (${frame.reason}), skipped")

    private fun agentNotFound(message: String): String = "agent_not_found: ${settings.command}: $message"

    internal companion object {
        const val LOOP_PREFIX = "loop: "

        /** The env names of the turn's ids, which `loop tool` records with a request, as for the Claude Code runner. */
        const val ENV_SESSION_ID = "LOOP_SESSION_ID"
        const val ENV_TURN_ID = "LOOP_TURN_ID"

        /** The request that starts a turn. */
        const val TURN_START = "turn/start"

        /** The notification that ends a turn. */
        const val TURN_COMPLETED = "turn/completed"

        /** Added to the reason of a turn the login refused for its model (bl-141), so the operator knows what to set. */
        const val MODEL_NOT_FOUND_HINT = " (model_not_found: set runners.codex.model to a model the Codex login accepts)"

        /** What the launcher exits with when it cannot exec the command, see ProcessGroupLauncher. */
        const val EXIT_COMMAND_NOT_FOUND = 127

        /** How long a stopped app server has to exit once its stdin closed, before its group is killed. */
        val STOP_GRACE = 5.seconds

        /** m5-21: the reason of a turn whose app server the sandbox could not wrap, or whose profile could not be built. */
        const val SANDBOX_FAILED = "sandbox_failed"

        /** The launcher's message when the sandbox could not wrap the command, see ProcessGroupLauncher. */
        const val SANDBOX_WRAP = "sandbox cannot wrap the command"

        /** m5-21: why the denials of a sandboxed process that never handed them back are not known. */
        const val DENIALS_UNREAD = "a process of the codex runner was killed before it ended, its sandbox denials were not read"

        val CAPABILITIES =
            RunnerCapabilities(
                continuation = true,
                loopTools = RunnerCapabilities.LoopTools.ClientTools,
                usage = true,
                cost = false,
                occupancy = true,
                sandbox = true,
            )
    }
}
