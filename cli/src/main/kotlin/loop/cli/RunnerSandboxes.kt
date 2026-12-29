package loop.cli

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.HostGit
import loop.api.IncompleteDenialsException
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RiskReview
import loop.api.RiskReviewError
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunId
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxNetwork
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.audit.ForbiddenFirstSandbox
import loop.core.broker.BrokerEnv
import loop.core.events.EventDefinition
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.CheckResources
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.NetworkProxyEnv
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.secrets.KeychainSecrets
import loop.core.workflow.WorkflowFile
import loop.core.workspace.WorkspaceClones
import loop.runner.acp.AgyAgentHome
import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.claudecode.ClaudeCodeSettings
import loop.runner.codex.CodexAgentHome
import loop.runner.codex.CodexAppServerSettings
import loop.runner.process.AgentHome
import loop.runner.process.SecurityCommand
import loop.runner.process.agentLoginRefusal
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Clock

/**
 * The host side of a runner's sandbox (m5-19): every profile is built in the core ([Profiles]) from the workflow's
 * `sandbox:` block [config], its deny list [deny], the attempt's paths and the [host]'s, and the processes are wrapped by
 * [sandbox], the provider's. What an agent needs of `LOOP_HOME` is excepted from its deny: the attempt's tool config
 * snapshot, which `loop tool mcp` reads, and what of [toolFolders] sits there. The [toolFolders], the install of the `loop`
 * launcher and Loop's Java ([loopToolFolders]), are read only, and only the agent gets them, never the reviewer. A
 * workspace reads the objects it borrows only when they are the project's object folder [projectObjects].
 *
 * m5-33: an agent whose env names its attempt's network proxy ([NetworkProxyEnv.PROXY]) gets the proxy's network rule,
 * outbound only to loopback, and the hosts its runner declares ([SandboxNeeds.hosts], its model API's) are handed to
 * [networkHosts], which adds them to that proxy's allow list. A merge risk reviewer keeps open outbound for its model API,
 * outside any proxy: the workspace key of each reviewer profile built is told to [openReview], so the audit says the
 * network of that workspace incomplete (review round 2 of #277).
 */
