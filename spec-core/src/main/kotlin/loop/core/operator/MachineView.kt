package loop.core.operator

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.core.machine.MachineLimits
import loop.core.trackers.IssueIdDisplay
import loop.core.trackers.NamespacedId
import loop.core.trackers.TrackersConfig
import loop.core.workflow.BudgetsConfig
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * A project of the machine wide view (op-17): its [id], the run its run file names as live, null when none is, the
 * `WORKFLOW.md` that run file names, null when there is none, whether a drain was asked of the live run, and why its
 * run file could not be read, null when it could.
 */
data class MachineProject(
    val id: ProjectId,
    val liveRun: RunId?,
    val workflow: String? = null,
    val drainAsked: Boolean = false,
    val runFileError: String? = null,
)

/**
 * The operator's read model over every project of one `LOOP_HOME` (op-17), for `loop status --line --all` and `loop
 * operator mcp --all`: an operator who runs several Loop projects on one Mac sees them all from one status line and one
 * MCP server. Each project is read by its own [OperatorView] over the one machine store, so a project shows here as it
 * does alone.
 *
 * It reads no `WORKFLOW.md`, so it knows no project's budgets and no project's trackers: the day spend is held against
 * the [machine] day budget only, and ids are shown namespaced, a bare id typed being the `default` tracker's. Like
 * [OperatorView] it never writes and reads no tracker.
 */
