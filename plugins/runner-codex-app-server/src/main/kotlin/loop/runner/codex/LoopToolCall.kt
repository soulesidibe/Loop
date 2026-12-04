package loop.runner.codex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import loop.api.SandboxCommand
import loop.api.SandboxedCommand
import java.io.BufferedReader
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs one call of a Loop client tool (m3-22, 17.5 item 16) through `loop tool mcp`, the server the Claude Code runner
 * configures (m2-16, m2-17): [launcher] `tool mcp` in the workspace with the agent env, the MCP handshake
 * (`initialize`, `notifications/initialized`), one `tools/call`, then stdin closes and the server ends. So a call gets
 * exactly what an MCP call gets: the same validation, the same request queued in the attempt directory and applied by
 * Loop's tracker adapter at the drain when the turn ends (m1-23), the same events and the same reply. The resource
 * tools (m4-51) are answered inside the call instead (m4-25), and so is `request_approval` since m5-32, whose
 * `pending`, `approved` and `denied` come from the approvals of m5-30 and are never queued. Since m5-15
 * `submit_result`, `move` and `comment`, and since m5-16 every tool, the resource tools, `ask` and `file_followup`
 * included, reach the broker of `loop run` through `LOOP_BROKER_SOCKET` and `LOOP_BROKER_TOKEN`, which the agent env
 * carries, so `loop tool mcp` never opens the store. The runner holds no credential and writes nothing to the tracker.
 *
 * The reply is [Reply.text], the text of the tool result, and [Reply.success], false when the result is a tool error,
 * a refusal of `loop tool mcp` that queued nothing. A server that cannot start, exits before answering, answers with a
 * JSON-RPC error or does not answer within [timeout] is a failure too, whose text says why; its stderr, `loop tool`'s
 * refusal, is quoted cut to [MAX_STDERR_CHARS]. A `release_resource` call waits for [releaseTimeout] instead
 * (Loop-160), above the release's own wait in `loop tool`, so the call is never cut while `loop run` still marks the
 * release. A `request_approval` call waits for [approvalTimeout] (m5-32), above `loop tool`'s own wait for a new
 * request; past it, the failure says the request stands and a repeat call with the same action only polls it, since a
 * request is never asked twice.
 *
 * In the sandbox (m5-21) the runner gives a `wrap`: `loop tool mcp` starts wrapped in the attempt's agent profile, like
 * the app server, so the only socket of Loop's it reaches is the broker's, by its real path (m5-19's rule), and the
 * [Reply] carries the wrapped command, whose denials the runner reads once it answered the call.
 */
internal class LoopToolCall(
    private val launcher: Path,
    /** Sent as the MCP `clientInfo.version`. */
    private val loopVersion: String,
    private val timeout: Duration = TIMEOUT,
    private val releaseTimeout: Duration = RELEASE_TIMEOUT,
    private val approvalTimeout: Duration = APPROVAL_TIMEOUT,
) {
    /**
     * What the tool answers the session, and in the sandbox the [sandboxed] command `loop tool mcp` ran as, ended, whose
     * denials are still to read and which is still to free.
     */
    data class Reply(
        val success: Boolean,
        val text: String,
        val sandboxed: SandboxedCommand? = null,
    ) {
        /**
         * Answers the session with this reply through [send]. When [send] fails (the app server is gone, or the turn
         * was cancelled), the [sandboxed] command is freed, its denials unread, and the failure thrown again.
         */
        suspend fun answerWith(send: suspend (Reply) -> Unit) {
            try {
                send(this)
            } catch (e: Throwable) {
                sandboxed?.release()
                throw e
            }
        }
    }

    /**
     * Calls [tool] with [arguments] in [workspace], `loop tool mcp` started with exactly [env], wrapped by [wrap] when
     * given (m5-21). A command the sandbox cannot wrap is a failure that names why.
     */
    suspend fun call(
        tool: String,
        arguments: JsonObject,
        workspace: Path,
        env: Map<String, String>,
        wrap: ((SandboxCommand) -> SandboxedCommand)? = null,
    ): Reply {
        val argv = listOf(launcher.toString(), "tool", "mcp")
        val wrapped =
            try {
                wrap?.invoke(SandboxCommand(argv, workspace, env))
            } catch (e: Exception) {
                return failure(tool, "the sandbox cannot wrap loop tool mcp (${e.message ?: e.javaClass.simpleName})")
            }
        val reply =
            try {
                run(tool, arguments, workspace, wrapped?.argv ?: argv, wrapped?.environment ?: env)
            } catch (e: Throwable) {
                wrapped?.release()
                throw e
            }
        return reply.copy(sandboxed = wrapped)
    }

    private suspend fun run(
        tool: String,
        arguments: JsonObject,
        workspace: Path,
        argv: List<String>,
        env: Map<String, String>,
    ): Reply =
        runInterruptible(Dispatchers.IO) {
            val builder = ProcessBuilder(argv).directory(workspace.toFile())
            builder.environment().clear()
            builder.environment().putAll(env)
            val process =
                try {
                    builder.start()
                } catch (e: IOException) {
                    return@runInterruptible failure(tool, "loop tool mcp could not start (${e.message ?: e.javaClass.simpleName})")
                }
            val stderr = StringBuilder()
            val stderrReader =
                thread(isDaemon = true, name = "loop-tool-mcp-stderr") {
                    try {
                        process.errorStream.bufferedReader().forEachLine { synchronized(stderr) { stderr.appendLine(it) } }
                    } catch (e: IOException) {
                        // The process was killed; what was read is kept.
                    }
                }
            val exchange = CompletableFuture<Reply>()
            thread(isDaemon = true, name = "loop-tool-mcp") {
                exchange.complete(
                    try {
                        exchange(process, tool, arguments) {
                            stderrReader.join(STDERR_JOIN_MS)
                            synchronized(stderr) { stderr.toString() }
                        }
                    } catch (e: IOException) {
                        failure(tool, "the connection to loop tool mcp failed (${e.message ?: e.javaClass.simpleName})")
                    } catch (e: SerializationException) {
                        failure(tool, "loop tool mcp wrote a line that is not JSON-RPC")
                    } catch (e: IllegalArgumentException) {
                        failure(tool, "loop tool mcp wrote a line that is not JSON-RPC")
                    },
                )
            }
            val wait =
                when (tool) {
                    LoopClientTools.RELEASE_RESOURCE -> releaseTimeout
                    LoopClientTools.REQUEST_APPROVAL -> approvalTimeout
                    else -> timeout
                }
            try {
                exchange.get(wait.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                val next = if (tool == LoopClientTools.REQUEST_APPROVAL) APPROVAL_STANDS else "Check the issue before you call it again"
                failure(tool, "loop tool mcp did not answer within ${wait.inWholeSeconds} s. $next")
            } catch (e: ExecutionException) {
                failure(tool, "loop tool mcp failed (${e.cause?.javaClass?.simpleName})")
            } finally {
                stop(process)
            }
        }

    /** The MCP exchange on [process]; [stderr] gives what it wrote on stderr once it ended. */
    private fun exchange(
        process: Process,
        tool: String,
        arguments: JsonObject,
        stderr: () -> String,
    ): Reply {
        val stdin = process.outputStream.bufferedWriter()
        val stdout = process.inputStream.bufferedReader()

        fun send(message: JsonObject) {
            stdin.write(message.toString() + "\n")
            stdin.flush()
        }

        fun gone(): Reply {
            val code = if (process.waitFor(EXIT_WAIT_SECONDS, TimeUnit.SECONDS)) process.exitValue().toString() else "unknown"
            val said = lastLine(stderr())?.let { ": $it" } ?: ""
            return failure(tool, "loop tool mcp exited $code before answering$said")
        }
        try {
            send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", INITIALIZE_ID)
                    put("method", "initialize")
                    putJsonObject("params") {
                        put("protocolVersion", MCP_PROTOCOL_VERSION)
                        putJsonObject("capabilities") {}
                        putJsonObject("clientInfo") {
                            put("name", CLIENT_NAME)
                            put("version", loopVersion)
                        }
                    }
                },
            )
        } catch (e: IOException) {
            // The server is gone before it read anything, as `loop tool mcp` exits 4 outside an attempt.
            return gone()
        }
        val initialized = response(stdout, INITIALIZE_ID) ?: return gone()
        initialized["error"]?.let { return failure(tool, "loop tool mcp refused the MCP handshake: ${errorMessage(it)}") }
        try {
            send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("method", "notifications/initialized")
                },
            )
            send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", CALL_ID)
                    put("method", "tools/call")
                    putJsonObject("params") {
                        put("name", tool)
                        put("arguments", arguments)
                    }
                },
            )
        } catch (e: IOException) {
            return gone()
        }
        val answer = response(stdout, CALL_ID) ?: return gone()
        stdin.close()
        answer["error"]?.let { return failure(tool, "loop tool mcp refused the call: ${errorMessage(it)}") }
        val result = answer["result"] as? JsonObject ?: return failure(tool, "loop tool mcp answered with no result")
        val texts =
            (result["content"] as? JsonArray)
                .orEmpty()
                .mapNotNull { item -> (item as? JsonObject)?.takeIf { it.string("type") == "text" }?.string("text") }
        val isError = (result["isError"] as? JsonPrimitive)?.content == "true"
        return Reply(success = !isError, text = texts.joinToString("\n").ifEmpty { if (isError) "The call failed." else "Done." })
    }

    /** The answer to request [id], other lines passed over; null when stdout ends first. */
    private fun response(
        stdout: BufferedReader,
        id: Int,
    ): JsonObject? {
        while (true) {
            val line = stdout.readLine() ?: return null
            if (line.isBlank()) continue
            val message = Json.parseToJsonElement(line) as? JsonObject ?: continue
            if ((message["id"] as? JsonPrimitive)?.content == id.toString()) return message
        }
    }

    /** Closes stdin, gives the server [EXIT_WAIT_SECONDS] to end, then kills it and what it started. */
    private fun stop(process: Process) {
        try {
            process.outputStream.close()
        } catch (e: IOException) {
            // Already closed.
        }
        if (!process.waitFor(EXIT_WAIT_SECONDS, TimeUnit.SECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
    }

    private fun errorMessage(error: JsonElement): String = (error as? JsonObject)?.string("message")?.let { cut(it) } ?: "no message"

    private fun lastLine(text: String): String? =
        text
            .lines()
            .lastOrNull { it.isNotBlank() }
            ?.trim()
            ?.let(::cut)

    private fun cut(text: String): String = if (text.length <= MAX_STDERR_CHARS) text else text.take(MAX_STDERR_CHARS) + "..."

    private fun failure(
        tool: String,
        reason: String,
    ): Reply = Reply(success = false, text = "Loop could not run $tool: ${reason.trimEnd('.')}.")

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        /** How long a call may take, `loop tool mcp`'s start included. */
        val TIMEOUT: Duration = 60.seconds

        /**
         * How long a `release_resource` call may take (Loop-160): `loop tool` waits up to 120 s for it, the broker's
         * 60 s and the read only check's 60 s, and 30 s more cover the start of `loop tool mcp` and its handshake.
         */
        val RELEASE_TIMEOUT: Duration = 150.seconds

        /**
         * How long a `request_approval` call may take (m5-32): `loop tool` waits up to 120 s for it, the broker's 60 s
         * and the 60 s of the default `hooks.timeout_ms`, under the broker's 150 s serve limit, a margin for a new
         * request that waits for a slow store or another attempt's request; 30 s more cover the start of
         * `loop tool mcp` and its handshake.
         */
        val APPROVAL_TIMEOUT: Duration = 150.seconds

        /** What a `request_approval` that timed out tells the agent: the request stands, and a repeat call only polls. */
        const val APPROVAL_STANDS =
            "A request Loop recorded stands, and calling request_approval again with the same action only polls it, " +
                "so it never asks twice"

        /** The MCP protocol version the client asks for, the one Claude Code's replay uses against `loop tool mcp`. */
        const val MCP_PROTOCOL_VERSION = "2025-06-18"

        /** The `clientInfo.name` of the MCP handshake. */
        const val CLIENT_NAME = "loop-codex-runner"

        /** The longest stderr text quoted in a failure. */
        const val MAX_STDERR_CHARS = 300

        private const val INITIALIZE_ID = 1
        private const val CALL_ID = 2
        private const val EXIT_WAIT_SECONDS = 5L
        private const val STDERR_JOIN_MS = 2000L
    }
}
