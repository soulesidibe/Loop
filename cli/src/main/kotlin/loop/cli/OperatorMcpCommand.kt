package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import loop.api.LedgerRow
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.api.WaitingIssue
import loop.core.machine.MachineConfig
import loop.core.machine.MachineLimits
import loop.core.operator.OperatorStore
import loop.core.operator.OperatorView
import loop.mcp.OperatorHandler
import loop.mcp.OperatorMcpServer
import loop.mcp.ToolReply
import loop.store.SqliteEventStore
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/** `loop operator <subcommand>` (op-05): the operator's commands, never an agent's. */
class OperatorCommand(
    host: Host,
) : CliktCommand(name = "operator") {
    init {
        subcommands(OperatorMcpCommand(host))
    }

    override fun help(context: Context): String = "Commands for the operator, refused inside an attempt"

    override fun run() = Unit
}

/**
 * `loop operator mcp [--workflow WORKFLOW.md]` (op-05): the operator's MCP server on stdio, `loop-operator`, so an MCP
 * host such as Claude Code, Codex or Cursor sees what Loop does in the project. It serves the four read tools of
 * [OperatorMcpServer] over the read model [OperatorView]: `status`, `waits`, `issue_timeline` and `spend_today`.
 *
 * It only reads. The store is opened as a reader and put in SQLite's `query_only` mode
 * ([SqliteEventStore.queryOnly]), so SQLite itself refuses a write, and it reads no tracker, so it needs no credential.
 * The run file is read again for each call, so the live run is the one of the moment. It opens no port: remotely it runs
 * as `ssh <host> loop operator mcp`, and the operator's SSH key is the only authentication.
 *
 * It is never an agent's. It refuses to start inside an attempt (`LOOP_ATTEMPT_ID` set) with exit 5, as `loop approve`
 * does, before anything is read, and the deny list's `operator` entry denies `loop operator` to an agent by name and by
 * the launcher path. It is distinct from `loop tool mcp`, the agent's server. Stdout belongs to the protocol: every
 * line this command prints goes to stderr. Exit codes: 1 startup, 3 store, 5 inside an attempt.
 */
class OperatorMcpCommand(
    private val host: Host,
) : GuardedCommand("mcp", host) {
    private val workflowPath by option("--workflow", help = "The workflow file, default ./WORKFLOW.md").default("WORKFLOW.md")

    override fun help(context: Context): String = "Serve the operator's read only view of Loop over MCP on stdio"

    override fun body(scope: RedactorScope) {
        // Before anything is read: an agent must never reach the operator's view, whatever path reached this command.
        if (insideAttempt(host.rawEnv)) {
            fail("refused inside a Loop attempt, only an operator runs it. Nothing was read", EXIT_IN_ATTEMPT)
        }
        val project = host.openProject(workflowPath, Access.READ, scope)
        val workflow = project.workflow
        val projectId = project.projectId
        val files = RunFiles(host.loopHome, projectId)
        val store =
            project
                .store()
                .mapCatching { it.queryOnly() }
                .getOrElse { fail(it.sentence(), EXIT_STORE) }
        store.use {
            val source = StoreSource(store)
            val handler =
                object : OperatorHandler {
                    override suspend fun status() = reply { status() }

                    override suspend fun waits() = reply { waits() }

                    override suspend fun spendToday() = reply { spendToday() }

                    override suspend fun timeline(issue: String): ToolReply {
                        val typed =
                            project.ids.typed(issue).getOrElse {
                                return ToolReply(redact("${it.message}."), isError = true)
                            }
                        return reply { timeline(typed.value) }
                    }

                    /** One read of a fresh [OperatorView], its JSON as text, or its failure as a tool error. */
                    private suspend fun reply(read: suspend OperatorView.() -> Result<JsonObject>): ToolReply {
                        val view =
                            try {
                                val live = liveRun(files)
                                OperatorView(
                                    source,
                                    projectId,
                                    project.ids,
                                    live,
                                    workflow.config.budgets,
                                    machineLimits(),
                                    live?.let { files.drainRequested(it.value) } ?: false,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                return ToolReply(redact("cannot read the run file at ${files.runFile}: ${e.sentence()}."), isError = true)
                            }
                        return view.read().fold(
                            onSuccess = { ToolReply(it.toString()) },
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

    /** The run the run file names as live, null when none is. Throws when the run file cannot be read. */
    private fun liveRun(files: RunFiles): RunId? =
        when (val peek = files.peek()) {
            is RunFiles.Peek.Live -> RunId(peek.record.runId)
            is RunFiles.Peek.Unreadable -> throw IOException(peek.error.sentence(), peek.error)
            RunFiles.Peek.Nothing, is RunFiles.Peek.Gone -> null
        }

    /** The machine's limits, null without a machine config; a config that fails to read gives the defaults, as in `loop status`. */
    private fun machineLimits(): MachineLimits? {
        if (!Files.exists(MachineConfig.file(host.loopHome))) return null
        return MachineConfig.read(host.loopHome).getOrNull() ?: MachineLimits()
    }

    private fun fail(
        message: String,
        code: Int,
    ): Nothing {
        echo(redact("loop operator mcp: $message."), err = true)
        throw ProgramResult(code)
    }

    /** The reads of [OperatorView] on the store, nothing else of it. */
    private class StoreSource(
        private val store: SqliteEventStore,
    ) : OperatorStore {
        override suspend fun eventsOfKinds(
            projectId: ProjectId,
            kinds: Set<String>,
        ): Result<List<RecordedEvent>> = store.eventsOfKinds(projectId, kinds).map { events -> events.map { it.event } }

        override suspend fun eventsForIssue(
            projectId: ProjectId,
            issueId: String,
        ): Result<List<RecordedEvent>> = store.eventsForIssue(projectId, issueId).map { events -> events.map { it.event } }

        override suspend fun parked(projectId: ProjectId): Result<List<ParkedIssue>> = store.list(projectId)

        override suspend fun waits(projectId: ProjectId): Result<List<WaitingIssue>> = store.waitingIssues(projectId)

        override suspend fun attemptRowsSince(
            projectId: ProjectId,
            since: Instant,
        ): Result<List<LedgerRow>> = store.attemptRowsSince(projectId, since)

        override suspend fun machineAttemptRowsSince(since: Instant): Result<List<LedgerRow>> = store.machineAttemptRowsSince(since)
    }

    private companion object {
        const val EXIT_STORE = 3
        const val EXIT_IN_ATTEMPT = 5
    }
}
