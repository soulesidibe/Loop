package loop.runner.claudecode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The MCP config the runner passes with `--mcp-config` for each turn (m2-16, story 67): one stdio server, `loop`,
 * which is `<LOOP_LAUNCHER> tool mcp`, Loop's MCP server, so the agent gets `mcp__loop__submit_result`, and since m2-17
 * `mcp__loop__move` and `mcp__loop__comment`, since m4-31 `mcp__loop__ask` and since m4-33 `mcp__loop__file_followup`.
 *
 * It holds no credential of the operator. The server reads its settings from the tool config snapshot
 * `LOOP_TOOL_CONFIG` points to, which holds none (m1-23), and the config passes only the Loop ids and paths the server
 * reads ([PASSED]), never the host env or `agent.env`. One of them is a secret of the attempt: `LOOP_BROKER_TOKEN`
 * (m5-15), which the agent can read anyway, which only acts on its own attempt and dies with it, and which Loop redacts
 * from the attempt's records (Loop-160).
 */
internal object ClaudeMcpConfig {
    /** The server name, `LoopMcpServer.NAME` in the mcp module. */
    const val SERVER = "loop"

    /**
     * The env names the server reads: the snapshot, the attempt and its issue with its tracker id (m4-12), the store's
     * folder, the turn's ids, and the socket and token through which it reaches the broker of `loop run` (m5-15). And the
     * Java the launcher starts on, Loop's own.
     */
    val PASSED: List<String> =
        listOf(
            "LOOP_TOOL_CONFIG",
            "LOOP_ATTEMPT_ID",
            "LOOP_ISSUE_ID",
            "LOOP_ISSUE_IDENTIFIER",
            "LOOP_TRACKER_ID",
            "LOOP_HOME",
            "LOOP_SESSION_ID",
            "LOOP_TURN_ID",
            "LOOP_BROKER_SOCKET",
            "LOOP_BROKER_TOKEN",
            "LOOP_JAVA_HOME",
        )

    private const val LAUNCHER = "LOOP_LAUNCHER"
    private const val TOOL_CONFIG = "LOOP_TOOL_CONFIG"

    /**
     * The config as JSON text for a turn whose Loop variables are [env], or null when it has no tool config snapshot
     * or no launcher: outside an attempt Loop started there is no server to configure.
     */
    fun json(env: Map<String, String>): String? {
        val launcher = env[LAUNCHER]?.takeIf { it.isNotBlank() } ?: return null
        if (env[TOOL_CONFIG].isNullOrBlank()) return null
        val serverEnv = PASSED.mapNotNull { name -> env[name]?.let { name to JsonPrimitive(it) } }.toMap()
        val server =
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("stdio"),
                    "command" to JsonPrimitive(launcher),
                    "args" to JsonArray(listOf(JsonPrimitive("tool"), JsonPrimitive("mcp"))),
                    "env" to JsonObject(serverEnv),
                ),
            )
        return JsonObject(mapOf("mcpServers" to JsonObject(mapOf(SERVER to server)))).toString()
    }
}
