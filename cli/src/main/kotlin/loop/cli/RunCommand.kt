package loop.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.ResourceDeclaration
import loop.api.RiskReviewer
import loop.api.RunId
import loop.api.SecretRedactor
import loop.core.approvals.ApprovalLog
import loop.core.approvals.ApprovalRequests
import loop.core.approvals.ApprovalTransaction
import loop.core.approvals.ApprovedCommand
import loop.core.approvals.ApprovedRuns
import loop.core.approvals.AttemptDenials
import loop.core.approvals.DeniedAction
import loop.core.approvals.GuardModels
import loop.core.approvals.HostApprovals
import loop.core.audit.AttemptAudits
import loop.core.audit.NetworkAudit
import loop.core.broker.AttemptTokens
import loop.core.broker.BrokerResources
import loop.core.broker.BrokerSocket
import loop.core.broker.BrokerUiTests
import loop.core.broker.NetworkProxyBroker
import loop.core.broker.SocketBroker
import loop.core.broker.ToolBroker
import loop.core.channel.RequestComments
import loop.core.channel.TerminalChannel
import loop.core.events.DeliveryQueuePaused
import loop.core.events.MergeCheckFinished
import loop.core.events.ReactionSkipped
import loop.core.events.ReactionTriggered
import loop.core.events.RunStopped
import loop.core.ledger.JsonlTurnLedger
import loop.core.log.HumanLog
import loop.core.log.KeyValueLog
import loop.core.log.LogContext
import loop.core.log.LogLevel
import loop.core.log.LogOutcome
import loop.core.operator.OperatorView
import loop.core.orchestrator.Orchestrator
import loop.core.orchestrator.TickResult
import loop.core.orchestrator.attemptFile
import loop.core.orchestrator.highestRecordedThreshold
import loop.core.reactions.ReactionMarks
import loop.core.resources.ResourceGrants
import loop.core.resources.ResourceLocks
import loop.core.sandbox.HostPaths
import loop.core.template.TemplateEngine
import loop.core.verify.CheckRunner
import loop.core.verify.EvidenceFiles
import loop.core.verify.GitSandboxes
import loop.core.verify.Holdouts
import loop.core.verify.WorkspaceFingerprinter
import loop.core.verify.WorkspaceGit
import loop.core.workflow.Preflight
import loop.core.workflow.PreflightCheck
import loop.core.workflow.WorkflowFile
import loop.core.workspace.GradleDistributions
import loop.core.workspace.HookSandbox
import loop.core.workspace.ShellHookRunner
import loop.core.workspace.SwiftPackageCopies
import loop.core.workspace.WorkspaceClones
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import loop.runner.process.DenyMatcher
import loop.runner.process.agentEnvironment
import loop.store.GzipAttemptRecords
import loop.tracker.github.GitHubClients
import loop.tracker.github.GitHubTransport
import loop.tracker.github.JdkGitHubTransport
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration

/**
 * `loop run [path-to-WORKFLOW.md] [--once]` (plan D15). A daemon until SIGINT or
 * SIGTERM, which cancel the running attempt and kill its process tree. `--once`
 * runs one tick, waits for its attempts and prints the summary of plan U3.
 * Exits nonzero only when startup fails or, with `--once`, when no tracker answered,
 * never for an attempt's outcome. A daemon
 * stopped by a signal or `loop stop` exits 0 once it unwound in time (m1-34), and one
 * that drained after `loop drain` ends by itself with 0 (m4-10).
 */
