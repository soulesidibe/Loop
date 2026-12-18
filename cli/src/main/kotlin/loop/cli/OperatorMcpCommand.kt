package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import loop.api.LedgerRow
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.SecretRedactor
import loop.api.WaitingIssue
import loop.core.operator.MachineView
import loop.core.operator.OperatorStore
import loop.core.operator.OperatorView
import loop.core.operator.SequencedEvent
import loop.core.operator.issueNotRecorded
import loop.core.operator.redacted
import loop.core.trackers.IssueIdDisplay
import loop.core.workflow.WorkflowFile
import loop.mcp.MachineOperatorHandler
import loop.mcp.OperatorHandler
import loop.mcp.OperatorMcpServer
import loop.mcp.ToolReply
import loop.store.SqliteEventStore
import loop.store.StoreError
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/**
 * `loop operator <subcommand>` (op-05): the operator's commands, never an agent's. Since op-10 it refuses inside an
 * attempt itself, before any subcommand runs, so every subcommand inherits the guard.
 */
class OperatorCommand(
    private val host: Host,
) : CliktCommand(name = "operator") {
    init {
        subcommands(OperatorMcpCommand(host))
    }

    override fun help(context: Context): String = "Commands for the operator, refused inside an attempt"

    override fun run() {
        if (insideAttempt(host.rawEnv)) {
            val path = listOf("loop", commandName) + currentContext.invokedSubcommands.map { it.commandName }
            echo("${path.joinToString(" ")}: $REFUSED.", err = true)
            throw ProgramResult(EXIT_IN_ATTEMPT)
        }
    }

    internal companion object {
        /** What a command of the operator says inside an attempt, before anything is read. */
        const val REFUSED = "refused inside a Loop attempt, only an operator runs it. Nothing was read"
        const val EXIT_IN_ATTEMPT = 5
    }
}

/**
 * `loop operator mcp [--workflow WORKFLOW.md]` (op-05): the operator's MCP server on stdio, `loop-operator`, so an MCP
 * host such as Claude Code, Codex or Cursor sees what Loop does in the project. It serves the four read tools of
 * [OperatorMcpServer] over the read model [OperatorView]: `status`, `waits`, `issue_timeline` and `spend_today`.
 *
 * It only reads. The store is opened read only ([SqliteEventStore.openReadOnly]): nothing is created or migrated, a
 * missing store or one of an older schema fails at startup, and SQLite itself refuses a write. It reads no tracker,
 * so it needs no credential. Every string of a reply goes through the command's redactor before the reply is
 * serialized, as `loop trace` redacts what it prints. It opens no port: remotely it runs as `ssh <host> loop operator
 * mcp`, and the operator's SSH key is the only authentication.
 *
 * Each call reads only what its tool needs, off the protocol's thread (op-10): `status` the run file, `waits` neither
 * the run file nor the machine config, `issue_timeline` the run file to tell a running attempt from a crashed one, and
 * `spend_today` both. The run file is read again for each call, so the live run is the one of the moment; when it
 * cannot be read `status` fails, while `issue_timeline` and `spend_today` answer and say why in `run_file_error`.
 * `WORKFLOW.md` is read again when its modification time changed, so new budgets or trackers apply in a long session;
 * one that no longer loads leaves the last one that did in use, and the reason on stderr.
 *
 * It is never an agent's. It refuses to start inside an attempt (`LOOP_ATTEMPT_ID` set) with exit 5, as `loop approve`
 * does, before anything is read, both in [OperatorCommand] and here, and the deny list's `operator` entry denies `loop
 * operator` to an agent by name and by the launcher path. It is distinct from `loop tool mcp`, the agent's server.
 * Stdout belongs to the protocol: every line this command prints goes to stderr. Exit codes: 1 startup, 3 store, 5
 * inside an attempt.
 */
