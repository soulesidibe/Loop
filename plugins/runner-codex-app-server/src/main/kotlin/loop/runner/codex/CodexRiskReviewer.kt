package loop.runner.codex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.LedgerTokens
import loop.api.ProjectId
import loop.api.RiskReview
import loop.api.RiskReviewError
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.RunnerEvent.Output.Stream
import loop.api.RunnerSandbox
import loop.runner.codex.protocol.CodexJson
import kotlin.time.Duration.Companion.milliseconds

/**
 * The merge risk reviewer of Codex (bl-214), the twin of the Claude Code one: one turn of the Codex app server in the
 * issue workspace, run by [CodexAppServerRunner] with [settings], so the startup, the version check, strict MCP, the
 * exec policy rules check and the env policy (of [hostEnv] the basic names, [allowedEnvNames] and the runtime's, m5-11) are the runner's. Each review asks for
 * the model of the request and runs [CodexAppServerSettings.readOnly]: the thread is on the `read-only` sandbox, every
 * command and file change approval is declined, and the holdout folder of [settings] is refused by the runner's rules.
 * Codex still runs the commands it holds as known safe (`cat`, `rg`, and with no sandbox `git diff` or `git show`)
 * without asking, which is all a reviewer reads with; such a read of the holdout folder is not refused, the gap the Codex runner has (m3-20).
 * No Loop tool is declared, since the review's attempt env is empty. A request with no [RiskReviewRequest.tools], the
 * guard model's (Loop-361), runs [CodexAppServerSettings.noTools]: its thread has no shell, image or web search tool.
 *
 * The answer is the text of the turn's last completed agent message, its `final_answer` phase preferred, with the
 * session's tokens from `thread/tokenUsage/updated` and no cost, which Codex does not report. A turn past
 * [RiskReviewRequest.timeoutMs] is stopped, with its app server, and is a [RiskReviewError.Timeout]; a turn that fails,
 * asks for input, cannot start or ends with no agent message is a [RiskReviewError.Crashed].
 *
 * Sandbox (m5-21): given a [RunnerSandbox], the app server runs wrapped by it in the read only reviewer profile, with no
 * writable path but a folder of the review's, gone with the review (a folder left behind is a `loop:` line on stderr):
 * its own Codex home, whose config marks the workspace untrusted, and its temporary folder. The login is Codex's agent
 * login in `LOOP_HOME` ([CodexAgentHome]), read through a link, never copied; the owner's own `~/.codex` is out of the
 * profile. Codex's own `read-only` sandbox fails nested, so the thread runs on
 * `danger-full-access`, ephemeral, every approval still declined: the commands Codex holds as known safe run, and Loop's
 * profile keeps them from writing. Git finds no repository there ([CodexSandbox.NO_REPOSITORY]), so no git setting of the
 * workspace reaches the reviewer: it reads the change in its prompt and the files with `cat` and `rg`. The sandbox's
 * denials are read through the seam, where the host records them as `sandbox_denied` events of the kind `reviewer`, since
 * a [RiskReviewer] has no event stream.
 */