class MachineView(
    private val store: OperatorStore,
    /** Every project of the machine, in the order they are shown. */
    val projects: List<MachineProject>,
    /** The machine's limits, null without a machine config. */
    private val machine: MachineLimits?,
    /** Why the machine config could not be read, null when it could or there is none. */
    private val machineConfigError: String? = null,
    private val redactor: Redactor = Redactor.NONE,
    private val clock: Clock = Clock.System,
) {
    /** The read model of [project] alone, with no budget of its own, its spend held against the machine's. */
    fun view(project: MachineProject): OperatorView =
        OperatorView(
            store,
            project.id,
            IDS,
            project.liveRun,
            BudgetsConfig(),
            machine,
            project.drainAsked,
            machineConfigError,
            redactor,
            clock,
            project.runFileError,
        )

    /**
     * The project [typed] names, by its full id or a prefix of it that only one project starts with, as `loop status`
     * shows a short id. Fails with a sentence naming the projects when none or several match.
     */
    fun project(typed: String): Result<MachineProject> {
        val text = typed.trim()
        projects.firstOrNull { it.id.value == text }?.let { return Result.success(it) }
        val matches = if (text.isEmpty()) emptyList() else projects.filter { it.id.value.startsWith(text) }
        return when (matches.size) {
            1 -> Result.success(matches.single())
            0 -> Result.failure(IllegalArgumentException("no active project \"$typed\" under this Loop home, ${known()}"))
            else -> Result.failure(IllegalArgumentException("\"$typed\" matches ${matches.size} projects, give more of the id"))
        }
    }

    private fun known(): String =
        if (projects.isEmpty()) "which has none" else "its active projects are ${projects.joinToString(", ") { it.id.value }}"

    /**
     * The issue [typed] names in the machine wide view, by its id or its identifier: a bare one is the `default`
     * tracker's. [OperatorView.issueTimeline] resolves it in the store.
     */
    fun issueId(typed: String): NamespacedId = NamespacedId.read(typed.trim(), TrackersConfig.DEFAULT_ID)

    /** Every project of the machine, its live run and its `WORKFLOW.md` when a run file names one. Reads no store. */
    fun projectList(): JsonObject =
        buildJsonObject {
            put(
                "projects",
                JsonArray(
                    projects.map { project ->
                        buildJsonObject {
                            put("project", project.id.value)
                            put("run", project.liveRun?.value)
                            put("workflow", project.workflow)
                            project.runFileError?.let { put("run_file_error", it) }
                        }
                    },
                ),
            )
            put("counted", COUNTED)
        }

    /** The parts of [line] (op-17): each project's [OperatorView.lineCounts] summed, against the machine's day budget. */
    suspend fun lineCounts(): Result<LineCounts> =
        runCatching {
            val counts = projects.map { view(it).lineCounts().getOrThrow() }
            val running = counts.mapNotNull { it.running }
            LineCounts(
                running = if (running.isEmpty()) null else running.sum(),
                waiting = counts.sumOf { it.waiting },
                requests = counts.sumOf { it.requests },
                usd = counts.sumOf { it.usd },
                budgetUsd = machine?.perDayUsd,
                silentTrackers = counts.flatMap { it.silentTrackers },
            )
        }

    /**
     * The machine wide line of `loop status --line --all`, as `Loop, 2 active projects: 1 running, 3 waiting for you,
     * $0.75 of $5.00 today`: the attempts every live run runs, what waits for the operator in every project, and what
     * every project spent in the last 24 hours, against the machine's `per_day_usd` when it sets one. The projects are
     * those the caller gave, the active ones as [COUNTED] says.
     */
    suspend fun line(): Result<String> = lineCounts().map { it.line("Loop, ${plural(projects.size)}") }

    /** Each project's [OperatorView.status], and how many attempts run and how many waits wait for the operator in all. */
    suspend fun status(): Result<JsonObject> =
        runCatching {
            val each = projects.map { view(it).status().getOrThrow() }
            buildJsonObject {
                put("projects", JsonArray(each))
                put("running", each.sumOf { (it["running"] as? JsonArray)?.size ?: 0 })
                put("waiting_for_you", each.sumOf { it["waiting_for_you"]?.jsonPrimitive?.int ?: 0 })
            }
        }

    /** Each project's [OperatorView.waits], under its project id. */
    suspend fun waits(): Result<JsonObject> =
        runCatching {
            buildJsonObject {
                put(
                    "projects",
                    JsonArray(
                        projects.map { project ->
                            val waits = view(project).waits().getOrThrow()
                            JsonObject(mapOf("project" to JsonPrimitive(project.id.value)) + waits)
                        },
                    ),
                )
            }
        }

    /**
     * What each project spent in the last 24 hours, its finished and running attempts, and what every project of the
     * machine spent, against the machine's day budgets, the defaults without a machine config.
     */
    suspend fun spendToday(): Result<JsonObject> =
        runCatching {
            val each = projects.map { project -> project to view(project).spendToday().getOrThrow() }
            val machineSpend =
                OperatorView(store, ProjectId(MACHINE), IDS, null, BudgetsConfig(), machine ?: MachineLimits(), clock = clock)
                    .spendToday()
                    .getOrThrow()
            buildJsonObject {
                put("since", machineSpend["since"] ?: JsonNull)
                put(
                    "projects",
                    JsonArray(
                        each.map { (project, spend) ->
                            buildJsonObject {
                                put("project", project.id.value)
                                put("spend", spend["project"] ?: JsonNull)
                                spend["run_file_error"]?.let { put("run_file_error", it) }
                            }
                        },
                    ),
                )
                put("machine", machineSpend["machine"] ?: JsonNull)
                machineConfigError?.let { put("machine_config_error", it) }
                put(
                    "counts",
                    "each project's attempts, tokens and usd count its finished attempts, live_* its running ones so far, " +
                        "total_* both; machine counts the finished attempts of every project",
                )
            }
        }

    companion object {
        /**
         * How far back an event makes a project active (op-17). The machine wide views count only the active projects,
         * each with a live run, an event in this window, or something waiting for its owner however old, so a project
         * long gone with nothing waiting, such as a removed worktree, is not counted.
         */
        val ACTIVE_WINDOW: Duration = 7.days

        /** Which projects the machine wide views count, as `projects` says it. */
        const val COUNTED =
            "the active projects: each with a live run, an event in the last 7 days, or something waiting, an open wait or a parked issue"

        /** No project has this id: the view that reads only the machine's spend reads no project's rows. */
        private const val MACHINE = "machine"

        /** Ids shown namespaced, a bare id read as the default tracker's: no `WORKFLOW.md` says otherwise. */
        private val IDS = IssueIdDisplay(TrackersConfig.DEFAULT_ID, listOf(TrackersConfig.DEFAULT_ID), namespaced = true)

        private fun plural(count: Int): String = if (count == 1) "1 active project" else "$count active projects"
    }
}
