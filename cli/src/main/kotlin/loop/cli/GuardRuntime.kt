package loop.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunnerSandbox
import loop.core.approvals.GuardModel
import loop.core.approvals.GuardModels
import loop.core.approvals.GuardQuestion
import loop.core.workflow.WorkflowFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** m5-36: the runtime of the guard model of [workflow], from `guard.model` as `risk.reviewer`'s; null with no guard. */
fun guardRuntime(workflow: WorkflowFile): RiskReviewerRuntime? = workflow.config.guard?.let { RiskReviewerRuntime.of(it.model) }

/**
 * op-03, Loop-469: the runtime of the comment reader of [workflow], from `channel.reader` as `risk.reviewer`'s, while
 * `channel.comments` is on; null when it is off, since no comment is then read.
 */
fun commentReaderRuntime(workflow: WorkflowFile): RiskReviewerRuntime? =
    workflow.config.channel
        .takeIf { it.comments }
        ?.let { RiskReviewerRuntime.of(it.reader) }

/**
 * The runtimes of the read only reviewers `loop run` may start for [workflow]: the merge risk reviewer's when it runs
 * ([riskReviewerRuns]), the guard model's (m5-36) and the comment reader's while `channel.comments` is on (Loop-469,
 * [commentReaderRuntime]), so the start checks of the agent logins cover each.
 */
fun reviewerRuntimes(workflow: WorkflowFile): Set<RiskReviewerRuntime> =
    setOfNotNull(
        riskReviewerRuntime(workflow).takeIf { riskReviewerRuns(workflow) },
        guardRuntime(workflow),
        commentReaderRuntime(workflow),
    )

/**
 * Loop-469: the startup warning of a workflow whose comment reader cannot run, `channel.comments` on and the program of
 * `channel.reader`'s runtime not found, or, for a Codex model, `runners.codex` not readable ([guardUnavailable], which
 * judges any reviewer model). No comment then approves or sends back a result, and this warning says so once, at the
 * start, rather than on each tick an approver comments. Null otherwise.
 */
fun commentReaderWarning(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
): String? {
    val channel = workflow.config.channel.takeIf { it.comments } ?: return null
    val unavailable = guardUnavailable(workflow, channel.reader, hostEnv) ?: return null
    return "channel.reader is ${channel.reader}, but ${unavailable.cause}, $READER_OUTCOME" + unavailable.fix?.let { ". $it" }.orEmpty()
}

/** What a comment reader that cannot run means for the operator (Loop-469). */
const val READER_OUTCOME: String =
    "so no comment approves or sends back a result waiting for approval, and the operator uses loop approve or loop send-back"

/**
 * The startup warning of a workflow whose guard model cannot run (m5-36): the program of its runtime cannot be found,
 * or, for a Codex model, `runners.codex` cannot be read. The guard then fails safe, every approval request and gray
 * finding goes to the operator, and this warning says so once, at the start. Null otherwise.
 */
fun guardWarning(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
): String? {
    val model = workflow.config.guard?.model ?: return null
    val unavailable = guardUnavailable(workflow, model, hostEnv) ?: return null
    val outcome = "so the guard cannot run and the operator answers every approval request and reads every gray finding"
    return "guard.model is $model, but ${unavailable.cause}, $outcome" + unavailable.fix?.let { ". $it" }.orEmpty()
}

/** Why a guard model cannot run (m5-46): the [cause], and the [fix], null when the cause says it. */
data class GuardUnavailable(
    val cause: String,
    val fix: String?,
)

/**
 * Why the guard model [model] cannot run for [workflow] on this machine, null when it can: the program of its runtime
 * cannot be found, or, for a Codex model, `runners.codex` cannot be read. [guardWarning] and `loop guard replay` say it.
 */
fun guardUnavailable(
    workflow: WorkflowFile,
    model: String,
    hostEnv: Map<String, String>,
): GuardUnavailable? {
    val runtime = RiskReviewerRuntime.of(model)
    if (runtime == RiskReviewerRuntime.Codex) {
        codexReviewerSettings(workflow).exceptionOrNull()?.let {
            return GuardUnavailable("runners.codex cannot be read (${it.message})", null)
        }
    }
    val command = reviewerCommand(runtime, workflow)
    if (resolveCommand(command, hostEnv) != null) return null
    val fix =
        when (runtime) {
            RiskReviewerRuntime.ClaudeCode -> "Install Claude Code or set runners.claude-code.command"
            RiskReviewerRuntime.Codex -> "Install Codex or set runners.codex.command"
            RiskReviewerRuntime.Gemini ->
                if (geminiReviewerOwnsCommand(workflow)) {
                    "Install the Antigravity CLI or set runners.acp.command"
                } else {
                    "Install the Antigravity CLI so agy is on PATH"
                }
        }
    return GuardUnavailable("its command $command cannot be found", fix)
}

