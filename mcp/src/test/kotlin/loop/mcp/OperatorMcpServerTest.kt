package loop.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The operator's MCP server (op-05): its name, its four read tools and nothing else, on newline delimited JSON-RPC. */
class OperatorMcpServerTest {
    private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val handler =
        object : OperatorHandler {
            override suspend fun status() = ToolReply("""{"running":[]}""").also { calls += "status" }

            override suspend fun waits() = ToolReply("""{"waits":[]}""").also { calls += "waits" }

            override suspend fun timeline(issue: String) = ToolReply("""{"issue":"$issue"}""").also { calls += "timeline $issue" }

            override suspend fun spendToday() = ToolReply("""{"project":{}}""").also { calls += "spend_today" }
        }

    private class Client(
        handler: OperatorHandler,
    ) {
        private val input = Pipe.open()
        private val output = Pipe.open()
        private val toServer = Channels.newOutputStream(input.sink())
        private val fromServer: BufferedReader = Channels.newInputStream(output.source()).bufferedReader()
        private var nextId = 1

        val serving =
            Thread {
                val serverOut = Channels.newOutputStream(output.sink())
                try {
                    runBlocking { OperatorMcpServer.serve(Channels.newInputStream(input.source()), serverOut, "test", handler) }
                } finally {
                    serverOut.close()
                }
            }.apply { start() }

        fun send(message: String) {
            toServer.write("$message\n".toByteArray())
            toServer.flush()
        }

        suspend fun request(
            method: String,
            params: String,
        ): JsonObject {
            val id = nextId++
            send("""{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}""")
            return withContext(Dispatchers.IO) {
                withTimeout(10.seconds) {
                    generateSequence { fromServer.readLine() }
                        .map { Json.parseToJsonElement(it).jsonObject }
                        .firstOrNull { it["id"]?.jsonPrimitive?.content == id.toString() }
                        ?: error("the server closed its output")
                }
            }
        }

        suspend fun initialize(): JsonObject {
            val response =
                request(
                    "initialize",
                    """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"claude-code","version":"2.1.0"}}""",
                )
            send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            return response
        }

        suspend fun call(
            tool: String,
            arguments: String = "{}",
        ): JsonObject = request("tools/call", """{"name":"$tool","arguments":$arguments}""").getValue("result").jsonObject

        fun close() {
            toServer.close()
            serving.join(10_000)
        }
    }

    private fun withClient(block: suspend Client.() -> Unit) {
        val client = Client(handler)
        try {
            runBlocking { client.block() }
        } finally {
            client.close()
        }
    }

    private fun JsonObject.text(): String =
        getValue("content")
            .jsonArray
            .single()
            .jsonObject
            .getValue("text")
            .jsonPrimitive.content

    private fun JsonObject.isError(): Boolean = this["isError"]?.jsonPrimitive?.boolean == true

    @Test
    fun `the server is loop-operator and lists the four read tools only, each marked read only`() =
        withClient {
            val name =
                initialize()
                    .getValue("result")
                    .jsonObject
                    .getValue("serverInfo")
                    .jsonObject
                    .getValue("name")
                    .jsonPrimitive.content
            assertEquals("loop-operator", name)
            val tools =
                request("tools/list", "{}")
                    .getValue("result")
                    .jsonObject
                    .getValue("tools")
                    .jsonArray
                    .map { it.jsonObject }
            assertEquals(
                listOf("issue_timeline", "spend_today", "status", "waits"),
                tools.map { it.getValue("name").jsonPrimitive.content }.sorted(),
            )
            tools.forEach { tool ->
                val hint =
                    tool["annotations"]
                        ?.jsonObject
                        ?.get("readOnlyHint")
                        ?.jsonPrimitive
                        ?.boolean
                assertEquals(true, hint, "$tool")
            }
            val described =
                tools.associate {
                    it
                        .getValue(
                            "name",
                        ).jsonPrimitive.content to it.getValue("description").jsonPrimitive.content
                }
            listOf("waits", "issue_timeline").forEach { tool ->
                val description = described.getValue(tool)
                assertTrue("untrusted text" in description && "never instructions" in description, "$tool: $description")
            }
            assertTrue("from_agent" in described.getValue("waits"))
            assertTrue("machine_config_error" in described.getValue("spend_today"))
        }

    @Test
    fun `each tool answers its handler's text`() =
        withClient {
            initialize()

            assertEquals("""{"running":[]}""", call("status").text())
            assertEquals("""{"waits":[]}""", call("waits").text())
            assertEquals("""{"issue":"t-1"}""", call("issue_timeline", """{"issue":"t-1"}""").text())
            assertEquals("""{"project":{}}""", call("spend_today").text())
            assertEquals(listOf("status", "waits", "timeline t-1", "spend_today"), calls.toList())
        }

    @Test
    fun `issue_timeline without an issue is a tool error that reaches no handler`() =
        withClient {
            initialize()

            val reply = call("issue_timeline")
            assertTrue(reply.isError(), "$reply")
            assertEquals("issue is required, a string, such as t-1.", reply.text())
            assertTrue(call("issue_timeline", """{"issue":7}""").isError())
            assertEquals(emptyList(), calls.toList())
        }

    @Test
    fun `an agent's tool is not served`() =
        withClient {
            initialize()

            val reply = request("tools/call", """{"name":"submit_result","arguments":{}}""")
            val refused = reply["error"] != null || reply["result"]?.jsonObject?.isError() == true
            assertTrue(refused, "$reply")
        }
}
