package loop.runner.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Builds the `mcpServers` array passed to ACP `session/new` and `session/load` for Loop's MCP
 * server (`<LOOP_LAUNCHER> tool mcp`).
 *
 * No credential of the operator: forwards only the Loop variables in [PASSED] (matching `ClaudeMcpConfig.PASSED`),
 * never the host environment or `agent.env`. One of them is a secret of the attempt: `LOOP_BROKER_TOKEN` (m5-15), which
 * the agent can read anyway, which only acts on its own attempt and dies with it, and which Loop redacts from the
 * attempt's records (Loop-160).
 */
internal object AcpMcpConfig {
    /** The server name in ACP `mcpServers`. */
    const val SERVER: String = "loop"

    /** The 11 env vars passed to `loop tool mcp`, matching `ClaudeMcpConfig.PASSED`, the broker's two (m5-15) and Loop's Java included. */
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
     * Returns a single element `mcpServers` array with Loop's stdio MCP server when [env] carries
     * both `LOOP_LAUNCHER` and `LOOP_TOOL_CONFIG`, or an empty array outside a Loop attempt.
     */
    fun mcpServers(env: Map<String, String>): JsonArray {
        val launcher = env[LAUNCHER]?.takeIf { it.isNotBlank() } ?: return JsonArray(emptyList())
        if (env[TOOL_CONFIG].isNullOrBlank()) return JsonArray(emptyList())
        val serverEnv =
            buildJsonArray {
                for (name in PASSED) {
                    val value = env[name] ?: continue
                    add(
                        buildJsonObject {
                            put("name", name)
                            put("value", value)
                        },
                    )
                }
            }
        return buildJsonArray {
            add(
                buildJsonObject {
                    put("name", SERVER)
                    put("command", launcher)
                    put(
                        "args",
                        buildJsonArray {
                            add(kotlinx.serialization.json.JsonPrimitive("tool"))
                            add(kotlinx.serialization.json.JsonPrimitive("mcp"))
                        },
                    )
                    put("env", serverEnv)
                },
            )
        }
    }
}
