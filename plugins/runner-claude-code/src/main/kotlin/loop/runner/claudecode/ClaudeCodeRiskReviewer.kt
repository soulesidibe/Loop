package loop.runner.claudecode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import loop.api.DenyEntry
import loop.api.LedgerTokens
import loop.api.RiskReview
import loop.api.RiskReviewError
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunnerSandbox
import loop.api.SandboxCommand
import loop.api.SandboxedCommand
import loop.runner.process.DeniedCommands
import loop.runner.process.ProcessEnding
import loop.runner.process.agentEnvironment
import loop.runner.process.resolveExecutable
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The merge risk reviewer of Claude Code (m2-28): one headless, read only invocation, `<command> -p --output-format json
 * --model <reviewer> --permission-mode plan --allowedTools Read,Grep,Glob --disallowedTools <writers> --settings <file>`
 * in the workspace, the prompt on stdin. Plan mode and the tool lists keep it from writing. The generated settings state
 * the workflow's [denyList], like an agent's (Loop-163), and deny reads under the holdout folder unless the sandbox
 * profile already denies it at the kernel level (leaving it out keeps Claude Code from probing it at startup). A
 * request with no [RiskReviewRequest.tools], the guard model's (Loop-361), gets `--tools ""` in place of
 * `--allowedTools`, so its model has no built in tool, read tools included. It is isolated from the workspace it judges: `--setting-sources user` loads no project or local settings,
 * `--strict-mcp-config` with an empty `--mcp-config` starts no MCP server, `--disable-slash-commands` loads no skill,
 * and the env turns off CLAUDE.md and the auto memory. Its env is the agent
 * env policy, of [hostEnv] only the basic names, [allowedEnvNames] and [ClaudeCodeSettings.RUNTIME_ENV_NAMES] (m5-11),
 * always without the Anthropic keys. The answer is the `result` text of
 * the JSON line Claude Code prints, with its tokens, read like the runner's (bl-71), and `total_cost_usd`. A run past
 * the timeout is stopped, with what it started, and is a [RiskReviewError.Timeout]; a cancelled review stops it too; a
 * run that cannot start, exits in error or prints no result is a [RiskReviewError.Crashed].
 *
 * Sandbox (m5-19): given a [RunnerSandbox], the reviewer runs in Claude Code's agent home, its config rewritten and its
 * keychain unlocked first, wrapped by the sandbox in the read only reviewer profile: no writable path but its own folder
 * beside its settings, its config folder and temporary folder (gone with the review), and the agent home's keychain
 * folder. Once it ended, by itself or stopped, the sandbox's denials are read through the seam, for at most
 * [ProcessEnding.READ_LIMIT], where the host records them as `sandbox_denied` events of the kind `reviewer`, since a
 * [RiskReviewer] has no event stream.
 */