class HostRunnerSandbox(
    sandbox: Sandbox,
    private val config: SandboxConfig,
    private val deny: DenyList,
    override val loopHome: Path,
    private val workspaceRoot: Path,
    private val host: HostPaths,
    private val toolFolders: List<Path> = emptyList(),
    private val projectObjects: Path? = null,
    private val networkHosts: (AttemptId, List<String>) -> Unit = { _, _ -> },
    private val openReview: (key: String) -> Unit = {},
) : RunnerSandbox {
    /** The provider's sandbox, a process's forbidden denials first ([ForbiddenFirstSandbox]), so the cap never cuts them off. */
    override val sandbox: Sandbox = ForbiddenFirstSandbox.of(sandbox, config, deny, loopHome) { host }

    override val userTemp: Path get() = host.userTemp

    override fun environment(
        ctx: AttemptContext,
        env: Map<String, String>,
        temp: Path,
    ): Map<String, String> = Profiles.environment(config, env, ctx.workspace, temp)

    override fun agent(
        ctx: AttemptContext,
        process: RunnerProcess,
    ): SandboxProfile {
        val snapshot = ctx.env[TOOL_CONFIG]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        // LOOP_HOME is denied but for what is excepted, and only `tools` is never writable: a tool folder there needs both.
        val inLoopHome = toolFolders.filter { it.startsWith(realOf(loopHome)) }
        val proxied = NetworkProxyEnv.port(ctx.env) != null
        if (proxied) networkHosts(ctx.attemptId, process.needs.hosts)
        return Profiles
            .agent(
                config,
                deny,
                process.needs,
                AttemptPaths(
                    workspace = ctx.workspace,
                    workspaceRoot = workspaceRoot,
                    temp = process.temp,
                    loopHome = loopHome,
                    loopHomeNeeds = listOfNotNull(snapshot) + inLoopHome,
                    brokerSocket = ctx.env[BrokerEnv.SOCKET]?.takeIf { it.isNotBlank() }?.let { Path.of(it) },
                    sharedObjects = CheckSandbox.sharedObjects(ctx.workspace, projectObjects),
                    runnerFiles = process.files,
                    networkProxy = proxied,
                    tools = toolFolders,
                ),
                host,
            ).getOrThrow()
    }

    override fun reviewer(
        workspace: Path,
        process: RunnerProcess,
    ): SandboxProfile =
        reviewerProfile(workspace, process).also { profile ->
            if (profile.network.outbound == SandboxNetwork.Outbound.Open) openReview(keyOf(workspace))
        }

    /** The workspace key of [workspace], its name under the workspace root, the name of its real path elsewhere. */
    private fun keyOf(workspace: Path): String {
        val real = runCatching { workspace.toRealPath() }.getOrDefault(workspace)
        return real.fileName?.toString() ?: workspace.toString()
    }

    private fun reviewerProfile(
        workspace: Path,
        process: RunnerProcess,
    ): SandboxProfile =
        Profiles
            .reviewer(
                config,
                deny,
                process.needs,
                AttemptPaths(
                    workspace = workspace,
                    workspaceRoot = workspaceRoot,
                    temp = process.temp,
                    loopHome = loopHome,
                    sharedObjects = CheckSandbox.sharedObjects(workspace, projectObjects),
                    runnerFiles = process.files,
                ),
                host,
            ).getOrThrow()

    /**
     * The profile of `security` on the agent keychain, outside any attempt: [Profiles.agentHome] with none of what the
     * workflow's `sandbox:` block opens, since `security` needs only the agent home of [needs].
     */
    override fun agentHome(needs: SandboxNeeds): SandboxProfile =
        Profiles.agentHome(SandboxConfig(config.kind), deny, needs, loopHome, null, host).getOrThrow()

    override fun readsHome(path: Path): Boolean {
        val normalized = path.toAbsolutePath().normalize()
        return config.readHome.any { normalized.startsWith(it.toAbsolutePath().normalize()) }
    }

    private companion object {
        const val TOOL_CONFIG = "LOOP_TOOL_CONFIG"
    }
}

/**
 * The paths of this machine a profile reads (m5-19), for the host [env] and the agent's added env [agentEnv]: the home
 * folder, `DARWIN_USER_TEMP_DIR` and `DARWIN_USER_CACHE_DIR` from `getconf`, Loop's own [keychainFile], the agent's
 * `PATH`, git's exec path and every Gradle user home a profile can read, `~/.gradle` and a `GRADLE_USER_HOME` of either
 * env. Fails when `getconf` does not name the user folders, off macOS for example, or when [keychainFile] is relative, a
 * relative `LOOP_KEYCHAIN` (Loop-207), since a profile denies the file by one stable path.
 */
fun hostPaths(
    env: Map<String, String>,
    home: Path,
    keychainFile: Path,
    agentEnv: Map<String, String> = emptyMap(),
): Result<HostPaths> =
    runCatching {
        KeychainSecrets.fileRefusal(keychainFile)?.let { throw IllegalStateException(it) }
        val agentPath = agentEnv[PATH]?.takeIf { it.isNotBlank() } ?: env[PATH].orEmpty()
        val gradleHomes =
            (listOf(home.resolve(".gradle")) + listOfNotNull(env[GRADLE_USER_HOME], agentEnv[GRADLE_USER_HOME]).map { Path.of(it) })
                .map { it.toAbsolutePath().normalize() }
                .distinct()
        HostPaths(
            home = home,
            userTemp = Path.of(command(listOf("/usr/bin/getconf", "DARWIN_USER_TEMP_DIR"), env)),
            userCache = Path.of(command(listOf("/usr/bin/getconf", "DARWIN_USER_CACHE_DIR"), env)),
            keychainFile = keychainFile,
            agentPath = agentPath,
            gitExecPath =
                runCatching {
                    // The git of the agent's PATH. The real one by its path when that git is the launcher of macOS.
                    val git = HostGit.command(mapOf(PATH to agentPath))
                    val byName = listOf("/usr/bin/env", "PATH=$agentPath", HostGit.NAME, "--exec-path")
                    listOf(Path.of(command(if (git == HostGit.NAME) byName else listOf(git, "--exec-path"), env)))
                }.getOrDefault(emptyList()),
            gradleUserHomes = gradleHomes,
        )
    }