class RunCommand(
    private val host: Host,
) : GuardedCommand("run", host) {
    private val workflowPath by argument(
        name = "path-to-WORKFLOW.md",
        help = "The workflow file, default ./WORKFLOW.md",
    ).optional()
    private val once by option("--once", help = "Run one tick, wait for its attempts, then exit").flag()

    /** The operator log and the ids of the run, once they exist: an internal error then goes through them. */
    private var operatorLog: KeyValueLog? = null
    private var logContext = LogContext()

    /** Background threads log too, so the log's lines and the notices of the terminal channel are written under one lock. */
    private val sinkLock = Any()

    /** The first exception no code of the run handled (m1-26); once set, the run is canceled for it. */
    private val failure = AtomicReference<Throwable?>()

    override fun reportInternalError(
        error: Exception,
        redactor: Redactor,
    ) {
        val log = operatorLog ?: return super.reportInternalError(error, redactor)
        log.log(LogLevel.ERROR, "run", LogOutcome.FAILED, logContext, reason = "internal error: ${error.sentence()}")
        echoStackTrace(error, redactor)
    }

    override fun help(context: Context): String = "Poll the tracker and start an attempt for each eligible issue"

    override fun body(scope: RedactorScope) {
        val clock = Clock.System
        val templates = TemplateEngine()
        // Plan D5: the startup preflight's workflow is the loaded workflow, the orchestrator reruns it every tick.
        // r1-06: the startup checks are those of StartupChecks, which loop doctor calls too.
        val startup = StartupChecks(host, templates)
        // m1-11: one redactor for the run, shared by the log, the store and the orchestrator. It knows
        // the secrets of a best effort read of WORKFLOW.md before the startup preflight, those of the
        // loaded workflow after it, and the orchestrator adds those of every workflow its preflight reads.
        val project = host.openProject(workflowPath ?: DEFAULT_WORKFLOW, Access.WRITE, scope, startup::load)
        val preflight = startup.preflight
        // bl-221: what the startup preflight warned about, printed once the redactor knows the workflow's secrets.
        val preflightWarnings = startup.warnings
        val workflow = project.workflow
        val redactor = project.redactor
        // m4-47: the logs show bare ids with no `trackers:`, namespaced ids with it.
        val log = KeyValueLog({ line -> synchronized(sinkLock) { echo(line, err = true) } }, clock, redactor, project.ids::id)
        operatorLog = log
        // m3-05: unknown keys under a plugin's section stay allowed, for forward compatibility, with a warning each.
        workflow.configWarnings.forEach { warn(redactor.redact(it)) }
        preflightWarnings.forEach { warn(redactor.redact(it)) }
        shortSecretNames(workflow, host.rawEnv).forEach { name -> warn(shortSecretWarning(name)) }
        // bl-06: the template is the only source of the prompt, so the issue body, and the answers under its comments,
        // reach the agent only through issue.description. A warning, never a failure: the run goes on.
        if (templates.parse(workflow.promptTemplate).getOrNull()?.uses("issue", "description") == false) {
            warn(
                "the prompt template never uses issue.description, " +
                    "so the agent will not see the issue body or the answers under ## Comments",
            )
        }
        val runId = RunId(UUID.randomUUID().toString())
        val projectId = project.projectId
        val runFiles = RunFiles(host.loopHome, projectId)
        // m1-09: one live run per project (ADR 0001), so `loop stop` has one unambiguous target.
        val record = RunRecord.ofCurrentProcess(runId.value, workflow.path)
        val acquired =
            try {
                runFiles.acquire(record)
            } catch (e: IOException) {
                fail("cannot write the run file at ${runFiles.runFile}: ${e.ioSentence()}")
            }
        val runLock =
            when (acquired) {
                is RunFiles.Acquired.Held -> acquired.lock
                is RunFiles.Acquired.Busy -> {
                    val pid = acquired.record?.let { " (pid ${it.pid})" } ?: ""
                    fail("a run is already in progress for project ${projectId.value}$pid. Run loop stop first")
                }
            }
        try {
            runHoldingLock(project, runId, runFiles, runLock, log, clock, templates, preflight)
        } finally {
            // Normally already released before the shutdown hook lets the JVM go; this covers a failed startup.
            runLock.release()
        }
    }

    /**
     * The run itself, once it holds the run file of its project. A canceled run records the run
     * level `run_stopped` event once its attempts unwound, before the store closes; the run end
     * line and the release of the run file happen before the shutdown hook lets the JVM exit.
     * Workspaces are never removed on a cancel.
     */
    private fun runHoldingLock(
        project: OpenedProject,
        runId: RunId,
        runFiles: RunFiles,
        runLock: RunLock,
        log: KeyValueLog,
        clock: Clock,
        templates: TemplateEngine,
        preflight: Preflight,
    ) {
        val workflow = project.workflow
        val projectId = project.projectId
        val redactor = project.redactor
        val context = LogContext(runId = runId, projectId = projectId)
        logContext = context
        // m2-23: the trackers are built once, but a move to a handoff state removes the required labels of the effective
        // workflow, which follows reloads, so the issue leaves the active set the next poll checks. m4-13: each tracker
        // polled on its own, a handoff removing the labels of the issue's own tracker; one a reload removed keeps its own.
        val trackersAt = AtomicReference(workflow.trackers)
        // m4-48 (bl-50): one GitHub client per API origin and token for the life of the run, shared by the trackers and
        // pull request delivery, the CI wait's polls included, so a request one of them spends holds the others. op-07: the
        // redactor learns each installation token a GitHub App gets before it is used; op-14: and forgets each one once
        // it ended, so a run of weeks does not keep one per hour, and both logs, the one `loop log` prints included, show
        // each call sent again with a new token after GitHub refused one. The human log is built further down.
        val humanNotes = AtomicReference<HumanLog?>(null)
        val gitHub =
            gitHubClients(redactor) { line ->
                log.log(LogLevel.WARN, GITHUB_APP_TOKEN_EVENT, LogOutcome.ROTATED, context, reason = line)
                humanNotes.get()?.note(line)
            }
        val tracker =
            project.trackerPoll(
                onWarning = { warning -> log.log(LogLevel.WARN, "tracker", LogOutcome.FAILED, context, reason = warning.trimEnd('.')) },
                onMalformed = { malformed -> log.log(LogLevel.WARN, "tracker", LogOutcome.FAILED, context, reason = malformed.sentence()) },
                requiredLabels = { id -> (trackersAt.get().entry(id) ?: workflow.trackers.entry(id))?.requiredLabels.orEmpty() },
                gitHub = gitHub,
            )
        val runnerCheck = host.runnerPreflight(workflow)
        runnerCheck.warnings.forEach { warn(redactor.redact(it)) }
        runnerCheck.error?.let { fail(it) }
        // m1-15: each attempt builds its runner and workspaces from the workflow it starts with, so a reload of the
        // runner settings, of a $VAR the agent env must not see, of workspace.root or of a hook reaches the next attempt.
        val holdoutDir = Holdouts.dir(host.loopHome)
        // m3-04: the startup preflight loaded the workflow through these plugins, so they were found.
        val runnerPlugins = host.runnerPlugins.getOrThrow()
        // m5-19: under a sandbox kind other than none, every process of the runner and of the reviewer is wrapped by it.
        val runnerSandbox = runnerSandboxFor(workflow, host).getOrElse { fail("cannot build the sandbox of the runner: ${it.sentence()}") }
        // m5-33: the network proxies of the attempts in the sandbox, set once the broker exists below. A runner's process
        // adds its hosts to its attempt's proxy, a check gets its attempt's proxy in its env, and the audit hears whether
        // the proxy ran for the whole attempt.
        val networkProxies = AtomicReference<NetworkProxyBroker?>()
        val runnerHosts = { attempt: AttemptId, hosts: List<String> -> networkProxies.get()?.allowHosts(attempt, hosts) ?: Unit }
        // Review round 2 of #277: the workspace keys where a merge risk reviewer ran with open outbound, outside any proxy.
        val openReviews: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val openReview = { key: String -> openReviews += key }
        val runnerOf = { wf: WorkflowFile ->
            runnerFor(
                wf,
                runnerPlugins,
                hostEnv = host.rawEnv,
                allowedEnvNames = agentEnvAllowedNames(wf),
                holdoutDir = holdoutDir,
                sandbox = runnerSandboxFor(wf, host, runnerHosts, openReview).getOrThrow(),
            )
        }
        // m5-19: a runner that cannot run in the sandbox the workflow asks for never starts outside it.
        sandboxRefusal(workflow, runnerOf(workflow).capabilities)?.let { fail(it) }
        // m5-19: Claude Code in the sandbox reads its login from its agent keychain only, so it must be signed in there. Each
        // reviewer that may run, the comment reader included (Loop-469), is checked with the runner.
        claudeCodeLoginRefusal(workflow, runnerSandbox, host.rawEnv)?.let { fail(it) }
        // m5-21: Codex in the sandbox, runner or reviewer, runs on its agent login, so it must be signed in there.
        codexLoginRefusal(workflow, runnerSandbox)?.let { fail(it) }
        // m5-22b: agy in the sandbox, runner or Gemini reviewer, reads its login from its own agent keychain, so it must be signed in there.
        agyLoginRefusal(workflow, runnerSandbox, host.rawEnv)?.let { fail(it) }
        // m5-23: nor does a check, so a sandbox of the checks that cannot be built stops the run here.
        checkSandboxFor(workflow, host)?.onFailure { fail("cannot build the sandbox of the checks: ${it.sentence()}") }
        // Loop-302: nor does Loop's own git in a workspace, so a git profile that cannot run `git version` stops the run here.
        gitSandboxRefusal(workflow, gitSandboxFor(workflow, host)) { it.canary(host.rawEnv) }?.let { fail(it) }
        // Loop-302: every git Loop runs in a workspace starts in the git profile of the workflow in effect, built once per
        // workflow; its denials are events of the run, through the sink made below.
        val gitSink = AtomicReference<EventSink?>()
        val gitSandboxes =
            GitSandboxCache { wf ->
                gitSandboxFor(wf, host, record = { read -> recordGitDenials(read, gitSink.get(), projectId, runId, redactor, clock) })
            }
        // m3-21: a runner that reports no cost, such as Codex, spends nothing against a dollar budget; said once at startup.
        dollarBudgetWarning(workflow, runnerOf(workflow).capabilities)?.let { warn(redactor.redact(it)) }
        // m4-06: the merge risk reviewer runs through the Claude Code command whatever the runner; said once at startup.
        riskReviewerWarning(workflow, host.rawEnv)?.let { warn(redactor.redact(it)) }
        // m5-36: a guard model that cannot run fails safe, to the operator, and says so once here.
        guardWarning(workflow, host.rawEnv)?.let { warn(redactor.redact(it)) }
        // Loop-469: so does a comment reader that cannot run, rather than on each tick an approver comments.
        commentReaderWarning(workflow, host.rawEnv)?.let { warn(redactor.redact(it)) }
        // The tests that the deny guards do not read: said once at startup, and nothing else depends on it.
        unreadTests(workflow, host.rawEnv).forEach { warn(redactor.redact(it.warning)) }
        // m5-24: the host paths of the hook profile, read once, when the first sandboxed hook needs them.
        val hookHostPaths by lazy { HostPaths.read(host.rawEnv) }
        val workspacesOf = { wf: WorkflowFile ->
            // bl-28: with workspace.git: clone, Loop makes each workspace a clone of the project, its git pinned. bl-253: the
            // git it runs in a workspace passes the layout check and gets GIT_DIR, GIT_COMMON_DIR and GIT_WORK_TREE.
            val clones = WorkspaceClones.of(wf, host.rawEnv, GitSandboxes { gitSandboxes.of(wf) })
            // m5-24: with a sandbox, the workspace hooks run in the hook profile; kind: none, or no sandbox block, changes nothing.
            val hookSandbox =
                HookSandbox.of(wf, { kind -> host.sandboxPlugins.getOrNull()?.provider(kind) }, host.loopHome) { hookHostPaths }
            // m5-12: hooks keep of the host env only the basic names and hooks.env_allow, less the referenced names.
            val hookRunner = ShellHookRunner(envAllow = wf.config.hookEnvAllowed, host = host.rawEnv, sandbox = hookSandbox)
            WorkspaceManager(Workspaces(wf.workspaceRoot), wf.config.hooks, hookRunner, clones)
        }
        val launcher = host.launcher().getOrElse { fail(it.sentence()) }
        val store = project.store().getOrElse { fail(it.sentence()) }
        // m1-39: the human readable run log, next to this key=value log. A write that fails warns here once.
        val humanLogPath = humanLogFile(host.loopHome, projectId)
        val humanLogFile =
            HumanLogFile(humanLogPath) { error ->
                log.log(
                    LogLevel.WARN,
                    "human_log",
                    LogOutcome.FAILED,
                    context,
                    fields = mapOf("path" to humanLogPath),
                    reason = error.sentence(),
                )
            }
        val humanLog = HumanLog(humanLogFile, clock, redactor, base = workflow.path.parent, names = project.ids::name)
        humanNotes.set(humanLog)
        // m4-09, bl-156: an idle sleep assertion held while an attempt, a verification or a merge check runs.
        val keepAwake = KeepAwake(host.awakeLauncher, log, context)
        // m2-19: the ledger line of each turn, in a file of its own like the human log; a failed write warns once.
        val ledgerPath = ledgerFile(host.loopHome, projectId)
        val ledgerLines =
            HumanLogFile(ledgerPath) { error ->
                log.log(
                    LogLevel.WARN,
                    "ledger",
                    LogOutcome.FAILED,
                    context,
                    fields = mapOf("path" to ledgerPath),
                    reason = error.sentence(),
                )
            }
        // m1-23: the run lock is held, so every attempt directory of this Project belongs to a dead run.
        runBlocking { sweepAttemptDirectories(host.loopHome, projectId, runId, store, redactor, log, clock) }
        // m2-18: and no live attempt writes an attempt file, so the ones past the retention go.
        pruneAttemptFiles(host.loopHome, projectId, runId, workflow.config.observability.retentionDays, log, clock)
        // m1-36: for the same reason every open attempt of this Project belongs to a dead process; it closes as abandoned.
        runBlocking { closeAbandonedAttempts(projectId, runId, store, log, clock) }
        // m4-50: and every resource lock of this Project; then each provider recovers what no live lock holds.
        val resourcePlugins =
            host.resourcePlugins.getOrElse { error ->
                log.log(
                    LogLevel.WARN,
                    "resource",
                    LogOutcome.FAILED,
                    context,
                    reason = "no resource provider recovers: ${error.sentence()}",
                )
                null
            }
        val startupLocks =
            ResourceLocks(store, store, clock, runId) { event, error ->
                log.log(LogLevel.WARN, "store", LogOutcome.FAILED, context.copy(attemptId = event.attemptId), reason = error.sentence())
            }
        runBlocking { freeAbandonedLocks(projectId, startupLocks, resourcePlugins?.providers.orEmpty(), log, context) }
        // m2-02: and every stored claim was left by a dead process; it is released and recorded.
        runBlocking { releaseAbandonedClaims(projectId, runId, store, log, clock) }
        val sink = exportingSink(workflow, store, log, context, runnerPlugins, redactor)
        gitSink.set(sink)
        // m4-25: this process prepares and gives back the resources its attempts take with request_resource, so a
        // booted device is its child, never the tool process's; the entries follow each reload.
        val resourcesAt = AtomicReference(workflow.config.resources)
        // m4-26: the read only check and the restore of a resource at the end of an attempt run with the agent env
        // policy of the current workflow, in the folder of WORKFLOW.md, the `workflow_dir` the tool process runs the
        // check of a release in.
        val allowedAt = AtomicReference(agentEnvAllowedNames(workflow))
        // m5-36: the workflow the guard model runs from, its runner sections and workspace root, the reloaded one too.
        val guardWorkflow = AtomicReference(workflow)
        val resourceCommands =
            ShellResourceCommands(
                cwd = { workflow.path.parent },
                base = { agentEnvironment(allowed = allowedAt.get(), host = host.rawEnv) },
            )
        val resourceGrants =
            ResourceGrants(
                projectId,
                ResourceLocks(store, sink, clock, runId) { event, error ->
                    log.log(LogLevel.WARN, "store", LogOutcome.FAILED, context.copy(attemptId = event.attemptId), reason = error.sentence())
                },
                resourcePlugins?.providers.orEmpty(),
                resourcesAt::get,
                // bl-204: the rows of a project whose run died are freed on the tick, its own project never peeked.
                live = { project -> projectRunLive(host.loopHome, project) },
                commands = resourceCommands,
            ) { lock, reason ->
                val fields = mapOf("kind" to lock.kind, "resource_id" to lock.resourceId)
                log.log(
                    LogLevel.WARN,
                    "resource",
                    LogOutcome.FAILED,
                    context.copy(attemptId = lock.attemptId),
                    fields = fields,
                    reason = reason,
                )
            }
        // m2-03: a check runs code the agent wrote, so it gets the agent env policy, never the full host env, and
        // the orchestrator adds only the issue and attempt ids: no tool config and no launcher on PATH. m5-11: of the
        // host only the basic names and agent.env_allow; a holdout gets LOOP_HOLDOUT from the verification.
        // m5-23: under a sandbox kind other than none, a command check starts in the check profile and a holdout check in
        // the holdout profile, the only one that reads the holdout folder.
        val checksOf = { wf: WorkflowFile ->
            val allowed = agentEnvAllowedNames(wf)
            val runner =
                coreCheckRunnerOf(
                    wf,
                    checkSandboxFor(wf, host),
                    GitSandboxes { gitSandboxes.of(wf) },
                    iosUiTestRunner = iosUiTestRunnerOf(host),
                )
            CheckRunner.byProcess {
                check,
                cwd,
                env,
                process,
                ->
                // m4-26: a command check that declares `resource:` holds a resource of that kind while it runs.
                val waiting = { kind: String, waited: Duration ->
                    val ids = context.copy(issueIdentifier = env["LOOP_ISSUE_IDENTIFIER"])
                    log.log(
                        LogLevel.WARN,
                        "check",
                        LogOutcome.PARKED,
                        ids,
                        fields = mapOf("kind" to kind),
                        reason = "waits for a $kind resource, $waited",
                    )
                }
                withCheckResource(resourceGrants, check, env, waiting) { resourceEnv ->
                    val checkEnv = checkEnvironment(env + resourceEnv, allowed, host.rawEnv) { networkProxies.get()?.env(it) }
                    runner.run(check, cwd, checkEnv, process)
                }
            }
        }
        val runner = runnerOf(workflow)
        // m3-09: a runner that declares no occupancy gets only the prompt limit and the turn cap (plan 8.3), said once
        // at startup; `loop status` says it again for each of its running attempts, whatever runner a reload picks.
        if (!runner.capabilities.occupancy) {
            log.log(
                LogLevel.WARN,
                CONTEXT_OCCUPANCY,
                LogOutcome.FAILED,
                context,
                fields = mapOf("runner" to workflow.runner.kind),
                reason =
                    "the ${workflow.runner.kind} runner reports no context occupancy, " +
                        "so only the prompt limit and the turn cap (agent.max_turns) hold for it",
            )
        }
        // m5-15: the broker of the tools. The tool process sends every call over this socket with its attempt's token,
        // and this process queues and records them, so no tool writes the store. m5-16: the resource tools too, their
        // locks in this run's store and the read only check of a release run here, with the commands of the end of an
        // attempt; and every request is treated as hostile (BrokerRules).
        val tokens = AttemptTokens()
        val brokerResources =
            BrokerResources(
                locks = { attemptRun ->
                    ResourceLocks(store, sink, clock, attemptRun) { event, error ->
                        val attempt = context.copy(attemptId = event.attemptId)
                        log.log(LogLevel.WARN, "store", LogOutcome.FAILED, attempt, reason = error.sentence())
                    }
                },
                live = { project -> projectRunLive(host.loopHome, project) },
                commands = resourceCommands,
            )
        // m5-30: request_approval, its requests in this run's store and each new one told to the human by the orchestrator,
        // set once it exists. A deny list entry is matched as the runners match it. A notice that failed is logged.
        // Loop-179: each notice runs in its own scope once the request answered, so a hook that hangs never delays the
        // answer past the client's timeout; the scope ends with the run.
        val noticesOf = AtomicReference<Orchestrator?>()
        val approvalNotices = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // m5-31: an approved command runs here, host side, through its attempt's check runner, in a scope that ends with
        // the run; the broker stops the runs of an attempt and waits for them at each turn's end and at its revoke.
        val approvedCommands = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val denyMatch = DeniedAction { entries, action -> DenyMatcher(entries).idOf(action, launcher.toString()) }
        val approvalWarnings = approvalCommandWarnings(workflow.config.approvals.runs, workflow.config.deny.entries, denyMatch)
        approvalWarnings.forEach { warn(redactor.redact(it)) }
        // m5-36: the guard model, run as a read only reviewer of the runtime its name picks, in the reviewer profile.
        // Its sandbox denials are recorded as events of the attempt it judges. Loop-361: its sandbox is built once per
        // workflow load.
        val guardSandboxes = PerWorkflow { wf: WorkflowFile -> runnerSandboxFor(wf, host) }
        // op-03: the comment reader of channel.reader runs as the guard does, read only, its sandbox the guard's.
        val readOnlyReviewer: (WorkflowFile, String) -> RiskReviewer? = { wf, model ->
            guardReviewerFor(
                wf,
                model,
                host.rawEnv,
                agentEnvAllowedNames(wf),
                holdoutDir,
                sandbox = guardSandboxes.of(wf).getOrThrow(),
                denials =
                    ReviewerDenials.Record(projectId, runId, redactor, clock) { event ->
                        sink.record(event).onFailure { error ->
                            log.log(LogLevel.WARN, "sandbox", LogOutcome.FAILED, context, reason = error.sentence())
                        }
                    },
            )
        }
        val guards = guardModels({ guardWorkflow.get() }, readOnlyReviewer)
        // m5-27: the audits of the attempts read every event of the run, the broker's policy_denied events too.
        val audits =
            attemptAuditsOf(
                host,
                networkAudited = { attempt -> networkProxies.get()?.networkAudit(attempt) ?: NetworkAudit.NOT_AUDITED },
                reviewedOpen = { key -> key in openReviews },
                guards = guards,
            )
        val brokerSink = audits.watching(sink)
        val approvalHistory: suspend (ProjectId) -> Result<List<RecordedEvent>> = { project ->
            // Loop-499: with the events that end the host approvals of an issue, its delivery and its closing.
            store.eventsOfKinds(project, HostApprovals.KINDS).map { stored -> stored.map { it.event } }
        }
        val approvals =
            ApprovalRequests(
                history = approvalHistory,
                sink = brokerSink,
                clock = clock,
                denied = denyMatch,
                notify = { request -> noticesOf.get()?.approvalRequested(request) },
                warn = { warning -> log.log(LogLevel.WARN, "approval", LogOutcome.FAILED, context, reason = warning) },
                notices = approvalNotices,
                runs = ApprovedRuns(ApprovedCommand(), approvedCommands),
                guards = guards,
                redactor = redactor,
                // m5-36: the guard's answer runs in the transaction of `loop approve` and `loop deny`. Loop-504: the audits
                // read what it records, as they read the broker's sink, so a request answered by reuse reaches them.
                transaction =
                    audits.watching(
                        ApprovalTransaction { project, decide -> store.recordDecided(project, ApprovalLog.KINDS, decide) },
                    ),
                // m5-44: the guard reads the counts of the attempt's denials.
                denials = { project -> store.eventsOfKinds(project, AttemptDenials.KINDS).map { stored -> stored.map { it.event } } },
            )
        val uiTests = BrokerUiTests(envForAttempt = { agentEnvironment(host.rawEnv, allowedAt.get()) })
        val toolBroker =
            ToolBroker(
                { token -> tokens.of(token) },
                brokerSink,
                redactor,
                clock,
                resources = brokerResources,
                approvals = approvals,
                uiTests = uiTests,
            )
        val brokerSocket =
            BrokerSocket
                .open(brokerBase(host.rawEnv), toolBroker::answer) { reason ->
                    // Loop-160: once per run of failed accepts, which back off until one works again.
                    log.log(LogLevel.WARN, "broker", LogOutcome.FAILED, context, reason = reason)
                }.getOrElse { fail("cannot open the broker socket: ${it.sentence()}") }
        // Loop-160: a throw before the use below takes the socket over closes it too, so it is never left to the next
        // sweep with its pid file. A close is idempotent, so the one of the use makes this one a no op.
        try {
            // m5-33: each attempt in the sandbox gets its network proxy with its broker token, both gone at its revoke.
            // The proxy opens a host a human approved for the attempt, read from this run's store.
            val attemptBroker =
                NetworkProxyBroker(
                    delegate = SocketBroker(brokerSocket.path, tokens, toolBroker::forget, turns = toolBroker),
                    sink = brokerSink,
                    clock = clock,
                    redactor = redactor,
                    history = approvalHistory,
                    warn = { reason -> log.log(LogLevel.WARN, "network_proxy", LogOutcome.FAILED, context, reason = reason) },
                ).also(networkProxies::set)
            val workspaceGit = WorkspaceGit(host.rawEnv)
            val orchestrator =
                Orchestrator(
                    workflow = workflow,
                    tracker = tracker,
                    runner = runner,
                    sink = sink,
                    log = log,
                    clock = clock,
                    workspaces = workspacesOf(workflow),
                    newId = { UUID.randomUUID().toString() },
                    runId = runId,
                    projectId = projectId,
                    launcher = launcher,
                    loopHome = host.loopHome,
                    hostPath = host.path,
                    javaHome = host.javaHome,
                    templates = templates,
                    // m5-13: a reload can read a Keychain item and then fail, so every tick learns the values read, whatever its result,
                    // before the orchestrator logs or records it.
                    preflight =
                        PreflightCheck {
                            try {
                                preflight.check()
                            } finally {
                                redactor.learn(keychainSecrets(host.keychain))
                            }
                        },
                    parked = store,
                    redactor = redactor,
                    secretsOf = { secretValues(it, host.rawEnv) },
                    cancelReason = { cancelReason(runFiles) },
                    // m4-10: `loop drain` names this run in its marker.
                    drainRequested = { runFiles.drainRequested(runId.value) },
                    toolConfigWriter = ToolConfigSnapshotWriter,
                    io = Dispatchers.IO,
                    loopVersion = host.loopVersion,
                    // m1-13 and m2-18: the turn 1 prompt and every runner line, redacted by the run's redactor before they are written.
                    attemptRecords = GzipAttemptRecords(redactor) { project, attempt -> attemptFile(host.loopHome, project, attempt) },
                    // m1-38: a step the store already holds for an attempt is never recorded again.
                    recordedThreshold = { attempt ->
                        highestRecordedThreshold(store.eventsForAttempt(attempt).getOrThrow().map { it.event })
                    },
                    observer = RunObservers(humanLog, keepAwake),
                    runnerFor = runnerOf,
                    workspacesFor = workspacesOf,
                    checkRunnerFor = checksOf,
                    gitSandboxFor = gitSandboxes::of,
                    fingerprinter = WorkspaceFingerprinter(workspaceGit),
                    workspaceGit = workspaceGit,
                    // Called once per applied reload: the trackers' required labels follow the new effective workflow too.
                    reloadWarnings = { previous, reloaded ->
                        trackersAt.set(reloaded.trackers)
                        resourcesAt.set(reloaded.config.resources)
                        allowedAt.set(agentEnvAllowedNames(reloaded))
                        guardWorkflow.set(reloaded)
                        // Loop-179: a command a reload adds to approvals.commands and the deny list is warned about too.
                        reloadWarnings(previous, reloaded, host.rawEnv).map(redactor::redact) +
                            approvalReloadWarnings(previous.config, reloaded.config, denyMatch).map(redactor::redact)
                    },
                    // m2-02: the retry queue, its counters and the claims survive a restart.
                    retryStates = store,
                    claims = store,
                    // m2-04: an issue whose checks run waits, and the wait survives a restart.
                    waiting = store,
                    // m2-05: each check's output, redacted by the run's redactor, beside the attempt file.
                    evidence = EvidenceFiles(host.loopHome, redactor),
                    // m2-19: a ledger line per turn, redacted before it is written, and a row per attempt in the store.
                    turnLedger = JsonlTurnLedger(ledgerLines, redactor),
                    attemptLedger = store,
                    // m2-09: the acceptance command list of each issue, frozen at its first dispatch.
                    frozenCommands = store,
                    // m3-15: one executor per delivery settings for the life of the run, so a rate limit hold lasts across ticks.
                    // m4-48: over the trackers' GitHub clients, so the hold is theirs too.
                    deliveryFor = DeliveryExecutors(host.rawEnv, gitHub = gitHub)::of,
                    // m2-28: the auto merge gate reads the delivered attempt's events, and its reviewer is read only.
                    attemptEvents = { attempt -> store.eventsForAttempt(attempt).map { events -> events.map { it.event } } },
                    issueEvents = { issue -> store.eventsForIssue(projectId, issue).map { events -> events.map { it.event } } },
                    // m5-19: in the sandbox, the reviewer's denials are recorded as events of the attempt it reviews.
                    // op-03: the comment reader of a result waiting for approval.
                    commentReaderFor = readOnlyReviewer,
                    riskReviewerFor = { wf ->
                        riskReviewerFor(
                            wf,
                            host.rawEnv,
                            agentEnvAllowedNames(wf),
                            holdoutDir,
                            sandbox = runnerSandboxFor(wf, host, openReview = openReview).getOrThrow(),
                            denials =
                                ReviewerDenials.Record(projectId, runId, redactor, clock) { event ->
                                    sink.record(event).onFailure { error ->
                                        log.log(LogLevel.WARN, "sandbox", LogOutcome.FAILED, context, reason = error.sentence())
                                    }
                                },
                        )
                    },
                    // m3-16: the machine limits of <LOOP_HOME>/config.yaml and the machine slots of the shared store.
                    // bl-101: a run file a claim cannot read counts its slots, with a warning once until it reads again.
                    machine =
                        StoreMachine(host.loopHome, store, projectId, runId, ProcessHandle.current().pid(), clock) { other, error ->
                            log.log(
                                LogLevel.WARN,
                                "machine_slot",
                                LogOutcome.FAILED,
                                context,
                                fields = mapOf("project" to other.value),
                                reason = "run file unreadable, its slots count: ${error.message ?: error::class.simpleName}",
                            )
                        },
                    // bl-175: a pause of the delivery queue an earlier run left, which this restart ends.
                    // m4-50: the resource locks of the shared store; an attempt's go at its end.
                    resourceLockStore = store,
                    // m4-25: and each provider gives back what an attempt prepared before its locks go.
                    resourceGrants = resourceGrants,
                    broker = attemptBroker,
                    // op-04: the mid run requests posted on their GitHub issues and the replies that answer them, in the
                    // transaction of `loop approve --request`.
                    approvalEvents = { project, since ->
                        store.eventsOfKindsSince(project, RequestComments.KINDS, since).map { stored -> stored.map { it.event } }
                    },
                    approvalTransaction = { project, decide -> store.recordDecided(project, ApprovalLog.KINDS, decide) },
                    audits = audits,
                    // Loop-551: the wrapper's Gradle distribution, fetched on the host into the sandbox's own Gradle home.
                    gradleDistributions = gradleDistributionsOf(host),
                    // Pinned GitHub Swift packages from the base branch, mirrored on the host into ~/.loop-tools/packages.
                    swiftPackageCopies = swiftPackageCopiesOf(host),
                    // m4-30: a human is told on this terminal when a run needs them, one line per notice, under the log's lock.
                    // `terminal` is the only channel kind in M4, so a reload never changes the channel.
                    channel = TerminalChannel { line -> synchronized(sinkLock) { echo(line, err = true) } },
                    queuePausedBefore = {
                        store.eventsOfKinds(projectId, DeliveryQueuePaused.QUEUE_KINDS).getOrNull()?.let { stored ->
                            DeliveryQueuePaused.openIn(stored.map { it.event })
                        }
                    },
                    // m4-35: the ci_failed reactions of every run, so the retries of an issue are counted across a restart.
                    // m4-36: and the changes_requested ones, sent and escalated, so no review is sent twice nor told twice.
                    reactionsBefore = {
                        store.eventsOfKinds(projectId, setOf(ReactionTriggered.name, ReactionSkipped.name)).map { stored ->
                            stored.map { it.event }
                        }
                    },
                    // bl-224: the reactions and counter resets of every run, so a restart keeps a reaction's failure counter.
                    retryEventsBefore = {
                        store.eventsOfKinds(projectId, ReactionMarks.KINDS).map { stored -> stored.map { it.event } }
                    },
                    // m4-37: the merge checks of every run, so approved_green under ci: none knows the head the check passed on.
                    mergeChecksBefore = {
                        store.eventsOfKinds(projectId, setOf(MergeCheckFinished.name)).map { stored -> stored.map { it.event } }
                    },
                    // Loop-499: the host approvals of every run, for loop.approved_hosts.
                    hostApprovalsBefore = { approvalHistory(projectId) },
                )
            noticesOf.set(orchestrator)
            log.log(
                LogLevel.INFO,
                "run",
                LogOutcome.STARTED,
                context,
                // bl-210: and what the runner preflight read, such as the Claude Code version. m5-17: and the workspace.git
                // in effect, which a workflow that writes none takes from its folder.
                fields =
                    mapOf("workflow" to workflow.path, "store" to project.storeFile, "once" to once) + runnerCheck.fields +
                        mapOf("workspace_git" to workflow.workspaceGit.wire),
            )
            humanLog.runStarted(workflow.path)
            // Set when the run is canceled, for the run end line.
            var stopReason: String? = null
            val onEnd: (Boolean) -> Unit = { failed ->
                try {
                    keepAwake.close()
                    if (!failed) {
                        val reason = stopReason
                        val fields =
                            if (reason == null) emptyMap() else mapOf(RunStopped.ATTEMPTS_CANCELED to orchestrator.attemptsCanceled)
                        log.log(LogLevel.INFO, "run", LogOutcome.COMPLETED, context, fields = fields, reason = reason)
                    }
                    humanLog.runEnded(if (failed) INTERNAL_ERROR else stopReason, orchestrator.attemptsCanceled)
                } finally {
                    runLock.release()
                }
            }
            var onceFailed = false
            // The store closes inside untilSignal, so the shutdown hook waits for it.
            untilSignal(log, context, redactor, onEnd, keepAwake::close) {
                store.use {
                    // m4-42: the exporters take what their queues hold before the store closes, within about 2.5 s
                    // (ExportingSink.DRAIN_TIMEOUT and CLOSE_TIMEOUT), so a hanging collector never outlasts the stop grace.
                    // m5-15: the socket goes first, so no request comes in once the sink closes.
                    sink.use {
                        brokerSocket.use {
                            try {
                                // m5-43: a request whose guard a stop of the last run cut short goes to the operator.
                                approvals.settleStopped(projectId)
                                // m1-16, spec 8.6: the workspaces of terminal issues go before the first tick, in both modes.
                                orchestrator.removeTerminalWorkspaces()
                                // op-15: the status snapshot `loop status --line` prints without opening the store.
                                val snapshots =
                                    StatusSnapshotWriter(
                                        file = runFiles.statusFile,
                                        runId = runId.value,
                                        clock = clock,
                                        redact = redactor::redact,
                                        counts = {
                                            val budgets = guardWorkflow.get().config.budgets
                                            OperatorView(StoreReads(store), projectId, project.ids, runId, budgets, null, clock = clock)
                                                .lineCounts()
                                        },
                                        onFailure = { reason ->
                                            log.log(LogLevel.WARN, "status", LogOutcome.FAILED, context, reason = reason)
                                        },
                                    )
                                withResourceTicks(resourceGrants, resourcesAt::get, log, context, snapshots) {
                                    if (once) {
                                        val tick = orchestrator.tick()
                                        // Loop-512: what comes next for an attempt with no handoff, null when unreadable.
                                        val parked = store.list(projectId).getOrNull()?.mapTo(HashSet()) { it.issueId }
                                        onceFailed = printSummary(tick, guardWorkflow.get(), parked, redactor)
                                    } else {
                                        orchestrator.runUntilCancelled()
                                        // m4-10: the daemon returns only once it drained after `loop drain`.
                                        stopReason = DRAINED
                                    }
                                }
                            } catch (e: CancellationException) {
                                // The attempts have unwound (each recorded canceled with this reason); the store is still open.
                                val reason = cancelReason(runFiles)
                                stopReason = reason
                                withContext(NonCancellable) {
                                    val event =
                                        RunStopped.event(
                                            ts = clock.now(),
                                            projectId = projectId,
                                            data =
                                                mapOf(
                                                    RunStopped.REASON to reason,
                                                    RunStopped.ATTEMPTS_CANCELED to orchestrator.attemptsCanceled.toString(),
                                                ),
                                            runId = runId,
                                        )
                                    store.record(event).onFailure { error ->
                                        log.log(LogLevel.WARN, "store", LogOutcome.FAILED, context, reason = error.sentence())
                                    }
                                }
                                throw e
                            }
                        }
                    }
                }
            }
            // An attempt that broke on an internal error is a failure of Loop, not an attempt outcome. A poll that no
            // tracker answered did not do what was asked, so a script that runs `--once` can see it.
            if (onceFailed) throw ProgramResult(EXIT_INTERNAL_ERROR)
        } finally {
            brokerSocket.close()
            approvalNotices.cancel()
            approvedCommands.cancel()
        }
    }

    /**
     * m5-15: the folder the broker's socket goes under, the `TMPDIR` of `loop run`, or `/tmp` when it is unset or not a
     * folder. Read from the env, since the JVM's own temporary folder on macOS does not follow `TMPDIR`.
     */
    private fun brokerBase(env: Map<String, String>): Path =
        env["TMPDIR"]
            ?.takeIf { it.isNotBlank() }
            ?.let { Path.of(it) }
            ?.takeIf { Files.isDirectory(it) }
            ?: Path.of("/tmp")

    /**
     * m4-25: runs [block] while the resource grants tick every [RESOURCE_TICK_MS], in both modes, so a lock an agent
     * took with `request_resource` is prepared, and one it released is given back and granted to the next in its
     * queue, while its turn goes on. A tick reads the store only while the workflow declares resources. A failed tick
     * logs a warning and the next one tries again. The ticks stop when [block] returns or is canceled, and the grants
     * close, which interrupts the provider calls still in flight. Since op-15 the status snapshot ticks beside them, every
     * [StatusSnapshots.TICK], and stops with them.
     */
    private suspend fun withResourceTicks(
        grants: ResourceGrants,
        resources: () -> List<ResourceDeclaration>,
        log: KeyValueLog,
        context: LogContext,
        snapshots: StatusSnapshotWriter,
        block: suspend () -> Unit,
    ) = coroutineScope {
        val statusTicks =
            launch {
                while (true) {
                    snapshots.tick()
                    delay(StatusSnapshots.TICK)
                }
            }
        val ticks =
            launch {
                while (true) {
                    if (resources().isNotEmpty()) {
                        grants.tick().onFailure { error ->
                            log.log(LogLevel.WARN, "resource", LogOutcome.FAILED, context, reason = "tick failed: ${error.sentence()}")
                        }
                    }
                    delay(RESOURCE_TICK_MS)
                }
            }
        try {
            block()
        } finally {
            ticks.cancel()
            statusTicks.cancel()
            // bl-208: the provider calls the ticks started in the background stop with the run.
            grants.close()
        }
    }

    /**
     * m4-42: the sink the orchestrator records into: the store, then each exporter [workflow] turns on, wrapped in the
     * run's redactor, which first learns the secrets the exporters send. Logs the plugins found, `event=plugins`, and
     * an exporter's failures, `event=export outcome=failed` at most once a minute and once more at the end of the run with
     * the events dropped then, which never stop the run. The exporters are built
     * once: a reload that changes `exporters:` is checked by the preflight and takes effect at the next run.
     */
    private fun exportingSink(
        workflow: WorkflowFile,
        store: EventSink,
        log: KeyValueLog,
        context: LogContext,
        runners: RunnerPlugins,
        redactor: SecretRedactor,
    ): ExportingSink {
        // The startup preflight checked the sections, so the plugins were found when the workflow turns one on.
        val exporters = host.exporterPlugins.getOrElse { ExporterPlugins.classpath }
        exporters.warnings(workflow.exporters, host.rawEnv).forEach { warn(redactor.redact(it)) }
        redactor.learn(
            exporters
                .secretEnvNames(workflow.exporters)
                .mapNotNull { name -> host.rawEnv[name]?.let { name to it } }
                .toMap()
                .filterValues { it.length >= SecretRedactor.MIN_SECRET_LENGTH },
        )
        val enabled = exporters.create(workflow.exporters, host.rawEnv, redactor)
        val trackers = host.trackerPlugins.getOrElse { TrackerPlugins.classpath }
        log.log(
            LogLevel.INFO,
            "plugins",
            LogOutcome.FOUND,
            context,
            fields =
                mapOf(
                    "runners" to runners.kinds.sorted().joinToString(","),
                    "trackers" to trackers.kinds.sorted().joinToString(","),
                    "exporters" to
                        exporters.keys
                            .sorted()
                            .joinToString(",")
                            .ifEmpty { "none" },
                    "enabled_exporters" to enabled.joinToString(",") { it.key }.ifEmpty { "none" },
                ),
        )
        return ExportingSink(store, enabled, onFailure = { key, error, failures ->
            val fields = mapOf("exporter" to key, "failures" to failures)
            log.log(LogLevel.WARN, "export", LogOutcome.FAILED, context, fields = fields, reason = error.sentence())
        })
    }

    /**
     * Why the run was canceled: `internal_error` when an unhandled exception canceled it, `stop_requested`
     * when `loop stop` created the stop marker before its SIGTERM, else `signal`.
     */
    private fun cancelReason(runFiles: RunFiles): String =
        when {
            failure.get() != null -> INTERNAL_ERROR
            runFiles.stopRequested() -> STOP_REQUESTED
            else -> SIGNAL
        }

    /**
     * Runs [block] until it returns or a SIGINT or SIGTERM cancels it. The shutdown hook
     * waits for [block] to finish its cancellation (attempt recorded, process tree killed,
     * store closed, run end line logged, run file released) for at most [SHUTDOWN_WAIT_SECONDS]. The reads of sandbox
     * denials end first ([DenialReads]): they can take longer than that, and a cancelled attempt is not audited.
     *
     * m1-34: a daemon stop that unwound within that grace is clean, so the hook halts the JVM
     * with 0, or with [EXIT_INTERNAL_ERROR] when an internal error canceled the run, instead of
     * the JVM's signal code. When the grace runs out, or with `--once`, the hook just returns and
     * the JVM keeps its signal code, 143 for SIGTERM and 130 for SIGINT.
     *
     * m4-09: the hook calls [release] once the wait ends, so the sleep assertion ends with the run even when the grace
     * ran out before [onEnd].
     */
    private fun untilSignal(
        log: KeyValueLog,
        context: LogContext,
        redactor: Redactor,
        onEnd: (failed: Boolean) -> Unit,
        release: () -> Unit,
        block: suspend () -> Unit,
    ) {
        val job = Job()
        val stopped = CountDownLatch(1)
        val hook =
            Thread({
                host.denialReads.end()
                job.cancel()
                val unwound = stopped.await(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)
                release()
                if (unwound && !once) {
                    // Everything the run prints went out before the latch opened; halt skips nothing else.
                    System.out.flush()
                    System.err.flush()
                    Runtime.getRuntime().halt(if (failure.get() == null) 0 else EXIT_INTERNAL_ERROR)
                }
            }, "loop-shutdown")
        Runtime.getRuntime().addShutdownHook(hook)
        // m1-26: an exception no code of the run handled, on any thread, is logged redacted and
        // stops the run; nothing exits from here, run() ends with exit 1 once the run unwound.
        // The handler goes in after the hook, so the restore in the finally always pairs with it.
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        try {
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                when {
                    error is Exception && failure.compareAndSet(null, error) ->
                        try {
                            log.log(LogLevel.ERROR, "run", LogOutcome.FAILED, context, reason = "internal error: ${error.sentence()}")
                        } finally {
                            host.denialReads.end()
                            job.cancel()
                        }
                    // A later exception keeps the first failure, and is logged redacted, never raw.
                    error is Exception ->
                        log.log(LogLevel.ERROR, "run", LogOutcome.FAILED, context, reason = "internal error: ${error.sentence()}")
                    previousHandler != null -> previousHandler.uncaughtException(thread, error)
                    else -> {
                        // What the JVM default prints. thread.threadGroup.uncaughtException would recurse into this handler.
                        System.err.print("Exception in thread \"${thread.name}\" ")
                        error.printStackTrace()
                    }
                }
            }
            runBlocking(job) { block() }
        } catch (e: CancellationException) {
            if (!job.isCancelled) throw e
            // Stopped by a signal: the attempt was cancelled and recorded, nothing left to do.
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            try {
                // Before the latch: once it opens, the shutdown hook returns or halts the JVM.
                onEnd(failure.get() != null)
                failure.get()?.let { error -> echoStackTrace(error, redactor) }
            } finally {
                stopped.countDown()
                try {
                    Runtime.getRuntime().removeShutdownHook(hook)
                } catch (e: IllegalStateException) {
                    // The JVM is already shutting down, the hook is running.
                }
            }
        }
        if (failure.get() != null) throw ProgramResult(EXIT_INTERNAL_ERROR)
    }

    /**
     * Prints the `--once` summary, see [onceSummaryLines].
     * Returns true when an attempt broke on an internal error or no tracker answered, which makes `--once` exit nonzero.
     */
    private fun printSummary(
        result: TickResult,
        workflow: WorkflowFile,
        parked: Set<String>?,
        redactor: Redactor,
    ): Boolean {
        // Loop-536: the next lines name the workflow file only when the run was given one other than the default.
        val path = workflowPath?.takeIf { it != DEFAULT_WORKFLOW }
        onceSummaryLines(result, workflow.trackers, parked, path, redactor::redact).forEach { echo(it) }
        return result.brokenAttempts > 0 || result.noTrackerAnswered
    }

    /** A startup warning, [message] without its final period. */
    private fun warn(message: String) {
        echo("loop run: warning: $message.", err = true)
    }

    /** Stops the run at startup, see [StartupFailure]. */
    private fun fail(message: String): Nothing = throw StartupFailure(message)

    private companion object {
        const val DEFAULT_WORKFLOW = "WORKFLOW.md"
        const val SHUTDOWN_WAIT_SECONDS = 10L

        /** m4-25: how often `loop run` prepares and gives back the resources of its attempts. */
        const val RESOURCE_TICK_MS = 500L
        const val CONTEXT_OCCUPANCY = "context_occupancy"
    }
}

