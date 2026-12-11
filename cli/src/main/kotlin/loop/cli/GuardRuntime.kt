package loop.cli

import kotlinx.coroutines.Dispatchers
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
import kotlin.io.path.deleteRecursively
import kotlin.io.path.ExperimentalPathApi

/** m5-36: the runtime of the guard model of [workflow], from `guard.model` as `risk.reviewer`'s; null with no guard. */
fun guardRuntime(workflow: WorkflowFile): RiskReviewerRuntime? = workflow.config.guard?.let { RiskReviewerRuntime.of(it.model) }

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
 * and no workspace to read. The folder is deleted once it answered. Its answer is the reviewer's final text.
 */
class ReviewerGuardModel(
    private val model: String,
    private val reviewer: RiskReviewer,
    private val root: Path,
) : GuardModel {
    override suspend fun ask(question: GuardQuestion): Result<String> {
        val folder =
            try {
                withContext(Dispatchers.IO) {
                    Files.createDirectories(root)
                    Files.createTempDirectory(root, FOLDER_PREFIX)
                }
            } catch (e: Exception) {
                return Result.failure(e)
            }
        try {
            val request =
                RiskReviewRequest(
                    workspace = folder,
                    model = model,
                    prompt = question.prompt,
                    timeoutMs = question.timeout.inWholeMilliseconds,
                    issueId = question.issueId,
                    issueIdentifier = question.identifier,
                    attemptId = question.attemptId,
                )
            return reviewer.review(request).map { it.text }
        } finally {
            withContext(Dispatchers.IO) { delete(folder) }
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