class ClaudeCodeRiskReviewer internal constructor(
    private val command: String,
    private val hostEnv: Map<String, String>,
    private val allowedEnvNames: Set<String>,
    private val holdoutDir: Path?,
    private val denyList: List<DenyEntry>,
    private val sandbox: ClaudeSandbox?,
    /** Loop-330: where a `loop:` line the review has no answer for goes, a holdout rule kept under a sandbox; stderr by default. */
    private val warn: (String) -> Unit = { System.err.println(it) },
    /** How long the denials of the ended reviewer may take. */
    private val readLimit: Duration = ProcessEnding.READ_LIMIT,
) : RiskReviewer {
    constructor(
        command: String,
        hostEnv: Map<String, String> = System.getenv(),
        allowedEnvNames: Set<String> = emptySet(),
        holdoutDir: Path? = null,
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
        runnerSandbox: RunnerSandbox? = null,
    ) : this(command, hostEnv, allowedEnvNames, holdoutDir, denyList, runnerSandbox?.let { ClaudeSandbox(it, hostEnv) })

    override suspend fun review(request: RiskReviewRequest): Result<RiskReview> {
        val settingsDir = createTempDirectory(SETTINGS_DIR_PREFIX)
        try {
            // m5-19: a config folder of its own, gone with the review, the agent home's config rewritten and its keychain unlocked.
            val box = sandbox
            val session = box?.reviewSession(settingsDir)
            session?.let { box.prepare(it) }?.let { return Result.failure(RiskReviewError.Crashed(it)) }
            val settings = settingsDir.resolve("settings.json")
            val mcp = settingsDir.resolve("mcp.json")
            mcp.writeText(EMPTY_MCP_CONFIG)
            val argv =
                listOf(command, "-p", "--output-format", "json", "--model", request.model, "--permission-mode", "plan") +
                    tools(request.tools) + listOf("--settings", settings.toString()) +
                    listOf("--setting-sources", "user", "--strict-mcp-config", "--mcp-config", mcp.toString(), "--disable-slash-commands")
            val allowed = allowedEnvNames + ClaudeCodeSettings.RUNTIME_ENV_NAMES
            val base = agentEnvironment(allowed = allowed, host = hostEnv) + ISOLATION_ENV + ClaudeCodeSettings.LOOP_ENV
            // Under a sandbox, the process's env and its launch, whose profile decides the holdout rule; null without one.
            val launched =
                try {
                    if (box != null && session != null) {
                        val processEnv = box.environment(null, base, session)
                        val executables = resolveExecutable(command, processEnv, request.workspace)
                        processEnv to box.reviewer(request.workspace, session, listOf(settings, mcp), executables)
                    } else {
                        null
                    }
                } catch (e: Exception) {
                    return Result.failure(RiskReviewError.Crashed("the sandbox cannot wrap $command: ${e.message}", e))
                }
            val profile = launched?.second?.profile
            val hiddenDirs = ClaudeSettingsFile.settingsHiddenDirs(holdoutDir, profile)
            ClaudeSettingsFile.keptUnderSandbox(holdoutDir, profile, hiddenDirs)?.let { warn("loop: $it") }
            // Loop-330: a failed write is its own failure, with or without a sandbox, never a wrap one.
            try {
                settings.writeText(ClaudeSettingsFile.json(denyList, hiddenDirs = hiddenDirs))
            } catch (e: Exception) {
                return Result.failure(RiskReviewError.Crashed("cannot write the settings file $settings of $command: ${e.message}", e))
            }
            val wrapped =
                try {
                    launched?.let { (processEnv, launch) ->
                        launch.sandbox.wrap(SandboxCommand(argv, request.workspace, processEnv), launch.profile)
                    }
                } catch (e: Exception) {
                    return Result.failure(RiskReviewError.Crashed("the sandbox cannot wrap $command: ${e.message}", e))
                }
            try {
                val process =
                    try {
                        ProcessBuilder(wrapped?.argv ?: argv)
                            .directory(request.workspace.toFile())
                            .apply {
                                environment().clear()
                                environment().putAll(wrapped?.environment ?: base)
                            }.start()
                    } catch (e: Exception) {
                        return Result.failure(RiskReviewError.Crashed("cannot start $command: ${e.message}", e))
                    }
                try {
                    return answer(process, request)
                } finally {
                    // A cancelled review stops its process and reads its denials too.
                    withContext(NonCancellable) {
                        // A timeout, a cancellation or an error: nothing the reviewer started outlives the review.
                        if (process.isAlive) stop(process)
                        wrapped?.let { readDenials(it) }
                    }
                }
            } finally {
                wrapped?.release()
            }
        } finally {
            deleteSettings(settingsDir)
        }
    }

    /**
     * The tool flags: the read tools allowed and the writers refused, or with no [tools] (Loop-361, the guard model) no
     * built in tool at all, `--tools ""`, and every read tool and writer refused besides.
     */
    private fun tools(tools: Boolean): List<String> =
        if (tools) {
            listOf("--allowedTools", READ_TOOLS, "--disallowedTools", WRITE_TOOLS)
        } else {
            listOf("--tools", "", "--disallowedTools", "$READ_TOOLS,$WRITE_TOOLS")
        }

    /**
     * The answer of [process]: the prompt is written on a thread of its own and the exit is awaited without blocking, so
     * a reviewer that never reads its prompt cannot hold the timeout or a cancellation (send back 1 of PR #75).
     */
    private suspend fun answer(
        process: Process,
        request: RiskReviewRequest,
    ): Result<RiskReview> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val threads =
            listOf(
                Thread { process.inputStream.use { copyCapped(it, out) } },
                Thread { process.errorStream.use { it.copyTo(err) } },
                Thread {
                    try {
                        process.outputStream.use { it.write(request.prompt.toByteArray(Charsets.UTF_8)) }
                    } catch (_: Exception) {
                        // A reviewer that exits or is stopped before reading the prompt is judged by its exit and output.
                    }
                },
            ).onEach {
                it.isDaemon = true
                it.start()
            }
        withTimeoutOrNull(request.timeoutMs) { process.onExit().await() }
            ?: return Result.failure(RiskReviewError.Timeout("no answer within ${request.timeoutMs} ms"))
        // One wait for both readers, so a child that keeps stdout and stderr open delays the answer once (bl-96).
        val deadline = System.nanoTime() + JOIN_MS * 1_000_000
        withContext(Dispatchers.IO) {
            threads.take(2).forEach { it.join(maxOf(1, (deadline - System.nanoTime()) / 1_000_000)) }
        }
        val stdout = out.toString(Charsets.UTF_8)
        if (out.size() > STDOUT_MAX) return Result.failure(RiskReviewError.Crashed("$command printed more than $STDOUT_MAX bytes"))
        if (process.exitValue() != 0) {
            val detail = err.toString(Charsets.UTF_8).lines().firstOrNull { it.isNotBlank() } ?: stdout.lines().firstOrNull().orEmpty()
            return Result.failure(
                RiskReviewError.Crashed("$command exited with code ${process.exitValue()}: ${detail.take(DETAIL_MAX)}"),
            )
        }
        return parse(stdout)
    }

    /**
     * Copies [input] into [out] up to one byte past [STDOUT_MAX], then reads and drops the rest, so a reviewer that prints
     * without end never sits in memory whole (bl-96) and the size check still sees it went over.
     */
    private fun copyCapped(
        input: InputStream,
        out: ByteArrayOutputStream,
    ) {
        val buffer = ByteArray(READ_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            val room = STDOUT_MAX + 1 - out.size()
            if (room > 0) out.write(buffer, 0, minOf(read, room))
        }
    }

    private suspend fun stop(process: Process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
        withTimeoutOrNull(STOP_MS) { process.onExit().await() }
    }

    /**
     * m5-19: the denials of the ended reviewer go through the seam, where the host records them, or what of them was read
     * when the limit interrupts it. Read apart from the wait, so a sandbox that ignores the interrupt cannot hold the
     * review.
     */
    private suspend fun readDenials(wrapped: SandboxedCommand) {
        val reading = CoroutineScope(Dispatchers.IO).launch { runInterruptible { runCatching { wrapped.denials() } } }
        if (withTimeoutOrNull(readLimit) { reading.join() } == null) {
            reading.cancel()
            withTimeoutOrNull(PARTIAL_WAIT) { reading.join() }
        }
    }

    /**
     * Deletes the review's settings folder [dir] and what it holds, links deleted and never followed (Loop-244). A
     * process the reviewer left running still writes the session's path, so the session is first moved out of its reach
     * ([ClaudeSandbox.discardReview], Loop-252), then deleted; the rest of [dir] no profile writes. A failure is ignored,
     * so it never hides the review's result, and leaves [dir] in the temporary folder rather than delete it by a path a
     * process may still swap.
     */
    private fun deleteSettings(dir: Path) {
        runCatching {
            sandbox?.discardReview(dir)
            AgentFolders.deleteTree(dir)
        }
    }

    /** The answer of the JSON line [stdout] holds: its `result`, usage and cost; an error result or no result fails. */
    private fun parse(stdout: String): Result<RiskReview> {
        val line =
            stdout.lines().lastOrNull { it.trimStart().startsWith("{") }
                ?: return Result.failure(RiskReviewError.Crashed("$command printed no result"))
        val json =
            runCatching { Json.parseToJsonElement(line) as JsonObject }.getOrNull()
                ?: return Result.failure(RiskReviewError.Crashed("$command printed a result that is not JSON"))
        if ((json["is_error"] as? JsonPrimitive)?.booleanOrNull == true) {
            val detail = (json["result"] as? JsonPrimitive)?.content.orEmpty()
            return Result.failure(RiskReviewError.Crashed("$command ended in error: ${detail.take(DETAIL_MAX)}"))
        }
        val text =
            (json["result"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return Result.failure(RiskReviewError.Crashed("$command printed no result text"))
        // The same tokens the runner records, every model's (bl-71).
        val usage = StreamJsonMapper.usageOf(json)
        val tokens = usage?.let { LedgerTokens(it.inputTokens, it.outputTokens, it.cacheReadInputTokens, it.cacheCreationInputTokens) }
        val cost = (json["total_cost_usd"] as? JsonPrimitive)?.doubleOrNull
        return Result.success(RiskReview(text, tokens, cost))
    }

    override fun toString(): String = "ClaudeCodeRiskReviewer(command=$command)"

    private companion object {
        const val SETTINGS_DIR_PREFIX = "loop-risk-reviewer-"
        const val READ_TOOLS = "Read,Grep,Glob"
        const val WRITE_TOOLS = "Bash,Edit,Write,MultiEdit,NotebookEdit,WebFetch,WebSearch,Task"
        const val DETAIL_MAX = 300

        /** The bytes of stdout kept: the answer is one JSON line far below it. */
        const val STDOUT_MAX = 1_048_576

        /** The bytes read from stdout at a time. */
        const val READ_BYTES = 8_192
        const val EMPTY_MCP_CONFIG = "{\"mcpServers\":{}}"

        /** No CLAUDE.md or other memory file of the workspace, the user or the auto memory reaches the reviewer. */
        val ISOLATION_ENV = mapOf("CLAUDE_CODE_DISABLE_CLAUDE_MDS" to "1", "CLAUDE_CODE_DISABLE_AUTO_MEMORY" to "1")
        const val JOIN_MS = 5_000L

        /** How long an interrupted sandbox gets to hand back the denials it had read. */
        val PARTIAL_WAIT = 3.seconds

        /** How long a killed reviewer may take to be gone before its denials are read. */
        const val STOP_MS = 5_000L
    }
}