/**
 * The audits of `loop run`'s attempts (m5-27): on the owner's home and Loop's keychain file of [host], whose secret paths
 * are deny list paths, never the empty home of tests (Loop-326). [networkAudited], [reviewedOpen] and [guards] are those
 * of [AttemptAudits].
 */
internal fun attemptAuditsOf(
    host: Host,
    networkAudited: (AttemptId) -> NetworkAudit = { NetworkAudit.NOT_AUDITED },
    reviewedOpen: (key: String) -> Boolean = { false },
    guards: GuardModels? = null,
): AttemptAudits =
    AttemptAudits(
        home = host.home,
        keychainFile = host.keychain.file,
        networkAudited = networkAudited,
        reviewedOpen = reviewedOpen,
        guards = guards,
    )

/**
 * Loop-551: what `loop run`'s attempts fetch the wrapper's Gradle distribution with, on the host, into the sandbox's own
 * Gradle home: the download of [host], the JDK's client bounded to Gradle's hosts unless a test fakes it.
 */
internal fun gradleDistributionsOf(host: Host): GradleDistributions = GradleDistributions(host.gradleDownload)

/**
 * What `loop run`'s attempts mirror pinned GitHub Swift packages with, on the host, into `~/.loop-tools/packages`:
 * the fetch of [host], git over `https` only unless a test fakes it.
 */
