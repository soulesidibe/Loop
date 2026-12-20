package loop.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.runBlocking
import loop.api.ProjectId
import loop.api.ResourceDeclaration
import loop.api.ResourceLockRows
import loop.api.RunId
import loop.api.SecretRedactor
import loop.core.approvals.ApprovalRequest
import loop.core.events.PrintableText
import loop.core.machine.MachineConfig
import loop.core.machine.MachineLimits
import loop.core.operator.AskedRow
import loop.core.operator.AttemptRef
import loop.core.operator.MachineView
import loop.core.operator.OperatorView
import loop.core.operator.RuntimeSnapshot
import loop.core.operator.stillAsks
import loop.core.sandbox.SandboxConfig
import loop.core.trackers.IssueIdDisplay
import loop.core.workflow.DeferredSecret
import loop.core.workflow.SandboxPreflight
import loop.store.SqliteEventStore
import loop.store.StoreError
import loop.tracker.github.BranchRules
import loop.tracker.github.GitHubClients
import loop.tracker.github.GitHubRulesets
import loop.tracker.github.JdkGitHubTransport
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * `loop status [path-to-WORKFLOW.md] [--full-ids]` (m1-14, spec 13.3 and 13.4): the runtime snapshot of the
 * project, one line for a runner hold of the live run (bl-39), then one line per running, retrying, waiting (m2-04) and
 * parked issue with its attempt. Everything comes from the store and the run file, so it works from any terminal while
 * `loop run` works in another process. With a machine config (m3-16) it also prints the machine slots in use, the cap
 * and the machine day spend. Since m3-09 a running attempt shows its running session's latest and peak occupancy, and
 * an attempt whose runner declares no occupancy gets a line saying only the prompt limit and the turn cap hold for it.
 * Since m4-02 a running session whose model has no window shows `window=none` and a line naming the model.
 * Since bl-172 a merge wait shows its place in the delivery queue, `queue=1` for the head, and since bl-175 one line says
 * when the live run keeps the delivery queue paused after a CI timeout. Since m4-50 one line per resource of the
 * workflow, and per resource an issue of the project holds or waits for, names its holder and its queue. Since m5-30 one
 * line per pending mid run approval request, with its id and the commands that answer it. Since m5-28 one line per pull
 * request repository says whether a ruleset protects its base on GitHub, and warns when it does not or cannot be read.
 * Since m5-20 one line names the sandbox kind the workers run under, with a warning for `none` and for no `sandbox:`
 * block. Since r1-04 `--live-runs` reads no workflow and only checks every project under `LOOP_HOME` for a live run.
 * Since op-06 `--line` prints only the one line of the operator's read model for the Claude Code status line.
 * Since Loop-535 one `asked` line per issue an attempt moved to `needs_info`, a question that waits on the owner's answer
 * on the issue, as long as the store records nothing after the move and the tracker still shows it in `needs_info`.
 */