/**
 * The sandbox of the runner and the reviewer of [workflow] (m5-19): null when it has no `sandbox:` block or its kind is
 * `none`, else a [HostRunnerSandbox] over the provider of [host] that serves the kind, its host paths with the Gradle user
 * home of `sandbox.env` ([HostPaths.withSandbox], m5-39). Fails naming why it cannot be built.
 * [networkHosts] adds a runner's hosts to its attempt's network proxy (m5-33), and [openReview] hears the workspace key of
 * each reviewer that runs with open outbound. The reads of its denials end when `loop run` stops ([Host.denialReads]).
 */
fun runnerSandboxFor(
    workflow: WorkflowFile,
    host: Host,
    networkHosts: (AttemptId, List<String>) -> Unit = { _, _ -> },
    openReview: (key: String) -> Unit = {},
): Result<RunnerSandbox?> =
    runCatching {
        val config = workflow.config.sandbox?.takeUnless { it.none } ?: return Result.success(null)
        val provider =
            host.sandboxPlugins.getOrThrow().provider(config.kind)
                ?: throw IllegalStateException("no sandbox plugin serves the sandbox kind ${config.kind}")
        val paths = hostPaths(host.rawEnv, host.home, host.keychain.file, workflow.config.agent.env).getOrThrow().withSandbox(config)
        HostRunnerSandbox(
            sandbox = host.denialReads.of(provider.create()),
            config = config,
            deny = workflow.config.deny,
            loopHome = host.loopHome,
            workspaceRoot = workflow.workspaceRoot,
            host = paths,
            toolFolders = loopToolFolders(host),
            projectObjects = projectObjects(workflow, host.rawEnv),
            networkHosts = networkHosts,
            openReview = openReview,
        )
    }

/**
 * The real path of the object folder of the project of [workflow] in clone mode, the only folder a workspace's alternates
 * may name for a profile to read it; null in `hooks` mode, where a workspace borrows no objects, or when git cannot name
 * it, where a clone's git then fails loudly in the sandbox rather than reading more.
 */
internal fun projectObjects(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
): Path? = WorkspaceClones.of(workflow, hostEnv)?.let { runCatching { it.projectObjects() }.getOrNull() }

/**
 * The sandbox of the checks and holdout checks of [workflow] (m5-23): null when it has no `sandbox:` block or its kind is
 * `none`, where every check runs as before, else a [CheckSandbox] over the provider of [host] that serves the kind, with
 * the paths of this machine the agent's profile reads ([hostPaths], with the Gradle user home of `sandbox.env`). A failure
 * names why it cannot be built: every command check then could not run, never outside the sandbox. A check that holds a
 * resource of `resources:` gets what the resource plugin of its kind declares (m5-26), such as the CoreSimulator services
 * of an iOS simulator. Each check's temporary folder is made in [CheckSandbox.TEMP_ROOT] (m5-40), short enough for the
 * Unix sockets its tests bind.
 */
fun checkSandboxFor(
    workflow: WorkflowFile,
    host: Host,
): Result<CheckSandbox>? {
    val config = workflow.config.sandbox?.takeUnless { it.none } ?: return null
    return runCatching {
        val provider =
            host.sandboxPlugins.getOrThrow().provider(config.kind)
                ?: throw IllegalStateException("no sandbox plugin serves the sandbox kind ${config.kind}")
        val paths =
            hostPaths(host.rawEnv, host.home, host.keychain.file, checkPathEnv(workflow, host.rawEnv)).getOrThrow().withSandbox(config)
        CheckSandbox(
            sandbox = provider.create(),
            config = config,
            deny = workflow.config.deny,
            loopHome = host.loopHome,
            workspaceRoot = workflow.workspaceRoot,
            host = paths,
            // m5-40: `/private/tmp`, short enough for the Unix sockets a check's tests bind, where every other profile denies
            // the check's `loop-check-*` folder as it does in the user temporary folder.
            tempRoot = CheckSandbox.TEMP_ROOT,
            projectObjects = projectObjects(workflow, host.rawEnv),
            // Loaded once a check holds a resource: the workflow's load already failed on plugins it could not find.
            resources = CheckResources(workflow.config.resources) { kind -> host.resourcePlugins.getOrThrow().provider(kind) },
        )
    }
}