class CodexRiskReviewer(
    private val settings: CodexAppServerSettings,
    private val hostEnv: Map<String, String> = System.getenv(),
    private val allowedEnvNames: Set<String> = emptySet(),
    private val runnerSandbox: RunnerSandbox? = null,
    /** m5-21: where a `loop:` line the review cannot answer with goes, its folder left behind for example; stderr by default. */
    private val warn: (String) -> Unit = { System.err.println(it) },
) : RiskReviewer {
    override suspend fun review(request: RiskReviewRequest): Result<RiskReview> {
        val reviewSettings =
            settings.copy(
                model = request.model,
                readOnly = true,
                noTools = !request.tools,
                // Loop-361: a review with no tools, the guard's, gets no MCP server either, whatever strict_mcp says.
                strictMcp = settings.strictMcp || !request.tools,
                turnTimeout = request.timeoutMs.coerceIn(1, CodexAppServerSettings.MAX_TIMEOUT_MS).milliseconds,
            )
        val runner = CodexAppServerRunner(reviewSettings, hostEnv, allowedEnvNames, runnerSandbox = runnerSandbox)
        val answer = Answer()
        val end =
            try {
                withTimeoutOrNull(request.timeoutMs) {
                    var terminal: RunnerEvent? = null
                    runner.run(context(request), request.prompt).collect { event ->
                        answer.read(event)
                        if (event.isTerminal()) terminal = event
                    }
                    terminal
                } ?: return Result.failure(RiskReviewError.Timeout("no answer within ${request.timeoutMs} ms"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return Result.failure(RiskReviewError.Crashed("codex cannot run the review: ${e.message}", e))
            }
        return when (end) {
            is RunnerEvent.TurnCompleted ->
                answer.text?.let { Result.success(RiskReview(it, answer.tokens, null)) }
                    ?: Result.failure(RiskReviewError.Crashed("codex ended the turn with no answer"))
            is RunnerEvent.TurnFailed -> Result.failure(RiskReviewError.Crashed("codex ended in error: ${end.reason.take(DETAIL_MAX)}"))
            is RunnerEvent.TurnInputRequired ->
                Result.failure(RiskReviewError.Crashed("codex asked for input, which a review cannot give: ${end.reason}"))
            else -> Result.failure(RiskReviewError.Crashed("codex ended the turn with no terminal event"))
        }
    }

    /** What the review collected from the runner's events: the agent's answer and the session's tokens. */
    private inner class Answer {
        private var final: String? = null
        private var last: String? = null
        var tokens: LedgerTokens? = null
            private set

        /** The `final_answer` message when there is one, else the last agent message; null when none completed. */
        val text: String? get() = final ?: last

        fun read(event: RunnerEvent) {
            when (event) {
                is RunnerEvent.Usage ->
                    tokens = LedgerTokens(event.inputTokens, event.outputTokens, event.cacheReadInputTokens, event.cacheCreationInputTokens)
                is RunnerEvent.Output ->
                    when {
                        event.stream == Stream.Stdout -> message(event.line)
                        event.line.startsWith(LEFT_BEHIND) -> warn(event.line)
                    }
                else -> Unit
            }
        }

        /** Keeps the text of an `item/completed` agent message on [line], a protocol line of the app server. */
        private fun message(line: String) {
            if (AGENT_MESSAGE !in line) return
            val json = runCatching { CodexJson.format.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return
            if (json.string("method") != ITEM_COMPLETED) return
            val item = (json["params"] as? JsonObject)?.get("item") as? JsonObject ?: return
            if (item.string("type") != AGENT_MESSAGE) return
            val text = item.string("text") ?: return
            last = text
            if (item.string("phase") == FINAL_ANSWER) final = text
        }

        private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun RunnerEvent.isTerminal(): Boolean =
        this is RunnerEvent.TurnCompleted || this is RunnerEvent.TurnFailed || this is RunnerEvent.TurnInputRequired

    /** The attempt the runner needs: the review's workspace, ids of its own and an empty env, so no Loop tool is declared. */
    private fun context(request: RiskReviewRequest): AttemptContext =
        AttemptContext(
            runId = RunId(REVIEW_ID),
            projectId = ProjectId(REVIEW_ID),
            issue = Issue(REVIEW_ID, REVIEW_ID, "merge risk review", "review", null, emptyList(), emptyList(), null, null),
            attemptId = AttemptId(REVIEW_ID),
            workspace = request.workspace,
            env = emptyMap(),
        )

    override fun toString(): String = "CodexRiskReviewer(command=${settings.command})"

    private companion object {
        const val REVIEW_ID = "merge-risk-review"
        const val ITEM_COMPLETED = "item/completed"
        const val AGENT_MESSAGE = "agentMessage"
        const val FINAL_ANSWER = "final_answer"
        const val DETAIL_MAX = 300

        /** The runner's line when the review's own folder could not be deleted, see [CodexAppServerRunner]. */
        const val LEFT_BEHIND = "loop: could not delete the codex review folder"
    }
}