/**
 * The read only session the guard model of [workflow] runs as (m5-36): the reviewer of its runtime ([guardRuntime]),
 * Claude Code, Codex for a Codex model or `agy` for a `gemini-` model, built as the merge risk reviewer is ([reviewerOf]):
 * with the settings of its runner section, the agent env policy, reads under [holdoutDir] refused, and with a [sandbox]
 * in its read only reviewer profile, its denials recorded through [denials]. [model] is the guard's, the workflow's by
 * default. Null with no guard, or when its program cannot be found; the core then counts the guard as one that failed,
 * `ask_human`.
 */
fun guardReviewerFor(
    workflow: WorkflowFile,
    model: String? = workflow.config.guard?.model,
    hostEnv: Map<String, String>,
    allowedEnvNames: Set<String>,
    holdoutDir: Path? = null,
    sandbox: RunnerSandbox? = null,
    denials: ReviewerDenials.Record? = null,
): RiskReviewer? {
    val runtime = model?.let { RiskReviewerRuntime.of(it) } ?: return null
    return reviewerOf(runtime, workflow, hostEnv, allowedEnvNames, holdoutDir, sandbox, denials)
}

/**
 * The guard model [model] run through [reviewer] (m5-36). Each question gets a new empty folder under [root], the
 * workflow's workspace root, outside the operator's checkout: the guard reads only its prompt, so it is given no project
 * and no workspace to read, and its session has no tool (Loop-361, [RiskReviewRequest.tools]). The folder is deleted
 * once it answered. Its answer is the reviewer's final text.
 *
 * Loop-361: the folder is made by [makeFolder] inside the `try` that deletes it, and kept as soon as it exists, so a
 * cancel that lands when `withContext` returns leaves no folder behind; a cancel is rethrown, never a failed guard.
 */
class ReviewerGuardModel(
    private val model: String,
    private val reviewer: RiskReviewer,
    private val root: Path,
    private val makeFolder: (Path) -> Path = { Files.createTempDirectory(it, FOLDER_PREFIX) },
) : GuardModel {
    override suspend fun ask(question: GuardQuestion): Result<String> {
        var folder: Path? = null
        try {
            try {
                withContext(Dispatchers.IO) {
                    Files.createDirectories(root)
                    folder = makeFolder(root)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return Result.failure(e)
            }
            val request =
                RiskReviewRequest(
                    workspace = folder ?: return Result.failure(IllegalStateException("no folder for the guard")),
                    model = model,
                    prompt = question.prompt,
                    timeoutMs = question.timeout.inWholeMilliseconds,
                    issueId = question.issueId,
                    issueIdentifier = question.identifier,
                    attemptId = question.attemptId,
                    tools = false,
                )
            return reviewer.review(request).map { it.text }
        } finally {
            // A guard that timed out or was cancelled leaves no folder behind either.
            folder?.let { withContext(NonCancellable + Dispatchers.IO) { delete(it) } }
        }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun delete(folder: Path) {
        runCatching { folder.deleteRecursively() }
    }

    companion object {
        /** The name of a guard's folder starts with it. */
        const val FOLDER_PREFIX = "guard-"
    }
}

/**
 * Loop-361: one value per workflow in effect, built by [build] when the workflow asked for is not the one asked for
 * last. `loop run` keeps one [WorkflowFile] until a reload, so the guard's runner sandbox, whose build spawns `getconf`
 * and `git`, is built once per workflow load rather than at each guard question. A value that is a failure is kept too,
 * until the next load: each guard question then fails, which Loop takes as `ask_human`, so it fails safe.
 */
class PerWorkflow<T>(
    private val build: (WorkflowFile) -> T,
) {
    private var last: Pair<WorkflowFile, T>? = null

    /** The value of [workflow], built when [workflow] is not the one asked for last. */
    @Synchronized
    fun of(workflow: WorkflowFile): T {
        last?.takeIf { it.first === workflow }?.let { return it.second }
        return build(workflow).also { last = workflow to it }
    }
}

/**
 * The guard models of `loop run` (m5-36): for a model an attempt's workflow named in `guard:`, a [ReviewerGuardModel]
 * over the reviewer [reviewerOf] gives for the current workflow ([workflow]) and that model, its runner sections being
 * the current ones, its folders under that workflow's workspace root. Null when its program cannot be found.
 */
fun guardModels(
    workflow: () -> WorkflowFile,
    reviewerOf: (WorkflowFile, String) -> RiskReviewer?,
): GuardModels =
    GuardModels { model ->
        val current = workflow()
        reviewerOf(current, model)?.let { ReviewerGuardModel(model, it, current.workspaceRoot) }
    }