/**
 * The added env [hostPaths] reads for the checks of [workflow]: a check gets the host's `PATH`, never `agent.env`'s, but
 * the agent's build code can run either, so `gh` and the git credential helpers are denied in the folders of both, and
 * the Gradle user home of `agent.env` stays a denied daemon folder too.
 */
private fun checkPathEnv(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
): Map<String, String> {
    val agentEnv = workflow.config.agent.env
    val path = listOfNotNull(hostEnv[PATH], agentEnv[PATH]).filter { it.isNotBlank() }.distinct().joinToString(":")
    return agentEnv + (PATH to path)
}

/**
 * A [RunnerSandbox] whose sandbox keeps what it denied each process it wrapped, by the process's working folder, for a
 * reviewer, whose denials have no event stream (m5-19): [ReviewerDenials] takes them once the review ended.
 */
class RecordingRunnerSandbox(
    private val delegate: RunnerSandbox,
) : RunnerSandbox by delegate {
    private val kept = ConcurrentHashMap<Path, MutableList<Result<List<SandboxDenial>>>>()

    override val sandbox: Sandbox =
        object : Sandbox {
            override val kind: String get() = delegate.sandbox.kind

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
            ): SandboxedCommand = wrap(command, profile, recordDenials = true)

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
                recordDenials: Boolean,
            ): SandboxedCommand {
                val wrapped = delegate.sandbox.wrap(command, profile, recordDenials)
                if (!recordDenials) return wrapped
                return object : SandboxedCommand by wrapped {
                    override fun denials(): List<SandboxDenial> {
                        val read = runCatching { wrapped.denials() }
                        kept.computeIfAbsent(key(command.cwd)) { mutableListOf() }.add(read)
                        return read.getOrThrow()
                    }
                }
            }
        }

    /** What the processes wrapped in [workspace] were denied since the last take, each process's read in order. */
    fun take(workspace: Path): List<Result<List<SandboxDenial>>> = kept.remove(key(workspace)).orEmpty().toList()

    private fun key(folder: Path): Path = runCatching { folder.toRealPath() }.getOrDefault(folder.toAbsolutePath().normalize())
}

/**
 * The merge risk [reviewer] whose sandbox denials are recorded where its process starts (m5-19): once a review ended,
 * each denial its process read through [sandbox] is a `sandbox_denied` event of the kind `reviewer`, an incomplete read a
 * `sandbox_denials_incomplete`, of the attempt the request names, recorded as [record] says. A reviewer stopped before it
 * ended, on its timeout or a cancellation, reads them too; when it read none at all, that is a
 * `sandbox_denials_incomplete`. The review's answer stands whatever the record gives.
 */
