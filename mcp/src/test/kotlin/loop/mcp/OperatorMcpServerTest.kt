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
import java.io.InputStream
import java.io.OutputStream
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
        serve: suspend (InputStream, OutputStream) -> Unit,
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
                    runBlocking { serve(Channels.newInputStream(input.source()), serverOut) }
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

    private fun withClient(
        serve: suspend (InputStream, OutputStream) -> Unit = { input, output -> OperatorMcpServer.serve(input, output, "test", handler) },
        block: suspend Client.() -> Unit,
    ) {
        val client = Client(serve)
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

    /** The description of the `issue` input of `issue_timeline` in the tools/list of the server this client talks to. */
    private suspend fun Client.issueInput(): String =
        request("tools/list", "{}")
            .getValue("result")
            .jsonObject
            .getValue("tools")
            .jsonArray
            .map { it.jsonObject }
            .single { it.getValue("name").jsonPrimitive.content == "issue_timeline" }
            .getValue("inputSchema")
            .jsonObject
            .getValue("properties")
            .jsonObject
            .getValue("issue")
            .jsonObject
            .getValue("description")
            .jsonPrimitive.content

    @Test
    fun `Loop-498 the issue input of issue_timeline names the issue id and the identifier`() =
        withClient {
            initialize()

            assertEquals(
                "The issue id, as loop trace takes it, such as 31, or its identifier, as status and waits show it, " +
                    "such as loop-playground-31.",
                issueInput(),
            )
        }

    @Test
    fun `Loop-498 the issue input of the machine wide issue_timeline names the issue id and the identifier`() =
        withMachine {
            initialize()

            assertEquals(
                "The issue id, such as default:31, or its identifier, as status and waits show it, such as " +
                    "default:loop-playground-31. A bare one is the default tracker's.",
                issueInput(),
            )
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

    /** op-17: the machine wide handler, which records the project each call names. */
    private val machine =
        object : MachineOperatorHandler {
            override suspend fun projects() = ToolReply("""{"projects":[]}""").also { calls += "projects" }

            override suspend fun status(project: String?) = ToolReply("{}").also { calls += "status $project" }

            override suspend fun waits(project: String?) = ToolReply("{}").also { calls += "waits $project" }

            override suspend fun timeline(
                project: String,
                issue: String,
            ) = ToolReply("{}").also { calls += "timeline $project $issue" }

            override suspend fun spendToday(project: String?) = ToolReply("{}").also { calls += "spend_today $project" }
        }

    private fun withMachine(block: suspend Client.() -> Unit) =
        withClient({ input, output -> OperatorMcpServer.serve(input, output, "test", machine) }, block)

    @Test
    fun `op-17 the machine wide server lists projects beside the four read tools, each read only, and passes the project`() =
        withMachine {
            initialize()
            val tools =
                request("tools/list", "{}")
                    .getValue("result")
                    .jsonObject
                    .getValue("tools")
                    .jsonArray
                    .map { it.jsonObject }
            assertEquals(
                listOf("issue_timeline", "projects", "spend_today", "status", "waits"),
                tools.map { it.getValue("name").jsonPrimitive.content }.sorted(),
            )
            tools.forEach {
                assertEquals(
                    true,
                    it["annotations"]
                        ?.jsonObject
                        ?.get("readOnlyHint")
                        ?.jsonPrimitive
                        ?.boolean,
                    "$it",
                )
            }

            call("projects")
            call("status")
            call("status", """{"project":"aaaa"}""")
            call("waits", """{"project":"bbbb"}""")
            call("spend_today")
            call("issue_timeline", """{"project":"aaaa","issue":"t-1"}""")
            assertEquals(
                listOf("projects", "status null", "status aaaa", "waits bbbb", "spend_today null", "timeline aaaa t-1"),
                calls.toList(),
            )
        }

    @Test
    fun `op-17 a machine wide timeline without its project is a tool error that reaches no handler`() =
        withMachine {
            initialize()

            val reply = call("issue_timeline", """{"issue":"t-1"}""")
            assertTrue(reply.isError(), "$reply")
            assertEquals("project is required, a string, as the projects tool lists them.", reply.text())
            assertEquals(emptyList(), calls.toList())
        }
}
