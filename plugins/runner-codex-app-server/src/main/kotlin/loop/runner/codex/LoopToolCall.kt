package loop.runner.codex

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import loop.api.RunnerEvent.Output.Stream
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEnding
import loop.runner.process.ProcessEvent
import loop.runner.process.SandboxLaunch
import java.nio.file.Path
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
 * In the sandbox (m5-21) `loop tool mcp` starts wrapped in the attempt's agent profile, like the app server, so the only
 * socket of Loop's it reaches is the broker's, by its real path (m5-19's rule).
 *
 * The child runs through [launchProcess], in [scope], so it outlives a cancelled turn until its denials are read: the
 * caller [start]s it, makes the [call], and reads the denials of its [Child.ending], or kills it.
 */
internal class LoopToolCall(
    private val launcher: Path,
    private val scope: CoroutineScope,
    private val launchProcess: (LaunchSpec) -> Flow<ProcessEvent>,
    /** Sent as the MCP `clientInfo.version`. */
    private val loopVersion: String,
    private val timeout: Duration = TIMEOUT,
    private val releaseTimeout: Duration = RELEASE_TIMEOUT,
    private val approvalTimeout: Duration = APPROVAL_TIMEOUT,
    /** How long the sandbox's denials of a child may take, see [ProcessEnding]. */
    private val readLimit: Duration = ProcessEnding.READ_LIMIT,
) {
    /** What the tool answers the session. */
    data class Reply(
        val success: Boolean,
        val text: String,
    )

    /** One `loop tool mcp`: what it wrote, not read yet, its stdin, and how it ends. */
    class Child internal constructor(
        sandboxed: Boolean,
        readLimit: Duration,
    ) {
        internal val events = Channel<ProcessEvent>(Channel.UNLIMITED)
        internal val stdin = Channel<String>(Channel.UNLIMITED)
        val ending = ProcessEnding(events, sandboxed, readLimit)

        /** Its last stderr line that is not the launcher's own, for a failure. */
        internal var said: String? = null

        /** Why it never ran, null when it did as far as is known. */
        internal var unstarted: String? = null
        internal var exitCode: Int? = null

        /** Closes stdin and kills it, whatever it does; returns once it is gone. Its denials are still being read then. */
        suspend fun kill() {
            stdin.close()
            ending.kill()
        }
    }

    /** Starts `loop tool mcp` in [workspace] with exactly [env], in [sandbox] when given (m5-21), and returns at once. */
    fun start(
        workspace: Path,
        env: Map<String, String>,
        sandbox: SandboxLaunch? = null,
    ): Child {
        val child = Child(sandboxed = sandbox != null, readLimit)
        val spec =
            LaunchSpec(
                argv = listOf(launcher.toString(), "tool", "mcp"),
                cwd = workspace,
                environment = env,
                stdinLines = child.stdin,
                sandbox = sandbox,
                kill = child.ending.switch,
            )
        scope.collectInto(launchProcess(spec), child.ending, child.events)
        return child
    }

    /**
     * Calls [tool] with [arguments] on [child], and returns once it is gone, killed when it does not end by itself; its
     * denials are still being read then. A child that could not start, or that the sandbox cannot wrap, is a failure that
     * says why. A cancel leaves the child to the caller.
     */
    suspend fun call(
        child: Child,
        tool: String,
        arguments: JsonObject,
    ): Reply {
        val wait =
            when (tool) {
                LoopClientTools.RELEASE_RESOURCE -> releaseTimeout
                LoopClientTools.REQUEST_APPROVAL -> approvalTimeout
                else -> timeout
            }
        val reply =
            withTimeoutOrNull(wait) {
                try {
                    exchange(child, tool, arguments)
                } catch (e: IllegalArgumentException) {
                    // SerializationException is one.
                    failure(tool, "loop tool mcp wrote a line that is not JSON-RPC")
                }
            }
        child.stdin.close()
        child.ending.exit(EXIT_WAIT)
        if (reply != null) return reply
        val next = if (tool == LoopClientTools.REQUEST_APPROVAL) APPROVAL_STANDS else "Check the issue before you call it again"
        return failure(tool, "loop tool mcp did not answer within ${wait.inWholeSeconds} s. $next")
    }

    /** The MCP exchange on [child]. */
    private suspend fun exchange(
        child: Child,
        tool: String,
        arguments: JsonObject,
    ): Reply {
        // A write to a server that is gone is lost without an error: its missing answer says so.
        fun send(message: JsonObject) {
            child.stdin.trySend(message.toString() + "\n")
        }

        fun gone(): Reply {
            child.unstarted?.let { return failure(tool, it) }
            val said = child.said?.let { ": ${cut(it)}" } ?: ""
            return failure(tool, "loop tool mcp exited ${child.exitCode ?: "unknown"} before answering$said")
        }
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
        // Null when it is gone before it answered, as `loop tool mcp` exits 4 outside an attempt.
        val initialized = response(child, INITIALIZE_ID) ?: return gone()
        initialized["error"]?.let { return failure(tool, "loop tool mcp refused the MCP handshake: ${errorMessage(it)}") }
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
        val answer = response(child, CALL_ID) ?: return gone()
        answer["error"]?.let { return failure(tool, "loop tool mcp refused the call: ${errorMessage(it)}") }
        val result = answer["result"] as? JsonObject ?: return failure(tool, "loop tool mcp answered with no result")
        val texts =
            (result["content"] as? JsonArray)
                .orEmpty()
                .mapNotNull { item -> (item as? JsonObject)?.takeIf { it.string("type") == "text" }?.string("text") }
        val isError = (result["isError"] as? JsonPrimitive)?.content == "true"
        return Reply(success = !isError, text = texts.joinToString("\n").ifEmpty { if (isError) "The call failed." else "Done." })
    }

    /** The answer to request [id], other lines passed over; null when the server is gone first. */
    private suspend fun response(
        child: Child,
        id: Int,
    ): JsonObject? {
        while (true) {
            when (val event = child.events.receiveCatching().getOrNull() ?: return null) {
                is ProcessEvent.Started -> Unit
                is ProcessEvent.SpawnFailed -> {
                    child.unstarted = unstarted(event.message)
                    return null
                }
                // Its denials are not read yet, so the answer does not wait for them.
                is ProcessEvent.Ended -> {
                    child.exitCode = event.exitCode
                    return null
                }
                is ProcessEvent.Exited -> {
                    child.exitCode = event.exitCode
                    return null
                }
                is ProcessEvent.Line -> {
                    if (event.stream != Stream.Stdout) {
                        heard(child, event.text)
                        continue
                    }
                    if (event.text.isBlank()) continue
                    val message = Json.parseToJsonElement(event.text) as? JsonObject ?: continue
                    if ((message["id"] as? JsonPrimitive)?.content == id.toString()) return message
                }
            }
        }
    }

    /** Keeps a stderr [line] of [child] for a failure; the launcher's own lines never hide what the server said. */
    private fun heard(
        child: Child,
        line: String,
    ) {
        when {
            line.startsWith(EXEC_FAILED) -> child.unstarted = "loop tool mcp could not start (${line.removePrefix(EXEC_FAILED)})"
            line.isNotBlank() && !line.startsWith(CodexAppServerRunner.LOOP_PREFIX) -> child.said = line.trim()
        }
    }

    /** Why a child whose start failed with [message] never ran. */
    private fun unstarted(message: String): String {
        val wrap = CodexAppServerRunner.SANDBOX_WRAP
        return if (wrap in message) {
            "the sandbox cannot wrap loop tool mcp (${message.substringAfter("$wrap: ")})"
        } else {
            "loop tool mcp could not start ($message)"
        }
    }

    private fun errorMessage(error: JsonElement): String = (error as? JsonObject)?.string("message")?.let { cut(it) } ?: "no message"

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

        /** How long the server gets to end once its stdin closed, before it is killed. */
        private val EXIT_WAIT = 5.seconds

        /** What the launcher writes when the command cannot be run, see `ProcessGroupLauncher`. */
        private const val EXEC_FAILED = "loop: exec failed: "
    }
}