class ReviewerDenials(
    private val reviewer: RiskReviewer,
    private val sandbox: RecordingRunnerSandbox,
    private val record: Record,
) : RiskReviewer {
    /**
     * How the events are recorded: of the project [projectId] and the run [runId], at the [clock]'s time, the target and
     * the reason redacted by [redactor], through [sink], which reports its own failures.
     */
    class Record(
        val projectId: ProjectId,
        val runId: RunId?,
        val redactor: Redactor,
        val clock: Clock,
        val sink: suspend (RecordedEvent) -> Unit,
    )

    override suspend fun review(request: RiskReviewRequest): Result<RiskReview> {
        var ended = false
        try {
            return reviewer.review(request).also { ended = it.exceptionOrNull() !is RiskReviewError.Timeout }
        } finally {
            // A cancelled review records too: the sink suspends, and the coroutine is already cancelled.
            withContext(NonCancellable) { recordDenials(request, stopped = !ended) }
        }
    }

    /**
     * Records the denials read of [request]'s processes. When the reviewer was [stopped] before it ended (its timeout, a
     * cancellation or an error) and no process's were read, records that ([DENIALS_UNREAD]), as the runner does.
     */
    private suspend fun recordDenials(
        request: RiskReviewRequest,
        stopped: Boolean,
    ) {
        val redactor = record.redactor
        val reads = sandbox.take(request.workspace)
        if (stopped && reads.isEmpty()) {
            record.sink(
                event(SandboxDenialsIncomplete, request, SandboxDenialsIncomplete.data(null, DENIALS_UNREAD, SandboxDenied.REVIEWER)),
            )
        }
        for (read in reads) {
            val denials = read.getOrElse { (it as? IncompleteDenialsException)?.denials.orEmpty() }
            denials.forEach { denial ->
                record.sink(
                    event(
                        SandboxDenied,
                        request,
                        SandboxDenied.data(redactor.redact(denial.operation), redactor.redact(denial.target), SandboxDenied.REVIEWER),
                    ),
                )
            }
            read.exceptionOrNull()?.let { error ->
                val reason = redactor.redact(error.message ?: error::class.simpleName.orEmpty())
                record.sink(
                    event(SandboxDenialsIncomplete, request, SandboxDenialsIncomplete.data(null, reason, SandboxDenied.REVIEWER)),
                )
            }
        }
    }

    private companion object {
        const val DENIALS_UNREAD = "the reviewer was stopped before it ended, its sandbox denials were not read"
    }

    private fun event(
        definition: EventDefinition,
        request: RiskReviewRequest,
        data: Map<String, String>,
    ): RecordedEvent =
        definition.event(
            ts = record.clock.now(),
            projectId = record.projectId,
            data = data,
            runId = record.runId,
            issueId = request.issueId,
            issueIdentifier = request.issueIdentifier,
            attemptId = request.attemptId,
        )
}

/**
 * The start refusal of Claude Code in the sandbox (m5-19): with `runner.kind: claude-code` and a `sandbox:` kind other
 * than `none`, `loop run` refuses to start while Claude Code's agent home under `LOOP_HOME` has no keychain, or its
 * keychain holds no login item, see [agentLoginRefusal]. Never through `claude auth status`, which loads the home's
 * config. Null when Claude Code can start.
 *
 * Loop-361: a Claude Code merge risk reviewer that runs or a Claude Code guard model ([reviewerRuntimes]) is checked
 * too, whatever the runner, since it reads its login from the same agent keychain.
 */
fun claudeCodeLoginRefusal(
    workflow: WorkflowFile,
    runnerSandbox: RunnerSandbox?,
    hostEnv: Map<String, String>,
    security: ((AgentHome) -> SecurityCommand)? = null,
): String? {
    val reviewer = RiskReviewerRuntime.ClaudeCode in reviewerRuntimes(workflow)
    if (workflow.runner.kind != ClaudeCodeSettings.KIND && !reviewer) return null
    if (workflow.config.sandbox?.takeUnless { it.none } == null || runnerSandbox == null) return null
    return agentLoginRefusal(ClaudeAgentHome.of(runnerSandbox.loopHome), runnerSandbox, hostEnv, security)
}

/**
 * The start refusal of `agy` in the sandbox (m5-22b): with a `sandbox:` kind other than `none` and `agy` to run, as the
 * runner (`runner.kind: acp` with `preset: agy`), as the Gemini merge risk reviewer that runs or as a Gemini guard model
 * (m5-36), `loop run` refuses to
 * start while agy's agent home under `LOOP_HOME` has no keychain, or its keychain holds no login item of agy's
 * ([AgyAgentHome.hasLogin]), see [agentLoginRefusal]. Null when agy can start.
 */
fun agyLoginRefusal(
    workflow: WorkflowFile,
    runnerSandbox: RunnerSandbox?,
    hostEnv: Map<String, String>,
    security: ((AgentHome) -> SecurityCommand)? = null,
): String? {
    if (workflow.config.sandbox?.takeUnless { it.none } == null || runnerSandbox == null) return null
    val reviewer = RiskReviewerRuntime.Gemini in reviewerRuntimes(workflow)
    if (!runsAgy(workflow) && !reviewer) return null
    return agentLoginRefusal(AgyAgentHome.of(runnerSandbox.loopHome), runnerSandbox, hostEnv, security)
}