internal fun swiftPackageCopiesOf(host: Host): SwiftPackageCopies =
    SwiftPackageCopies(SwiftPackageCopies.packagesDir(host.home), host.swiftPackageFetch)

/** op-07: the name a GitHub App's installation token is redacted under, `[redacted:GITHUB_APP_TOKEN]`. */
private const val GITHUB_APP_TOKEN = "GITHUB_APP_TOKEN"

/** op-14: the log event of a call sent again with a new installation token after GitHub refused one. */
private const val GITHUB_APP_TOKEN_EVENT = "github_app_token"

/**
 * The GitHub clients of a run (m4-48): [redactor] learns each installation token a GitHub App gets before it is
 * used (op-07), and forgets each one once it ended, so it holds only the live ones, never one per hour (op-14).
 * [onRetry] gets one line each time a call is sent again with a new token after GitHub refused one (op-14).
 */
internal fun gitHubClients(
    redactor: SecretRedactor,
    transport: GitHubTransport = JdkGitHubTransport(),
    clock: Clock = Clock.System,
    onRetry: (String) -> Unit = {},
): GitHubClients =
    GitHubClients(
        transport,
        clock,
        onToken = { token -> redactor.learn(mapOf(GITHUB_APP_TOKEN to token)) },
        onRetired = { token -> redactor.forget(mapOf(GITHUB_APP_TOKEN to token)) },
        onRetry = onRetry,
    )