class OperatorMcpCommand(
    private val host: Host,
) : GuardedCommand("mcp", host) {
    private val workflowPath by option("--workflow", help = "The workflow file, default ./WORKFLOW.md")
    private val all by option(
        "--all",
        help = "Serve every project under LOOP_HOME, reading no workflow: each tool takes an optional project",
    ).flag()

    override fun help(context: Context): String = "Serve the operator's read only view of Loop over MCP on stdio"

    /** What a tool reads besides the store. */
    private enum class Needs { NOTHING, RUN, RUN_OR_UNKNOWN, RUN_OR_UNKNOWN_AND_MACHINE }

    /** The run file read for one call: the live run and its drain, or why the run file could not be read. */
    private data class RunRead(
        val live: RunId?,
        val drain: Boolean,
        val error: String?,
    )

    override fun body(scope: RedactorScope) {
        // Before anything is read: an agent must never reach the operator's view, whatever path reached this command.
        if (insideAttempt(host.rawEnv)) fail(OperatorCommand.REFUSED, OperatorCommand.EXIT_IN_ATTEMPT)
        if (all) {
            if (workflowPath != null) throw UsageError("--all takes no --workflow, it serves every project under LOOP_HOME")
            return serveMachine(scope)
        }
        val project = host.openProject(workflowPath ?: DEFAULT_WORKFLOW, Access.READ, scope)
        val projectId = project.projectId
        val files = RunFiles(host.loopHome, projectId)
        val store = project.readOnlyStore().getOrElse { fail(it.sentence(), EXIT_STORE) }
        val redactor = Redactor { redact(it) }
        val workflows = Workflows(project)
        store.use {
            val source = StoreReads(store)
            val handler =
                object : OperatorHandler {
                    override suspend fun status() = reply(Needs.RUN) { status() }

                    override suspend fun waits() = reply(Needs.NOTHING) { waits() }

                    override suspend fun spendToday() = reply(Needs.RUN_OR_UNKNOWN_AND_MACHINE) { spendToday() }

                    override suspend fun timeline(issue: String): ToolReply {
                        val ids = withContext(Dispatchers.IO) { workflows.current() }.ids
                        val typed =
                            ids.typed(issue).getOrElse {
                                return ToolReply(redact("${it.message}."), isError = true)
                            }
                        // Loop-498: the id or the identifier, resolved in the store; an issue it recorded nothing for is an error.
                        return reply(Needs.RUN_OR_UNKNOWN, issueNotRecorded(issue)) { issueTimeline(typed) }
                    }

                    /**
                     * One read of a fresh [OperatorView], its JSON as text, or its failure as a tool error. A read that
                     * finds nothing is the tool error [nothing].
                     */
                    private suspend fun reply(
                        needs: Needs,
                        nothing: String? = null,
                        read: suspend OperatorView.() -> Result<JsonObject?>,
                    ): ToolReply {
                        // The run file read may sleep once on a half written record, and every read here touches the disk.
                        val (loaded, run, machine) =
                            withContext(Dispatchers.IO) {
                                Triple(
                                    workflows.current(),
                                    if (needs == Needs.NOTHING) RunRead(null, false, null) else runRead(files),
                                    if (needs == Needs.RUN_OR_UNKNOWN_AND_MACHINE) readMachineLimits(host.loopHome) else null to null,
                                )
                            }
                        if (needs == Needs.RUN && run.error != null) {
                            return ToolReply(redact("cannot read the run file at ${files.runFile}: ${run.error}."), isError = true)
                        }
                        val view =
                            OperatorView(
                                source,
                                projectId,
                                loaded.ids,
                                run.live,
                                loaded.workflow.config.budgets,
                                machine.first,
                                run.drain,
                                machine.second?.let { redact(it) },
                                redactor = redactor,
                                runFileError = run.error?.let { redact("cannot read the run file at ${files.runFile}: $it") },
                            )
                        return view.read().fold(
                            onSuccess = { found ->
                                found?.let { ToolReply(redacted(it, redactor).toString()) }
                                    ?: ToolReply(redact("$nothing."), isError = true)
                            },
                            onFailure = {
                                ToolReply(
                                    redact("cannot read the store at ${project.storeFile}: ${it.sentence()}."),
                                    isError = true,
                                )
                            },
                        )
                    }
                }
            runBlocking { OperatorMcpServer.serve(System.`in`, System.out, host.loopVersion, handler) }
        }
    }

    /** The run the run file names as live and whether a drain was asked of it, or why the run file could not be read. */
    private fun runRead(files: RunFiles): RunRead =
        try {
            val live = liveRun(files)
            RunRead(live, live?.let { files.drainRequested(it.value) } ?: false, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RunRead(null, false, e.sentence())
        }

    /** The run the run file names as live, null when none is. Throws when the run file cannot be read. */
    private fun liveRun(files: RunFiles): RunId? =
        when (val peek = files.peek()) {
            is RunFiles.Peek.Live -> RunId(peek.record.runId)
            is RunFiles.Peek.Unreadable -> throw IOException(peek.error.sentence(), peek.error)
            RunFiles.Peek.Nothing, is RunFiles.Peek.Gone -> null
        }

    /**
     * `loop operator mcp --all` (op-17): the machine wide server, every project under `LOOP_HOME` from one MCP entry,
     * over [MachineView]. It reads no `WORKFLOW.md`, so it needs no project and knows no project's budgets: spend is held
     * against the machine's day budgets. Each call reads the projects and their run files again, so a project that
     * started since shows. Every string of a reply goes through the redactor of the Keychain values this host reads.
     *
     * A Loop home no run created a store in yet starts the server all the same, with no project but those of live runs
     * and every read empty: the store is opened at the first call that finds it. A store that cannot be opened for
     * another reason, such as an older schema, fails at startup with exit 3, as without `--all`.
     */
    private fun serveMachine(scope: RedactorScope) {
        val machineStore = MachineStore(host.loopHome)
        machineStore.get().onFailure { fail(it.sentence(), EXIT_STORE) }
        val redactor = SecretRedactor().also { it.learn(keychainSecrets(host.keychain)) }
        scope.redactor = redactor
        val redact: (String) -> String = { redactor.redact(it) }
        machineStore.use {
            val handler =
                object : MachineOperatorHandler {
                    override suspend fun projects() =
                        try {
                            machine { ToolReply(redacted(projectList(), redactor).toString()) }
                        } catch (e: StoreUnreadable) {
                            unreadable(e)
                        }

                    override suspend fun status(project: String?) = read(project, { status() }) { status() }

                    override suspend fun waits(project: String?) = read(project, { waits() }) { waits() }

                    override suspend fun spendToday(project: String?) = read(project, { spendToday() }) { spendToday() }

                    override suspend fun timeline(
                        project: String,
                        issue: String,
                    ) = read(project, { error("a timeline is of one project") }, issueNotRecorded(issue)) { machine ->
                        issueTimeline(machine.issueId(issue))
                    }

                    /** The machine view of the moment, its projects and their run files read again, and the machine limits. */
                    private suspend fun <T> machine(answer: suspend MachineView.() -> T): T {
                        val view =
                            withContext(Dispatchers.IO) {
                                val store = machineStore.get().getOrElse { throw StoreUnreadable(it.cause ?: it) }
                                val (limits, error) = readMachineLimits(host.loopHome)
                                machineProjects(host.loopHome, store).map { projects ->
                                    val reads = store?.let(::StoreReads) ?: NoStoreReads
                                    MachineView(reads, projects, limits, error?.let(redact), Redactor { redact(it) })
                                }
                            }
                        return view.fold(
                            onSuccess = { it.answer() },
                            onFailure = { throw StoreUnreadable(it) },
                        )
                    }

                    /**
                     * One read of every project with [every], or of the one [project] names with [one]. A read that finds
                     * nothing is the tool error [nothing].
                     */
                    private suspend fun read(
                        project: String?,
                        every: suspend MachineView.() -> Result<JsonObject>,
                        nothing: String? = null,
                        one: suspend OperatorView.(MachineView) -> Result<JsonObject?>,
                    ): ToolReply =
                        try {
                            machine {
                                val read =
                                    if (project == null) {
                                        every()
                                    } else {
                                        val found =
                                            this.project(project).getOrElse {
                                                return@machine ToolReply(redact("${it.message}."), isError = true)
                                            }
                                        view(found).one(this)
                                    }
                                read.fold(
                                    onSuccess = { found ->
                                        found?.let { ToolReply(redacted(it, redactor).toString()) }
                                            ?: ToolReply(redact("$nothing."), isError = true)
                                    },
                                    onFailure = { throw StoreUnreadable(it) },
                                )
                            }
                        } catch (e: StoreUnreadable) {
                            unreadable(e)
                        }

                    private fun unreadable(e: StoreUnreadable): ToolReply =
                        ToolReply(
                            redact("cannot read the store at ${host.loopHome.resolve(SqliteEventStore.FILE_NAME)}: ${e.cause.sentence()}."),
                            isError = true,
                        )
                }
            runBlocking { OperatorMcpServer.serve(System.`in`, System.out, host.loopVersion, handler) }
        }
    }

    /** A store read of the machine wide server that failed, its [cause] the store's failure. */
    private class StoreUnreadable(
        override val cause: Throwable,
    ) : Exception(cause)

    /**
     * The machine store of `loop operator mcp --all` (op-17), opened read only at the first call that finds it: null
     * while no run created it, so the server starts on a Loop home with no store yet. A failure's message is the
     * sentence `cannot open the store at <file>: <reason>`.
     */
    private class MachineStore(
        private val loopHome: Path,
    ) : AutoCloseable {
        private var store: SqliteEventStore? = null

        @Synchronized
        fun get(): Result<SqliteEventStore?> {
            store?.let { return Result.success(it) }
            return machineReadOnlyStore(loopHome).fold(
                onSuccess = { opened -> Result.success(opened.also { store = it }) },
                onFailure = { if (it.cause is StoreError.NotCreated) Result.success(null) else Result.failure(it) },
            )
        }

        @Synchronized
        override fun close() {
            store?.close()
        }
    }

    /**
     * The project's `WORKFLOW.md` as last loaded (op-10): read again when its modification time changed since the last
     * try, so a long session applies new budgets or trackers. The project id stays the one of the start, from the path. A
     * workflow that no longer loads keeps the last one that did, with the reason on stderr once per change.
     */
    private inner class Workflows(
        private val project: OpenedProject,
    ) {
        private val file = project.workflow.path
        private var loaded = Loaded(project.workflow, project.ids)
        private var seen: FileTime? = modified()

        /** The workflow and how ids read and show by its trackers. */
        inner class Loaded(
            val workflow: WorkflowFile,
            val ids: IssueIdDisplay,
        )

        @Synchronized
        fun current(): Loaded {
            val now = modified()
            if (now == null || now == seen) return loaded
            seen = now
            host
                .workflowLoader(deferSecrets = true)
                .load(file)
                .onSuccess { workflow ->
                    project.redactor.learn(keychainSecrets(host.keychain))
                    project.redactor.learn(secretValues(workflow, host.rawEnv))
                    loaded = Loaded(workflow, IssueIdDisplay.of(workflow.trackers))
                }.onFailure {
                    echo(
                        redact("loop operator mcp: cannot load $file again: ${it.sentence()}. The last loaded one stays in use."),
                        err = true,
                    )
                }
            return loaded
        }

        private fun modified(): FileTime? = runCatching { Files.getLastModifiedTime(file) }.getOrNull()
    }

    private fun fail(
        message: String,
        code: Int,
    ): Nothing {
        echo(redact("loop operator mcp: $message."), err = true)
        throw ProgramResult(code)
    }

    private companion object {
        const val EXIT_STORE = 3
        const val DEFAULT_WORKFLOW = "WORKFLOW.md"
    }
}

/**
 * The reads of [OperatorView] on the store, nothing else of it, for `loop operator mcp` and `loop status --line`. Each
 * event keeps the sequence number the store gave it (op-10), so a timeline orders by it, not by a clock.
 */
internal class StoreReads(
    private val store: SqliteEventStore,
) : OperatorStore {
    override suspend fun eventsOfKinds(
        projectId: ProjectId,
        kinds: Set<String>,
    ): Result<List<SequencedEvent>> =
        store.eventsOfKinds(projectId, kinds).map { events ->
            events.map { SequencedEvent(it.seq, it.event) }
        }

    override suspend fun eventsForIssue(
        projectId: ProjectId,
        issueId: String,
    ): Result<List<SequencedEvent>> =
        store.eventsForIssue(projectId, issueId).map { events ->
            events.map { SequencedEvent(it.seq, it.event) }
        }

    override suspend fun issueIdsNamed(
        projectId: ProjectId,
        identifier: String,
    ): Result<List<String>> = store.issueIdsNamed(projectId, identifier)

    override suspend fun parked(projectId: ProjectId): Result<List<ParkedIssue>> = store.list(projectId)

    override suspend fun waits(projectId: ProjectId): Result<List<WaitingIssue>> = store.waitingIssues(projectId)

    override suspend fun attemptRowsSince(
        projectId: ProjectId,
        since: Instant,
    ): Result<List<LedgerRow>> = store.attemptRowsSince(projectId, since)

    override suspend fun machineAttemptRowsSince(since: Instant): Result<List<LedgerRow>> = store.machineAttemptRowsSince(since)

    override suspend fun eventsOfKindsInRun(
        projectId: ProjectId,
        runId: RunId,
        kinds: Set<String>,
    ): Result<List<SequencedEvent>> =
        store.eventsOfKindsInRun(projectId, runId, kinds).map { events ->
            events.map { SequencedEvent(it.seq, it.event) }
        }

    override suspend fun finishedCostsSince(
        projectId: ProjectId,
        since: Instant,
    ): Result<List<Double?>> = store.finishedCostsSince(projectId, since)
}

/** The reads of a Loop home no run created a store in yet (op-17): nothing was recorded, so every read is empty. */
internal object NoStoreReads : OperatorStore {
    override suspend fun eventsOfKinds(
        projectId: ProjectId,
        kinds: Set<String>,
    ): Result<List<SequencedEvent>> = Result.success(emptyList())

    override suspend fun eventsForIssue(
        projectId: ProjectId,
        issueId: String,
    ): Result<List<SequencedEvent>> = Result.success(emptyList())

    override suspend fun issueIdsNamed(
        projectId: ProjectId,
        identifier: String,
    ): Result<List<String>> = Result.success(emptyList())

    override suspend fun parked(projectId: ProjectId): Result<List<ParkedIssue>> = Result.success(emptyList())

    override suspend fun waits(projectId: ProjectId): Result<List<WaitingIssue>> = Result.success(emptyList())

    override suspend fun attemptRowsSince(
        projectId: ProjectId,
        since: Instant,
    ): Result<List<LedgerRow>> = Result.success(emptyList())

    override suspend fun machineAttemptRowsSince(since: Instant): Result<List<LedgerRow>> = Result.success(emptyList())
}