/**
 * The start refusal of Codex in the sandbox (m5-21, the owner's decision of 2026-12-04): with `runner.kind:
 * codex-app-server`, or a Codex merge risk reviewer that runs, and a `sandbox:` kind other than `none`, `loop run`
 * refuses to start while Codex's agent home under `LOOP_HOME` has no login, `auth.json`, checked by its existence only,
 * never read; or when an entry a profile writes there, the login, its locks or Codex's temporary login, is a link,
 * which Loop never follows, each named ([CodexAgentHome.links]). [runnerSandbox] is the workflow's ([runnerSandboxFor]).
 * The sentence names the sign in command; null when Codex can start.
 */
fun codexLoginRefusal(
    workflow: WorkflowFile,
    runnerSandbox: RunnerSandbox?,
): String? {
    if (workflow.config.sandbox?.takeUnless { it.none } == null || runnerSandbox == null) return null
    val reviewer = RiskReviewerRuntime.Codex in reviewerRuntimes(workflow)
    if (workflow.runner.kind != CodexAppServerSettings.KIND && !reviewer) return null
    return codexHomeRefusal(runnerSandbox)
}

/**
 * Loop-469: the start refusal of the read only reviewer of [runtime] alone in the sandbox of [workflow], the check
 * [claudeCodeLoginRefusal], [codexLoginRefusal] and [agyLoginRefusal] make beside the runner's, for `loop doctor` to say
 * on the line of that reviewer, the comment reader for one. Null with no sandbox, or when it can start.
 */
fun reviewerLoginRefusal(
    runtime: RiskReviewerRuntime,
    workflow: WorkflowFile,
    runnerSandbox: RunnerSandbox?,
    hostEnv: Map<String, String>,
    security: ((AgentHome) -> SecurityCommand)? = null,
): String? {
    if (workflow.config.sandbox?.takeUnless { it.none } == null || runnerSandbox == null) return null
    return when (runtime) {
        RiskReviewerRuntime.ClaudeCode -> agentLoginRefusal(ClaudeAgentHome.of(runnerSandbox.loopHome), runnerSandbox, hostEnv, security)
        RiskReviewerRuntime.Gemini -> agentLoginRefusal(AgyAgentHome.of(runnerSandbox.loopHome), runnerSandbox, hostEnv, security)
        RiskReviewerRuntime.Codex -> codexHomeRefusal(runnerSandbox)
    }
}

/** Why Codex cannot start in [runnerSandbox], its agent home holding a link or no login; null when it can. */
private fun codexHomeRefusal(runnerSandbox: RunnerSandbox): String? {
    val home = CodexAgentHome.of(runnerSandbox.loopHome)
    val signIn = "run `${CodexAgentHome.SIGN_IN_COMMAND}` and sign in"
    val links = home.links()
    if (links.isNotEmpty()) {
        return "the Codex agent home holds a link, which Loop never follows: ${links.joinToString(", ")}; " +
            "run `${CodexAgentHome.SIGN_IN_COMMAND}`, which removes it, and sign in"
    }
    if (!home.hasLogin()) return "Codex has no agent login at ${home.login} to run in the sandbox: $signIn"
    return null
}

/** The first line [argv] printed, trimmed; fails when it exits non zero, prints nothing or runs past 10 seconds. */
private fun command(
    argv: List<String>,
    env: Map<String, String>,
): String {
    val builder = ProcessBuilder(argv).redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD)
    builder.environment().clear()
    listOf(PATH, "HOME", "USER", "LOGNAME").forEach { name -> env[name]?.let { builder.environment()[name] = it } }
    val process = builder.redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
    if (!process.waitFor(COMMAND_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        throw IllegalStateException("${argv.joinToString(" ")} did not end within $COMMAND_SECONDS seconds")
    }
    val line =
        process.inputStream
            .bufferedReader()
            .readText()
            .lineSequence()
            .firstOrNull()
            ?.trim()
            .orEmpty()
    check(process.exitValue() == 0 && line.isNotEmpty()) { "${argv.joinToString(" ")} failed, exit ${process.exitValue()}" }
    return line
}

private const val PATH = "PATH"
private const val GRADLE_USER_HOME = "GRADLE_USER_HOME"
private const val COMMAND_SECONDS = 10L