class StatusCommand(
    private val host: Host,
) : GuardedCommand("status", host) {
    private val workflowPath by argument(
        name = "path-to-WORKFLOW.md",
        help = "The workflow file, default ./WORKFLOW.md",
    ).optional()
    private val fullIds by option("--full-ids", help = "Print ids in full").flag()
    private val liveRuns by option(
        "--live-runs",
        help = "Only check every project under LOOP_HOME for a live run: exit 2 when one is live, 0 when none is",
    ).flag()
    private val line by option(
        "--line",
        help = "Print one short line, for a status line: running, waiting for you and spend today, reading the store only",
    ).flag()
    private val all by option(
        "--all",
        help =
            "With --line, one line over every active project under LOOP_HOME, each with a live run, an event in the last 7 days " +
                "or something waiting, reading no workflow",
    ).flag()

    override fun help(context: Context): String = "Print what the project's run is doing: running, retrying, waiting and parked issues"

    override fun body(scope: RedactorScope) {
        if (line) return if (all) machineLine() else statusLine(scope)
        if (all) throw UsageError("--all is only taken with --line")
        if (liveRuns) return liveRunsCheck()
        // m1-26: only the messages go through the project's redactor; the store is read only and keeps Redactor.NONE.
        val project = host.openProject(workflowPath ?: DEFAULT_WORKFLOW, Access.READ, scope)
        val workflow = project.workflow
        val projectId = project.projectId
        val files = RunFiles(host.loopHome, projectId)
        val peek =
            try {
                files.peek()
            } catch (e: IOException) {
                RunFiles.Peek.Unreadable(e)
            }
        val live =
            when (peek) {
                is RunFiles.Peek.Live -> peek.record
                is RunFiles.Peek.Unreadable -> fail("cannot read the run file at ${files.runFile}: ${peek.error.sentence()}", EXIT_STORE)
                RunFiles.Peek.Nothing, is RunFiles.Peek.Gone -> null
            }
        val storeFile = project.storeFile
        // op-17: a reader creates no Loop home and no store, so before any run there is nothing to read.
        // A store with no schema and no live run is one no run created yet.
        val store =
            project.readOnlyStore().getOrElse {
                if (it.cause is StoreError.NotCreated) return noRunsYet(project, live?.runId)
                fail(it.sentence(), EXIT_STORE)
            }
        var machine = emptyList<String>()
        var resources = emptyList<String>()
        var approvals = emptyList<String>()
        val stored =
            store.use {
                runBlocking {
                    machine = machineLines(store, storeFile.toString())
                    val locks =
                        store.resourceLockRows().getOrElse {
                            fail(
                                "cannot read the store at $storeFile: ${it.sentence()}",
                                EXIT_STORE,
                            )
                        }
                    resources = resourceLines(workflow.config.resources, locks, projectId, project.ids)
                    // op-17: the snapshot and the pending requests are the operator's read model's, as `loop operator mcp` reads them.
                    // m4-10: `loop drain` names the live run in its marker until the run notices it.
                    val drainAsked = live?.let { files.drainRequested(it.runId) } ?: false
                    val view =
                        OperatorView(
                            StoreReads(store),
                            projectId,
                            project.ids,
                            live?.let { RunId(it.runId) },
                            workflow.config.budgets,
                            null,
                            drainAsked,
                        )
                    val read = view.statusRead().getOrElse { fail("cannot read the store at $storeFile: ${it.sentence()}", EXIT_STORE) }
                    approvals = approvalLines(read.requests, project.ids, Clock.System.now())
                    read.snapshot
                }
            }
        echo("Project ${projectId.value}   ${workflow.path}")
        val draining = if (stored.drain != null) "  draining" else ""
        echo(live?.let { "Run ${id(it.runId)}  pid ${it.pid}$draining" } ?: "No run in progress.")
        echo(sandboxLine(workflow.config.sandbox))
        machine.forEach { echo(redact(it)) }
        resources.forEach { echo(redact(it)) }
        approvals.forEach { echo(redact(it)) }
        // Loop-201: the lines above are printed before the rules are read, a read that may wait on GitHub or the Keychain.
        rulesetLines(project).forEach { echo(redact(it)) }
        // Loop-535: the asked issues as the tracker reads them now, the rows of those that left needs_info dropped.
        val asked = askedOnTracker(project, stored.asked)
        asked.warning?.let { echo(redact(it)) }
        val snapshot = stored.copy(asked = asked.rows)
        echo("")
        // bl-39: one line while the runner hold of the live run stops every dispatch.
        snapshot.hold?.let { hold ->
            val details = details("hold" to hold.hold, "next_probe" to hold.probeAt?.let(::clock), "reason" to hold.reason)
            echo("${HELD.padEnd(STATE_WIDTH)}runner unavailable  $details".trimEnd())
        }
        // bl-175: one line while the live run keeps the delivery queue paused after a CI timeout.
        snapshot.queuePause?.let { pause ->
            val details = details("issue" to pause.issue, "reason" to pause.reason, "since" to seconds(pause.since))
            echo("${PAUSED.padEnd(STATE_WIDTH)}delivery queue  $details  resume with loop approve, loop send-back or a restart".trimEnd())
        }
        // m4-10: one line while the live run drains, with what still runs.
        snapshot.drain?.let { drain ->
            val details = details("since" to drain.since?.let(::seconds), "still" to drain.still.joinToString(",").ifEmpty { null })
            val next =
                when {
                    drain.since == null -> "begins at the next poll"
                    drain.still.isEmpty() -> "stops at the next poll"
                    else -> "stops once these end"
                }
            val line = listOf("run", details, "$next, loop stop stops it at once").filter { it.isNotEmpty() }.joinToString("  ")
            echo("${DRAINING.padEnd(STATE_WIDTH)}$line")
        }
        val rows = rows(snapshot, project.ids, asked.urls)
        if (rows.isEmpty()) {
            if (snapshot.hold == null && snapshot.queuePause == null && snapshot.drain == null) {
                echo("Nothing running, retrying, waiting or parked.")
            }
            return
        }
        val identifierWidth = rows.maxOf { it.identifier.length }
        val attemptWidth = rows.maxOf { it.attempt.length }
        rows.forEach { row ->
            echo(
                "${row.state.padEnd(STATE_WIDTH)}${row.identifier.padEnd(identifierWidth)}  " +
                    "${row.attempt.padEnd(attemptWidth)}  ${row.details}".trimEnd(),
            )
            row.notes.forEach { echo(" ".repeat(STATE_WIDTH) + it) }
        }
    }

    /** The asked rows the tracker still shows asking, the issue URL of each it gives, and a warning when it was not read. */
    private class Asked(
        val rows: List<AskedRow>,
        val urls: Map<String, String> = emptyMap(),
        val warning: String? = null,
    )

    /**
     * Loop-535: [rows], the asked issues of the store, read by id from their trackers: a row whose issue left needs_info
     * there, gone, closed, sent back or moved by hand, is dropped ([stillAsks]). The rows of a tracker that cannot be read
     * stay as the store has them, with a warning.
     */
    private fun askedOnTracker(
        project: OpenedProject,
        rows: List<AskedRow>,
    ): Asked {
        if (rows.isEmpty()) return Asked(rows)
        val ids = rows.mapNotNull { it.issueId }.distinct()
        val read =
            try {
                runBlocking { project.trackerPoll().readByIds(ids) }
            } catch (e: StartupFailure) {
                return Asked(rows, warning = unreadTracker(e))
            }
        val issues = read.issues.associateBy { it.id }
        val trackers = project.workflow.trackers
        val kept =
            rows.filter { row ->
                val id = row.issueId ?: return@filter true
                !read.answered(id) || stillAsks(issues[id], trackers.entryOf(id))
            }
        val urls = kept.mapNotNull { row -> row.issueId?.let { id -> issues[id]?.nativeRef?.get(ISSUE_URL)?.let { id to it } } }.toMap()
        val failure = read.failures.values.firstOrNull()
        return Asked(kept, urls, failure?.let(::unreadTracker))
    }

    /** The warning of asked rows shown as the store has them, the tracker unread for [error]. */
    private fun unreadTracker(error: Throwable): String =
        "${ASKED.padEnd(STATE_WIDTH)}warning: the tracker could not be read, the asked issues are as the store recorded them: " +
            PrintableText.oneLine(error.sentence())

    /**
     * `loop status` before any run (op-17): the project, its sandbox and its rules, then one line saying no run recorded
     * anything yet. Nothing is created: no Loop home and no store.
     */
    private fun noRunsYet(
        project: OpenedProject,
        liveRun: String?,
    ) {
        echo("Project ${project.projectId.value}   ${project.workflow.path}")
        echo(liveRun?.let { "Run ${id(it)}" } ?: "No run in progress.")
        echo(sandboxLine(project.workflow.config.sandbox))
        rulesetLines(project).forEach { echo(redact(it)) }
        echo("")
        echo(redact("No runs yet, there is no store at ${project.storeFile}."))
    }

    /**
     * `loop status --line` (op-06): the one line of [OperatorView.line] for the Claude Code status line, as `Loop: 1
     * running, 2 waiting for you, $0.25 of $2.00 today`. It reads the store read only, like `loop operator mcp`: a
     * missing store is not created and the line is the empty one, `Loop: no run, 0 waiting for you, $0.00 today` (op-17),
     * and a store of an older schema fails with exit 3. It reads no tracker and no machine
     * config, and, like `loop status`, has no attempt guard. Since op-15, while a run is live and its status snapshot
     * is of that run and fresh ([StatusSnapshots.fresh]), the line is the snapshot's and the store is not opened.
     */
    private fun statusLine(scope: RedactorScope) {
        if (liveRuns || fullIds) throw UsageError("--line takes no --live-runs and no --full-ids")
        val project = host.openProject(workflowPath ?: DEFAULT_WORKFLOW, Access.READ, scope)
        val files = RunFiles(host.loopHome, project.projectId)
        val live =
            when (val peek = runCatchingIo { files.peek() }) {
                is RunFiles.Peek.Live -> RunId(peek.record.runId)
                is RunFiles.Peek.Unreadable -> fail("cannot read the run file at ${files.runFile}: ${peek.error.sentence()}", EXIT_STORE)
                RunFiles.Peek.Nothing, is RunFiles.Peek.Gone -> null
            }
        // op-15: the live run's fresh snapshot gives the line without opening the store.
        live?.let { StatusSnapshots.fresh(files.statusFile, it.value, Clock.System.now()) }?.let { line ->
            echo(redact(line))
            return
        }
        // op-17: before any run there is no store, and the line is the empty one, as the MCP server answers.
        val store =
            project.readOnlyStore().getOrElse {
                if (it.cause !is StoreError.NotCreated) fail(it.sentence(), EXIT_STORE)
                null
            }
        val read =
            (store ?: AutoCloseable {}).use {
                val reads = store?.let(::StoreReads) ?: NoStoreReads
                val view = OperatorView(reads, project.projectId, project.ids, live, project.workflow.config.budgets, null)
                runBlocking { view.line() }
            }
        echo(redact(read.getOrElse { fail("cannot read the store at ${project.storeFile}: ${it.sentence()}", EXIT_STORE) }))
    }

    /**
     * `loop status --line --all` (op-17): one line over every project under `LOOP_HOME`, [MachineView.line], as `Loop, 2
     * active projects: 1 running, 2 waiting for you, $0.25 of $2.00 today`, the spend held against the machine's day
     * budget. A project counts when it has a live run, an event in the last 7 days, or something waiting
     * ([MachineView.COUNTED]). It reads no `WORKFLOW.md` and opens the store read only: a missing store is not created
     * and only live runs count, as `--line` and `loop operator mcp --all` do.
     */
    private fun machineLine() {
        if (liveRuns || fullIds || workflowPath != null) {
            throw UsageError("--line --all takes no workflow, no --live-runs and no --full-ids, it reads every project under LOOP_HOME")
        }
        val redactor = SecretRedactor().also { it.learn(keychainSecrets(host.keychain)) }
        // op-17: before any run there is no store, and the line counts the live runs only, as the MCP server does.
        val store =
            machineReadOnlyStore(host.loopHome).getOrElse {
                if (it.cause !is StoreError.NotCreated) fail(redactor.redact(it.sentence()), EXIT_STORE)
                null
            }
        val read =
            (store ?: AutoCloseable {}).use {
                runBlocking {
                    val (limits, error) = readMachineLimits(host.loopHome)
                    machineProjects(host.loopHome, store).mapCatching { projects ->
                        MachineView(store?.let(::StoreReads) ?: NoStoreReads, projects, limits, error, redactor).line().getOrThrow()
                    }
                }
            }
        val file = host.loopHome.resolve(SqliteEventStore.FILE_NAME)
        echo(redactor.redact(read.getOrElse { fail(redactor.redact("cannot read the store at $file: ${it.sentence()}"), EXIT_STORE) }))
    }

    private fun runCatchingIo(peek: () -> RunFiles.Peek): RunFiles.Peek =
        try {
            peek()
        } catch (e: IOException) {
            RunFiles.Peek.Unreadable(e)
        }

    /**
     * `loop status --live-runs` (r1-04): the read only check `install.sh` runs before it switches `$LOOP_HOME/current`.
     * It reads no workflow and probes the run file lock of every project under `LOOP_HOME`, leaving a stale run file in
     * place. Each live run, or run file it cannot read, gets a line on stderr and the exit is [EXIT_LIVE_RUN]; with none,
     * one line on stdout and exit 0.
     */
    private fun liveRunsCheck() {
        if (workflowPath != null || fullIds) {
            throw UsageError("--live-runs takes no workflow and no --full-ids, it checks every project under LOOP_HOME")
        }
        val blocking =
            when (val scan = scanLiveRuns(host.loopHome, removeStale = false)) {
                is LiveRunScan.FolderUnreadable -> fail(scan.message(""), EXIT_LIVE_RUN)
                is LiveRunScan.Done -> scan.blocking
            }
        if (blocking.isEmpty()) {
            echo("No live run under ${host.loopHome}.")
            return
        }
        blocking.forEach { echo(redact("loop status: ${it.message("")}"), err = true) }
        throw ProgramResult(EXIT_LIVE_RUN)
    }

    /**
     * The machine lines (m3-16), empty without `<LOOP_HOME>/config.yaml`: the live slots of every project against the
     * cap, then what the finished attempts of every project spent in the last 24 hours against the day budgets. The
     * live spend of running attempts is in no store row yet, so it is not counted here.
     */
    private suspend fun machineLines(
        store: SqliteEventStore,
        storeFile: String,
    ): List<String> {
        if (!Files.exists(MachineConfig.file(host.loopHome))) return emptyList()
        val read = MachineConfig.read(host.loopHome)
        val limits = read.getOrNull() ?: MachineLimits()
        val slots =
            store
                .machineSlots()
                .getOrElse { fail("cannot read the store at $storeFile: ${it.sentence()}", EXIT_STORE) }
                .count { slotLive(host.loopHome, it) }
        val rows =
            store
                .machineAttemptRowsSince(Clock.System.now() - DAY)
                .getOrElse { fail("cannot read the store at $storeFile: ${it.sentence()}", EXIT_STORE) }
        val tokens = rows.sumOf { it.attempt.tokens?.total ?: 0L }
        val usd = rows.sumOf { it.attempt.costUsd ?: 0.0 }
        val cap = limits.maxConcurrentAgents
        return listOfNotNull(
            read.exceptionOrNull()?.let { "Machine config fails, no dispatch until it is fixed: ${it.message}" },
            if (cap == null) "Machine slots $slots in use, no cap" else "Machine slots $slots of $cap in use",
            "Machine day spend $tokens tokens${of(limits.perDayTokens?.toString())}, " +
                "${dollars(usd)} usd${of(limits.perDayUsd?.let(::dollars))}",
        )
    }

    /**
     * The sandbox line (m5-20, story 155): the `sandbox.kind` the workers run under, with a warning for `none`, which
     * runs them unsandboxed, and for a workflow with no `sandbox:` block, which `loop run` refuses.
     */
    private fun sandboxLine(sandbox: SandboxConfig?): String =
        when {
            sandbox == null ->
                "Sandbox kind=unset  warning: loop run refuses a workflow with no sandbox: block, " +
                    "add sandbox: { kind: ${SandboxPreflight.SEATBELT} } or sandbox: { kind: ${SandboxConfig.NONE} }"
            sandbox.none -> "Sandbox kind=${SandboxConfig.NONE}  warning: the workers run unsandboxed, with all of your access"
            else -> "Sandbox kind=${sandbox.kind}"
        }

    /**
     * The resource lines (m4-50): each resource of [declared], in the order written, then each other resource whose
     * lock or queue holds an issue of [projectId], with its holder, its attempt, since when it holds the lock, and its
     * queue, oldest first. Locks are shared by the machine, so a holder or a request of another project shows with
     * that project's id before its issue. Since m4-26 a dirty resource shows `dirty` with the check that failed, when,
     * and the first line of the difference it found.
     */
    private fun resourceLines(
        declared: List<ResourceDeclaration>,
        rows: ResourceLockRows,
        projectId: ProjectId,
        ids: IssueIdDisplay,
    ): List<String> {
        val ours =
            (
                rows.locks.filter { it.projectId == projectId }.map { it.kind to it.resourceId } +
                    rows.queue.filter { it.projectId == projectId }.map { it.kind to it.resourceId }
            )
        val keys = (declared.map { it.kind to it.id } + ours).distinct()

        fun issue(
            project: ProjectId,
            issueId: String,
            identifier: String,
        ): String = if (project == projectId) ids.name(issueId, identifier) else "${id(project.value)}/$identifier"
        return keys.map { (kind, resourceId) ->
            val lock = rows.locks.firstOrNull { it.kind == kind && it.resourceId == resourceId }
            val queue =
                rows.queue
                    .filter { it.kind == kind && it.resourceId == resourceId }
                    .joinToString(",") { issue(it.projectId, it.issueId, it.issueIdentifier) }
            val dirty = rows.dirty.firstOrNull { it.kind == kind && it.resourceId == resourceId }
            val state =
                when {
                    lock != null ->
                        details(
                            "held_by" to issue(lock.projectId, lock.issueId, lock.issueIdentifier),
                            "attempt" to id(lock.attemptId.value),
                            "since" to seconds(lock.grantedAt),
                            "queue" to queue.ifEmpty { null },
                        )
                    // m4-26: a dirty resource is lent to nobody until a check of it passes again.
                    dirty != null ->
                        "dirty " +
                            details(
                                "check" to dirty.check,
                                "since" to seconds(dirty.markedAt),
                                "difference" to
                                    dirty.difference
                                        .lineSequence()
                                        .first()
                                        .take(DIFFERENCE_SHOWN),
                                "queue" to queue.ifEmpty { null },
                            )
                    // m4-26: free with a queue, the requests wait for a machine limit.
                    else -> listOf("free", details("queue" to queue.ifEmpty { null })).filter { it.isNotEmpty() }.joinToString(" ")
                }
            "Resource $kind $resourceId  $state"
        }
    }

    /**
     * The approval lines (m5-30): each pending mid run approval request, oldest first, with its id, its issue, its
     * attempt, what it asks for, the two commands that answer it, then why. What the agent supplied, the action and the
     * reason, is shown as one printable line ([PrintableText]), whatever the store holds, so it cannot forge a line or
     * rewrite what the human approves. Since Loop-179 the reason comes last, after the commands, cut to [REASON_SHOWN]
     * characters: a reason that wraps onto the next rows of the terminal comes after the real commands and is short.
     * Since m5-31 a request whose deadline passed by [now] with no answer stays listed, `denied` with no answer in its
     * minutes, until an operator answers it late, which only clears the line. Since m5-43 a request a guard judges and
     * has not decided yet says `guard checking`, and once the guard sent it on, its answer and reason come last, one
     * printable line cut to [REASON_SHOWN] characters; `loop status` redacts every line it prints. Since m5-42 the guard's
     * advice of a request it could not settle, `the guard advises deny: <reason>`, ends the line in place of that answer.
     */
    private fun approvalLines(
        pending: List<ApprovalRequest>,
        ids: IssueIdDisplay,
        now: Instant,
    ): List<String> =
        pending.map { request ->
            val issue = ids.name(request.issueId, request.identifier)
            val timedOut = request.timedOut(now)
            val details =
                details(
                    "issue" to issue,
                    "attempt" to id(request.attemptId.value),
                    request.kind.wire to PrintableText.oneLine(request.shownAction),
                    "since" to seconds(request.at),
                    "denied" to if (timedOut) seconds(request.deadline) else null,
                )
            val reason = details("reason" to shown(request.reason))
            // m5-42: the guard's advice of a deny Loop did not take. m5-43: else what the guard said once it sent the request
            // on, after the agent's reason, since it read the agent's words.
            val ruling = request.guardDecision
            val advice = request.advice
            val guard =
                when {
                    advice != null -> "  ${shown(advice)}"
                    ruling != null -> {
                        val said = if (ruling.answer == null || ruling.answer == ruling.decision) "" else "${ruling.answer}, so "
                        "  " + details("guard" to shown("${ruling.model} answered $said${ruling.decision}: ${ruling.reason}"))
                    }
                    else -> ""
                }
            val commands = "loop approve $issue --request ${request.id} or loop deny $issue --request ${request.id}"
            when {
                timedOut ->
                    "Approval request ${request.id}  $details  no answer in ${request.timeoutMinutes} minutes, so it stays " +
                        "denied; clear it with $commands  $reason$guard"
                request.guardChecking -> "Approval request ${request.id}  $details  guard checking, or answer now with $commands  $reason"
                else -> "Approval request ${request.id}  $details  answer with $commands  $reason$guard"
            }
        }

    /** [text] as one printable line cut to [REASON_SHOWN] characters, marked with `...` when it was. */
    private fun shown(text: String): String {
        val line = PrintableText.oneLine(text)
        val cut = PrintableText.cut(line, REASON_SHOWN)
        return if (cut.length < line.length) cut.trimEnd() + "..." else line
    }

    /**
     * The ruleset line (m5-28, story 158), none without `delivery.pull_request`: the pull request repository, its base,
     * and what the rules that apply to the base on GitHub require and refuse, read with the worker token, with a warning
     * when a pull request is not required or a direct push, a force push or a deletion is not refused. Rules that cannot
     * be read, a token that may not read them or no token at all, give `protection=unknown` and a warning saying why.
     * Since Loop-553 a private repository on a plan with no rulesets gives `protection=not available on this plan`, with
     * no warning, since the owner cannot change it in Loop. The command succeeds either way, whatever the read throws (Loop-201).
     */
    private fun rulesetLines(project: OpenedProject): List<String> {
        val (repository, base) = pullRequestBase(project.workflow) ?: return emptyList()
        val rules =
            try {
                rulesReader(project).fold(
                    onSuccess = { reader -> runBlocking { reader.read(base) } },
                    onFailure = { BranchRules.Unreadable(it.sentence()) },
                )
            } catch (e: Exception) {
                // Loop-201: named by its class alone, since a message of the request could quote the token.
                BranchRules.Unreadable("the read failed, ${e.javaClass.simpleName}")
            }
        val state =
            when (rules) {
                is BranchRules.Read ->
                    details(
                        "pull_request" to if (rules.pullRequestRequired) "required" else "not_required",
                        "direct_push" to refused(rules.directPushRefused),
                        "force_push" to refused(rules.forcePushRefused),
                        "deletion" to refused(rules.deletionRefused),
                    ) + if (rules.protected) "" else "  warning: the base is not protected on GitHub"
                BranchRules.NotOnPlan -> "protection=not available on this plan"
                is BranchRules.Unreadable ->
                    "protection=unknown  warning: the rules could not be read, ${PrintableText.oneLine(rules.reason)}"
            }
        return listOf("Ruleset ${repository ?: PULL_REQUEST_KEY} $base  $state")
    }

    /**
     * The reader of the base's rules with the worker token, or a failure saying why there is none. A read only load
     * defers its secrets (bl-70), so when the token was not read the workflow is loaded again requiring them, which
     * reads a `$NAME` from the environment and a `keychain:<service>` from the Keychain like `loop run` (m5-13). The
     * redactor learns every value that load read, whether it passed or failed. Since Loop-201 the first load is used
     * only when it deferred neither the pull request token nor a secret of the tracker: with either deferred, its
     * settings would stand the tracker's token or GitHub's address in for what `loop run` reads. The read waits at most
     * [RULES_TIMEOUT] for GitHub.
     */
    private fun rulesReader(project: OpenedProject): Result<GitHubRulesets> {
        val workflow = project.workflow
        val clients = GitHubClients(JdkGitHubTransport(RULES_TIMEOUT))
        if (workflow.deferredSecrets.none { shapesDelivery(it) }) {
            pullRequestRulesets(workflow, host.rawEnv, clients)?.let { return Result.success(it) }
        }
        if (workflow.deferredSecrets.isEmpty()) return Result.failure(IllegalStateException(NO_READER))
        val loaded =
            try {
                // The line never fails the command, so a load that throws is a reason like one that fails.
                runCatching { host.workflowLoader().load(workflow.path) }.getOrElse { Result.failure(it) }
            } finally {
                project.redactor.learn(keychainSecrets(host.keychain))
            }
        return loaded.mapCatching { full ->
            project.redactor.learn(secretValues(full, host.rawEnv))
            pullRequestRulesets(full, host.rawEnv, clients) ?: throw IllegalStateException(NO_READER)
        }
    }

    /**
     * Loop-201: whether [secret] is one the pull request delivery is built from, its own token or a setting of the
     * tracker, whose token, repository and address the delivery defaults to.
     */
    private fun shapesDelivery(secret: DeferredSecret): Boolean =
        secret.keyPath == "$PULL_REQUEST_KEY.token" || secret.keyPath.startsWith(TRACKER_PROVIDER)

    private fun refused(refused: Boolean): String = if (refused) "refused" else "allowed"

    private fun of(limit: String?): String = limit?.let { " of $it" } ?: ""

    private fun dollars(value: Double): String = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

    /**
     * One printed line: the runtime state, the issue, its attempt (`attempt <n>  <id>`) and `key=value` details, then
     * the [notes] printed under it, indented to the issue column.
     */
    private data class Line(
        val state: String,
        val identifier: String,
        val attempt: String,
        val details: String,
        val notes: List<String> = emptyList(),
    )

    /**
     * The lines of [snapshot], each issue shown by [ids] (m4-47): bare with no `trackers:`, namespaced with it. An asked
     * line names the issue URL of [urls] when its tracker gave one (Loop-535).
     */
    private fun rows(
        snapshot: RuntimeSnapshot,
        ids: IssueIdDisplay,
        urls: Map<String, String> = emptyMap(),
    ): List<Line> =
        snapshot.running.map { row ->
            val occupancy = row.occupancy
            Line(
                RUNNING,
                ids.name(row.issueId, row.identifier),
                attempt(row.attempt),
                details(
                    "started" to clock(row.startedAt.toString()),
                    "turns" to row.turns.toString(),
                    "tokens" to row.tokens,
                    // m3-09: the running session's occupancy, its fractions only when the window is known.
                    "latest_tokens" to occupancy?.latest?.toString(),
                    "peak_tokens" to occupancy?.peak?.toString(),
                    // m4-02: a session whose model has no window says so, never a blank fraction.
                    "window" to (occupancy?.window?.toString() ?: NO_WINDOW.takeIf { occupancy?.noWindow == true }),
                    "fraction" to occupancy?.fraction,
                    "peak_fraction" to occupancy?.peakFraction,
                ),
                // m3-09: the weaker guarantee of a runner that declares no occupancy (plan 8.3).
                notes =
                    listOfNotNull(
                        NO_OCCUPANCY.takeIf { row.declaresOccupancy == false },
                        occupancy?.takeIf { it.noWindow }?.let { noWindow(it.model) },
                    ),
            )
        } +
            snapshot.retrying.map { row ->
                Line(
                    RETRYING,
                    ids.name(row.issueId, row.identifier),
                    attempt(row.attempt),
                    details("kind" to row.kind, "retry" to row.retry, "due" to row.dueAt?.let(::clock), "error" to row.error),
                )
            } +
            snapshot.waiting.map { row ->
                Line(
                    WAITING,
                    ids.name(row.issueId, row.identifier),
                    attempt(row.attempt),
                    details("reason" to row.reason, "since" to seconds(row.since), "queue" to row.queue?.toString()),
                )
            } +
            snapshot.parked.map { row ->
                Line(
                    PARKED,
                    ids.name(row.issueId, row.identifier),
                    attempt(row.attempt),
                    details("reason" to row.reason, "state" to row.state, "since" to seconds(row.parkedAt)),
                )
            } +
            // Loop-221: an issue the live run does not dispatch for its base, such as a missing release branch.
            snapshot.skipped.map { row ->
                Line(
                    SKIPPED,
                    ids.name(row.issueId, row.identifier),
                    attempt(null),
                    details(
                        "reason" to row.reason,
                        "since" to seconds(row.since),
                    ),
                )
            } +
            // Loop-535: an issue whose agent asked a question by moving it to needs_info waits on the owner's answer.
            snapshot.asked.map { row ->
                val at = row.issueId?.let(urls::get)?.let { "at $it" } ?: "on the issue"
                Line(
                    ASKED,
                    ids.name(row.issueId, row.identifier),
                    attempt(row.attempt),
                    details("state" to "needs_info", "since" to seconds(row.since)),
                    notes = listOf("the agent asked a question $at, $AFTER_ANSWER"),
                )
            }

    private fun attempt(ref: AttemptRef?): String = ref?.let { "attempt ${it.number}  ${id(it.id.value)}" } ?: "no attempt"

    private fun details(vararg pairs: Pair<String, String?>): String =
        pairs.mapNotNull { (key, value) -> value?.let { "$key=${quoteValue(it)}" } }.joinToString(" ")

    /** The `HH:MM:SS` part of a stored timestamp, or the text as is when it is too short. */
    private fun clock(ts: String): String = if (ts.length >= SECONDS_PREFIX) ts.substring(TIME_START, SECONDS_PREFIX) else ts

    /** [instant] to the second, `2026-11-11T09:30:00Z`. */
    private fun seconds(instant: Instant): String = instant.toString().take(SECONDS_PREFIX) + "Z"

    private fun id(value: String): String = if (fullIds) value else value.take(SHORT_ID)

    private fun fail(
        message: String,
        code: Int,
    ): Nothing {
        echo(redact("loop status: $message."), err = true)
        throw ProgramResult(code)
    }

    private companion object {
        const val DEFAULT_WORKFLOW = "WORKFLOW.md"

        /** The most of a dirty mark's difference a resource line shows (m4-26). */
        const val DIFFERENCE_SHOWN = 120

        const val RUNNING = "running"
        const val RETRYING = "retrying"
        const val WAITING = "waiting"
        const val PARKED = "parked"
        const val HELD = "held"
        const val SKIPPED = "skipped"
        const val PAUSED = "paused"
        const val DRAINING = "draining"
        const val NO_OCCUPANCY =
            "the runner reports no context occupancy, so only the prompt limit and the turn cap (agent.max_turns) hold for this attempt"
        const val NO_WINDOW = "none"

        /** m5-28: the line's name for a pull request repository it cannot name. */
        const val PULL_REQUEST_KEY = "kinds.code.delivery.pull_request"

        /** m5-28: the reason of a delivery whose repository, token or push address does not resolve. */
        const val NO_READER = "no repository, token or push address resolves for $PULL_REQUEST_KEY"

        /** Loop-201: the prefix of the primary tracker's settings, whose deferred secret drops them all. */
        const val TRACKER_PROVIDER = "tracker.provider."

        /** Loop-201: the longest the ruleset line waits for GitHub, shorter than the 30 seconds of `loop run`. */
        val RULES_TIMEOUT = 10.seconds

        /** m4-02: the note of a running session whose [model] has no window, null for a runner that named none. */
        fun noWindow(model: String?): String =
            (model?.let { "no window for $it in context.windows" } ?: "the runner named no model") +
                ", so the soft and hard limits do not hold for this session"

        const val STATE_WIDTH = 10
        const val SHORT_ID = 8

        /** The characters of an approval request's reason `loop status` shows (Loop-179). */
        const val REASON_SHOWN = 200
        const val TIME_START = 11
        const val SECONDS_PREFIX = 19
        const val EXIT_STORE = 3
        val DAY = 24.hours
    }
}
