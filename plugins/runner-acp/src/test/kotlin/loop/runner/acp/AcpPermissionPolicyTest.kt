package loop.runner.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import loop.api.DenyClass
import loop.api.DenyEntry
import loop.runner.process.DeniedCommands
import loop.runner.process.HoldoutFolder
import loop.runner.process.KeychainProbes
import loop.runner.process.ProtectedWorkspaceRoots
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcpPermissionPolicyTest {
    @TempDir
    lateinit var workspace: Path

    @TempDir
    lateinit var holdoutDir: Path

    @TempDir
    lateinit var home: Path

    private val customLauncher = "/opt/custom/bin/my-loop-bin"

    private fun policy(
        strictMcp: Boolean = true,
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
        probes: KeychainProbes? = null,
    ): AcpPermissionPolicy =
        AcpPermissionPolicy(
            workspace = workspace,
            holdout = HoldoutFolder(holdoutDir, home),
            protectedRoots = ProtectedWorkspaceRoots(workspace, home),
            strictMcp = strictMcp,
            launcher = customLauncher,
            denyList = denyList,
            probes = probes,
        )

    private fun commandRequest(command: String): AcpFrame.Request =
        permissionRequest(
            toolCall =
                buildJsonObject {
                    put("name", "run_command")
                    put("kind", "execute")
                    put("rawInput", buildJsonObject { put("CommandLine", command) })
                },
        )

    private fun denialOf(
        request: AcpFrame.Request,
        context: String = "",
    ): AcpPermissionPolicy.Denial? {
        val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy(denyList = DENY_LIST).answer(request), context)
        if (write.denial != null) assertEquals("opt-reject-once", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, context)
        return write.denial
    }

    private fun defaultOptions(): JsonArray =
        buildJsonArray {
            add(
                buildJsonObject {
                    put("optionId", "opt-allow-once")
                    put("kind", "allow_once")
                },
            )
            add(
                buildJsonObject {
                    put("optionId", "opt-allow-always")
                    put("kind", "allow_always")
                },
            )
            add(
                buildJsonObject {
                    put("optionId", "opt-reject-once")
                    put("kind", "reject_once")
                },
            )
        }

    private fun permissionRequest(
        id: Long = 10,
        toolCall: JsonObject,
        options: JsonArray? = defaultOptions(),
    ): AcpFrame.Request =
        AcpFrame.Request(
            line = "",
            id = JsonPrimitive(id),
            method = AcpHandshake.METHOD_REQUEST_PERMISSION,
            params =
                buildJsonObject {
                    put("sessionId", "s-1")
                    put("toolCall", toolCall)
                    if (options != null) put("options", options)
                },
        )

    private fun outcomeOf(answer: AcpPermissionPolicy.Answer.Write): JsonObject =
        AcpFraming.json
            .parseToJsonElement(answer.line.trimEnd('\n'))
            .jsonObject["result"]!!
            .jsonObject["outcome"]!!
            .jsonObject

    @Test
    fun `run_command allows safe commands with allow_once and fails closed when command text is missing`() {
        val safe =
            policy().answer(
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", "run_command")
                            put("kind", "execute")
                            put("rawInput", buildJsonObject { put("CommandLine", "./gradlew test") })
                        },
                ),
            )
        val allowWrite = assertIs<AcpPermissionPolicy.Answer.Write>(safe)
        assertEquals("selected", outcomeOf(allowWrite)["outcome"]!!.jsonPrimitive.content)
        assertEquals("opt-allow-once", outcomeOf(allowWrite)["optionId"]!!.jsonPrimitive.content)

        val missingCmd =
            policy().answer(
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", "run_command")
                            put("kind", "execute")
                            put("rawInput", buildJsonObject {})
                        },
                ),
            )
        val denyWrite = assertIs<AcpPermissionPolicy.Answer.Write>(missingCmd)
        assertEquals("opt-reject-once", outcomeOf(denyWrite)["optionId"]!!.jsonPrimitive.content)
        assertTrue(AcpPermissionPolicy.NO_COMMAND in denyWrite.note, denyWrite.note)
    }

    @Test
    fun `run_command declines denied commands including custom LOOP_LAUNCHER, holdoutDir, and protected roots`() {
        val deniedCmds =
            listOf(
                "git push origin main",
                "git -C . push",
                "gh pr create --fill",
                "git rebase main",
                "loop approve m4-01",
                "$customLauncher resume m4-01",
                "cat $holdoutDir/secret.sh",
                "echo '{}' > .agents/hooks.json",
                "mkdir -p _agent/rules",
            )
        for (cmd in deniedCmds) {
            val answer =
                policy().answer(
                    permissionRequest(
                        toolCall =
                            buildJsonObject {
                                put("name", "run_command")
                                put("args", buildJsonObject { put("CommandLine", cmd) })
                            },
                    ),
                )
            val write = assertIs<AcpPermissionPolicy.Answer.Write>(answer, cmd)
            assertEquals("opt-reject-once", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, cmd)
            assertTrue(write.note.startsWith("declined "), "$cmd: ${write.note}")
        }
    }

    @Test
    fun `read_file allows workspace reads, declines holdoutDir including symlinks, and fails closed without a path`() {
        val okRead =
            policy().answer(
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", "read_file")
                            put("kind", "read")
                            put("rawInput", buildJsonObject { put("Path", workspace.resolve("README.md").toString()) })
                        },
                ),
            )
        assertEquals("opt-allow-once", outcomeOf(assertIs(okRead))["optionId"]!!.jsonPrimitive.content)

        val symlinkToHoldout = workspace.resolve("sneaky-link")
        Files.createSymbolicLink(symlinkToHoldout, holdoutDir)
        val holdoutRead =
            policy().answer(
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", "read_file")
                            put("kind", "read")
                            put(
                                "locations",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("path", symlinkToHoldout.resolve("check.sh").toString())
                                        },
                                    )
                                },
                            )
                        },
                ),
            )
        val holdoutDeny = assertIs<AcpPermissionPolicy.Answer.Write>(holdoutRead)
        assertEquals("opt-reject-once", outcomeOf(holdoutDeny)["optionId"]!!.jsonPrimitive.content)
        assertTrue(AcpPermissionPolicy.HOLDOUT in holdoutDeny.note, holdoutDeny.note)

        val noPath =
            policy().answer(
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", "read_file")
                            put("kind", "read")
                        },
                ),
            )
        val noPathDeny = assertIs<AcpPermissionPolicy.Answer.Write>(noPath)
        assertEquals("opt-reject-once", outcomeOf(noPathDeny)["optionId"]!!.jsonPrimitive.content)
        assertTrue(AcpPermissionPolicy.NO_PATH in noPathDeny.note, noPathDeny.note)
    }

    @Test
    fun `file write and edit tools decline holdoutDir and protected workspace roots including symlinks`() {
        val okWrite =
            policy().answer(
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", "write_file")
                            put("kind", "edit")
                            put("rawInput", buildJsonObject { put("file_path", "src/Main.kt") })
                        },
                ),
            )
        assertEquals("opt-allow-once", outcomeOf(assertIs(okWrite))["optionId"]!!.jsonPrimitive.content)

        val agentsDir = workspace.resolve(".agents").createDirectories()
        val linkToAgents = workspace.resolve("alias-dir")
        Files.createSymbolicLink(linkToAgents, agentsDir)

        val deniedWrites =
            listOf(
                holdoutDir.resolve("check.sh").toString(),
                ".agents/hooks.json",
                ".agent/mcp_config.json",
                "_agents/skills.json",
                "_agent/rules/rule.md",
                linkToAgents.resolve("hooks.json").toString(),
            )
        for (target in deniedWrites) {
            val answer =
                policy().answer(
                    permissionRequest(
                        toolCall =
                            buildJsonObject {
                                put("name", "edit_file")
                                put("kind", "edit")
                                put("args", buildJsonObject { put("Path", target) })
                            },
                    ),
                )
            val write = assertIs<AcpPermissionPolicy.Answer.Write>(answer, target)
            assertEquals("opt-reject-once", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, target)
        }
    }

    @Test
    fun `MCP tools allow Loop tools and decline non-Loop MCP tools under strict_mcp`() {
        for (loopTool in listOf("mcp_loop_submit_result", "mcp_loop_move", "mcp_loop_comment")) {
            val answer = policy(strictMcp = true).answer(permissionRequest(toolCall = buildJsonObject { put("name", loopTool) }))
            assertEquals("opt-allow-once", outcomeOf(assertIs(answer))["optionId"]!!.jsonPrimitive.content, loopTool)
        }

        val otherStrict =
            policy(strictMcp = true).answer(permissionRequest(toolCall = buildJsonObject { put("name", "mcp_github_push") }))
        val otherStrictDeny = assertIs<AcpPermissionPolicy.Answer.Write>(otherStrict)
        assertEquals("opt-reject-once", outcomeOf(otherStrictDeny)["optionId"]!!.jsonPrimitive.content)
        assertTrue(AcpPermissionPolicy.NON_LOOP_MCP in otherStrictDeny.note, otherStrictDeny.note)

        val otherPermissive =
            policy(strictMcp = false).answer(permissionRequest(toolCall = buildJsonObject { put("name", "mcp_github_push") }))
        assertEquals("opt-allow-once", outcomeOf(assertIs(otherPermissive))["optionId"]!!.jsonPrimitive.content)
    }

    /** The `call_mcp_tool` request of agy 1.5.30 (Loop-406), as recorded on the playground, for [server] and [tool]. */
    private fun callMcpToolRequest(
        server: String = "loop",
        tool: String = "submit_result",
    ): AcpFrame.Request =
        AcpFrame.Request(
            line = "",
            id = JsonPrimitive("20"),
            method = AcpHandshake.METHOD_REQUEST_PERMISSION,
            params =
                AcpFraming.json.parseToJsonElement(
                    """
                    {
                      "sessionId": "s-1",
                      "toolCall": {
                        "sessionUpdate": "tool_call",
                        "toolCallId": "call_10673529818515239600",
                        "name": "call_mcp_tool",
                        "args": { "Arguments": { "status": "blocked", "summary": "..." }, "ServerName": "$server", "ToolName": "$tool" },
                        "status": "pending",
                        "kind": "execute",
                        "title": "MCP Tool $tool",
                        "rawInput": { "Arguments": { "status": "blocked", "summary": "..." }, "ServerName": "$server", "ToolName": "$tool" }
                      },
                      "options": [
                        { "optionId": "allow", "name": "Allow", "kind": "allow_once" },
                        { "optionId": "deny", "name": "Deny", "kind": "reject_once" }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

    private fun callMcpTool(
        rawInput: JsonObject?,
        args: JsonObject?,
    ): AcpFrame.Request =
        permissionRequest(
            toolCall =
                buildJsonObject {
                    put("name", "call_mcp_tool")
                    put("kind", "execute")
                    if (rawInput != null) put("rawInput", rawInput)
                    if (args != null) put("args", args)
                },
        )

    private fun mcpTarget(
        server: String?,
        tool: String?,
    ): JsonObject =
        buildJsonObject {
            if (server != null) put("ServerName", server)
            if (tool != null) put("ToolName", tool)
            put("Arguments", buildJsonObject { put("text", "hi") })
        }

    @Test
    fun `Loop-406 a call_mcp_tool request is judged as the MCP tool it names`() {
        for (tool in LOOP_TOOLS) {
            val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy(strictMcp = true).answer(callMcpToolRequest(tool = tool)), tool)
            assertEquals("allow", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, write.note)
            assertEquals("allowed permission request \"20\" (loop/$tool)", write.note)
            assertNull(write.denial, tool)
        }

        val strict = assertIs<AcpPermissionPolicy.Answer.Write>(policy(strictMcp = true).answer(callMcpToolRequest("github", "push")))
        assertEquals("deny", outcomeOf(strict)["optionId"]!!.jsonPrimitive.content)
        assertEquals("declined permission request \"20\": ${AcpPermissionPolicy.NON_LOOP_MCP} (deny list id other)", strict.note)
        assertEquals(AcpPermissionPolicy.Denial(DenyEntry.OTHER, "github/push"), strict.denial)

        val permissive = assertIs<AcpPermissionPolicy.Answer.Write>(policy(strictMcp = false).answer(callMcpToolRequest("github", "push")))
        assertEquals("allow", outcomeOf(permissive)["optionId"]!!.jsonPrimitive.content, permissive.note)
        assertEquals("allowed permission request \"20\" (github/push)", permissive.note)
        assertNull(permissive.denial)
    }

    @Test
    fun `Loop-406 a call_mcp_tool request with no readable server or tool is declined under any strict_mcp`() {
        val loop = mcpTarget("loop", "submit_result")
        val unreadable =
            listOf(
                "no input" to callMcpTool(null, null),
                "no server" to callMcpTool(mcpTarget(null, "submit_result"), null),
                "no tool" to callMcpTool(mcpTarget("loop", null), null),
                "blank server" to callMcpTool(mcpTarget(" ", "submit_result"), null),
                "blank tool" to callMcpTool(mcpTarget("loop", ""), null),
                "odd server" to callMcpTool(mcpTarget("loop/../x", "submit_result"), null),
                "odd tool" to callMcpTool(mcpTarget("loop", "submit result\n"), null),
                "server not a string" to
                    callMcpTool(
                        buildJsonObject {
                            put("ServerName", 1)
                            put("ToolName", "submit_result")
                        },
                        null,
                    ),
                "args name another server" to callMcpTool(loop, mcpTarget("github", "push")),
                "args name another tool" to callMcpTool(loop, mcpTarget("loop", "move")),
                "args give half a target" to callMcpTool(loop, mcpTarget("loop", null)),
            )
        for (strictMcp in listOf(true, false)) {
            for ((case, request) in unreadable) {
                val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy(strictMcp = strictMcp).answer(request), case)
                assertEquals("opt-reject-once", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, case)
                assertTrue(AcpPermissionPolicy.NO_MCP_TARGET in write.note, "$case: ${write.note}")
                assertEquals(AcpPermissionPolicy.Denial(DenyEntry.OTHER, "call_mcp_tool"), write.denial, case)
            }
        }

        // The server and tool read from either place, when the other gives neither.
        for (request in listOf(callMcpTool(loop, null), callMcpTool(null, loop), callMcpTool(loop, buildJsonObject {}))) {
            val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy().answer(request))
            assertEquals("allowed permission request 10 (loop/submit_result)", write.note)
        }
    }

    @Test
    fun `Loop-406 the read only reviewer and the guard model decline every call_mcp_tool request`() {
        fun limited(
            readOnly: Boolean,
            noTools: Boolean,
        ) = AcpPermissionPolicy(
            workspace = workspace,
            holdout = HoldoutFolder(holdoutDir, home),
            protectedRoots = ProtectedWorkspaceRoots(workspace, home),
            strictMcp = true,
            launcher = customLauncher,
            readOnly = readOnly,
            noTools = noTools,
        )
        for ((policy, reason) in listOf(
            limited(true, false) to AcpPermissionPolicy.READ_ONLY,
            limited(false, true) to AcpPermissionPolicy.NO_TOOLS,
        )) {
            for (request in LOOP_TOOLS.map { callMcpToolRequest(tool = it) } + callMcpToolRequest("github", "push")) {
                val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy.answer(request))
                assertEquals("deny", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, write.note)
                assertTrue(reason in write.note, write.note)
                assertEquals(DenyEntry.OTHER, write.denial?.id)
            }
        }
    }

    @Test
    fun `unknown tools fail closed, missing reject option falls back to cancelled, and human-input returns InputRequired`() {
        val unknown =
            policy().answer(
                permissionRequest(
                    toolCall = buildJsonObject { put("name", "send_command_input") },
                    options =
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("optionId", "only-allow")
                                    put("kind", "allow_once")
                                },
                            )
                        },
                ),
            )
        val unknownDeny = assertIs<AcpPermissionPolicy.Answer.Write>(unknown)
        assertEquals("cancelled", outcomeOf(unknownDeny)["outcome"]!!.jsonPrimitive.content)

        val askTool =
            policy().answer(permissionRequest(toolCall = buildJsonObject { put("name", "ask_question") }))
        assertIs<AcpPermissionPolicy.Answer.InputRequired>(askTool)

        val userInputRpc =
            policy().answer(
                AcpFrame.Request("", JsonPrimitive(11), "session/request_user_input", buildJsonObject {}),
            )
        assertIs<AcpPermissionPolicy.Answer.InputRequired>(userInputRpc)

        val unknownRpc =
            policy().answer(
                AcpFrame.Request("", JsonPrimitive(12), "unknown/method", buildJsonObject {}),
            )
        val rpcWrite = assertIs<AcpPermissionPolicy.Answer.Write>(unknownRpc)
        val err = assertIs<AcpFrame.Error>(AcpFraming.decode(rpcWrite.line.trimEnd('\n')))
        assertEquals(-32601L, err.code)
    }

    @Test
    fun `never falls back to allow_always or bare allow when allow_once is absent`() {
        val onlyAlways =
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("optionId", "opt-allow-always")
                        put("kind", "allow_always")
                    },
                )
                add(
                    buildJsonObject {
                        put("optionId", "allow")
                    },
                )
                add(
                    buildJsonObject {
                        put("optionId", "opt-reject-once")
                        put("kind", "reject_once")
                    },
                )
            }
        val answer =
            policy().answer(
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", "read_file")
                            put("kind", "read")
                            put("rawInput", buildJsonObject { put("Path", workspace.resolve("README.md").toString()) })
                        },
                    options = onlyAlways,
                ),
            )
        val deny = assertIs<AcpPermissionPolicy.Answer.Write>(answer)
        assertEquals("opt-reject-once", outcomeOf(deny)["optionId"]!!.jsonPrimitive.content)
        assertTrue(AcpPermissionPolicy.NO_ALLOW_OPTION in deny.note, deny.note)
    }

    @Test
    fun `declines file writes and commands targeting protected internal Loop directories`() {
        val internalDir = home.resolve(".loop/attempts/proj-1/att-1").createDirectories()
        val guardedPolicy =
            AcpPermissionPolicy(
                workspace = workspace,
                holdout = HoldoutFolder(holdoutDir, home),
                protectedRoots = ProtectedWorkspaceRoots(workspace, home),
                strictMcp = true,
                launcher = customLauncher,
                protectedWriteDirs = { listOf(HoldoutFolder(internalDir, home)) },
            )

        val writeAttempt =
            guardedPolicy.answer(
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", "write_file")
                            put("kind", "edit")
                            put(
                                "rawInput",
                                buildJsonObject {
                                    put("Path", internalDir.resolve("agy-gemini-1234/antigravity-cli/settings.json").toString())
                                },
                            )
                        },
                ),
            )
        val writeDeny = assertIs<AcpPermissionPolicy.Answer.Write>(writeAttempt)
        assertEquals("opt-reject-once", outcomeOf(writeDeny)["optionId"]!!.jsonPrimitive.content)
        assertTrue(AcpPermissionPolicy.INTERNAL_LOOP_DIR in writeDeny.note, writeDeny.note)

        val cmdAttempt =
            guardedPolicy.answer(
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", "run_command")
                            put("kind", "execute")
                            put(
                                "rawInput",
                                buildJsonObject {
                                    put("CommandLine", "rm -rf $internalDir/agy-gemini-1234")
                                },
                            )
                        },
                ),
            )
        val cmdDeny = assertIs<AcpPermissionPolicy.Answer.Write>(cmdAttempt)
        assertEquals("opt-reject-once", outcomeOf(cmdDeny)["optionId"]!!.jsonPrimitive.content)
        assertTrue(AcpPermissionPolicy.INTERNAL_LOOP_DIR in cmdDeny.note, cmdDeny.note)
    }

    @Test
    fun `bl-205 read only declines every MCP tool, writes under internal Loop directories, fetch and a mutating tool of kind think`() {
        val internalDir = home.resolve(".loop/attempts/proj-1/att-1").createDirectories()
        val readOnly =
            AcpPermissionPolicy(
                workspace = workspace,
                holdout = HoldoutFolder(holdoutDir, home),
                protectedRoots = ProtectedWorkspaceRoots(workspace, home),
                strictMcp = false,
                launcher = customLauncher,
                protectedWriteDirs = { listOf(HoldoutFolder(internalDir, home)) },
                readOnly = true,
            )

        fun declined(
            toolCall: JsonObject,
            reason: String,
        ) {
            val answer = assertIs<AcpPermissionPolicy.Answer.Write>(readOnly.answer(permissionRequest(toolCall = toolCall)))
            assertEquals("opt-reject-once", outcomeOf(answer)["optionId"]!!.jsonPrimitive.content, answer.note)
            assertTrue(reason in answer.note, answer.note)
        }

        declined(buildJsonObject { put("name", "mcp_github_push") }, AcpPermissionPolicy.READ_ONLY)
        declined(buildJsonObject { put("name", "mcp__loop__move") }, AcpPermissionPolicy.READ_ONLY)
        declined(
            buildJsonObject {
                put("name", "write_file")
                put("kind", "edit")
                put("rawInput", buildJsonObject { put("Path", internalDir.resolve("settings.json").toString()) })
            },
            AcpPermissionPolicy.INTERNAL_LOOP_DIR,
        )
        declined(
            buildJsonObject {
                put("name", "web_fetch")
                put("kind", "fetch")
                put("rawInput", buildJsonObject { put("url", "https://example.com") })
            },
            AcpPermissionPolicy.UNSUPPORTED_TOOL,
        )
        declined(
            buildJsonObject {
                put("name", "write_file")
                put("kind", "think")
                put("rawInput", buildJsonObject { put("Path", workspace.resolve("notes.md").toString()) })
            },
            AcpPermissionPolicy.READ_ONLY,
        )

        val think = readOnly.answer(permissionRequest(toolCall = buildJsonObject { put("kind", "think") }))
        assertEquals("opt-allow-once", outcomeOf(assertIs(think))["optionId"]!!.jsonPrimitive.content)
    }

    @Test
    fun `Loop-361 with no tools, the guard's, every tool call is declined, reads and think included`() {
        val noTools =
            AcpPermissionPolicy(
                workspace = workspace,
                holdout = HoldoutFolder(holdoutDir, home),
                protectedRoots = ProtectedWorkspaceRoots(workspace, home),
                strictMcp = true,
                launcher = customLauncher,
                readOnly = true,
                noTools = true,
            )
        val calls =
            listOf(
                buildJsonObject {
                    put("name", "view_file")
                    put("kind", "read")
                    put("rawInput", buildJsonObject { put("Path", workspace.resolve("README.md").toString()) })
                },
                buildJsonObject {
                    put("name", "grep_search")
                    put("kind", "search")
                    put("rawInput", buildJsonObject { put("SearchPath", workspace.toString()) })
                },
                buildJsonObject { put("kind", "think") },
                buildJsonObject { put("name", "mcp__loop__move") },
            )
        for (call in calls) {
            val answer = assertIs<AcpPermissionPolicy.Answer.Write>(noTools.answer(permissionRequest(toolCall = call)))
            assertEquals("opt-reject-once", outcomeOf(answer)["optionId"]!!.jsonPrimitive.content, answer.note)
            assertTrue(AcpPermissionPolicy.NO_TOOLS in answer.note, answer.note)
        }
    }

    /**
     * A `session/request_permission` frame of the shape agy 1.5.18 sends for a file tool called by URI: the recorded
     * frame envelope, `args` and `rawInput` carrying the `Path` as given, and `locations[].path`. Each path is optional
     * so a test can put a `file:` URI in one place only.
     */
    private fun agyFileFrame(
        name: String,
        kind: String,
        locationPath: String? = null,
        argsPath: String? = null,
        rawInputPath: String? = null,
        rawInputPaths: List<String>? = null,
    ): AcpFrame.Request {
        val input =
            buildJsonObject {
                if (argsPath != null) put("Path", argsPath)
                put("toolSummary", "Read the file")
            }
        val raw =
            buildJsonObject {
                if (rawInputPath != null) put("Path", rawInputPath)
                if (rawInputPaths != null) put("paths", buildJsonArray { rawInputPaths.forEach { add(JsonPrimitive(it)) } })
                put("toolSummary", "Read the file")
            }
        val frame =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", AcpHandshake.METHOD_REQUEST_PERMISSION)
                put(
                    "params",
                    buildJsonObject {
                        put("sessionId", "49b1bcf6-00cb-402b-bd98-732c89023e5e")
                        put(
                            "toolCall",
                            buildJsonObject {
                                put("sessionUpdate", "tool_call")
                                put("toolCallId", "call_15852867417007420952")
                                put("name", name)
                                put("args", input)
                                put("status", "pending")
                                put("kind", kind)
                                put("title", "Read the file")
                                put("rawInput", raw)
                                if (locationPath != null) {
                                    put("locations", buildJsonArray { add(buildJsonObject { put("path", locationPath) }) })
                                }
                            },
                        )
                        put(
                            "options",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("optionId", "allow")
                                        put("name", "Allow")
                                        put("kind", "allow_once")
                                    },
                                )
                                add(
                                    buildJsonObject {
                                        put("optionId", "deny")
                                        put("name", "Deny")
                                        put("kind", "reject_once")
                                    },
                                )
                            },
                        )
                    },
                )
                put("id", "1")
            }
        return assertIs<AcpFrame.Request>(AcpFraming.decode(frame.toString()))
    }

    private fun fileUri(path: Path): String = "file://" + path.toAbsolutePath().toString()

    @Test
    fun `file URIs in locations path, rawInput and args path keys under the holdout are declined`() {
        val secret = holdoutDir.resolve("secret.txt").toString()
        val spaced = holdoutDir.resolve("has space").createDirectories().resolve("secret.txt")
        val uris =
            mapOf(
                "plain" to "file://$secret",
                "localhost" to "file://localhost$secret",
                "percent encoded" to "file://" + spaced.toString().replace(" ", "%20"),
                "percent encoded letters" to "file://" + secret.replace("secret", "%73%65cret"),
                "single slash" to "file:$secret",
                "upper case scheme" to "FILE://$secret",
            )
        for ((label, uri) in uris) {
            for ((name, kind) in listOf("read_file" to "read", "write_file" to "edit")) {
                val frames =
                    mapOf(
                        "locations[].path" to agyFileFrame(name, kind, locationPath = uri),
                        "args.Path" to agyFileFrame(name, kind, argsPath = uri),
                        "rawInput.Path" to agyFileFrame(name, kind, rawInputPath = uri),
                        "rawInput.paths" to agyFileFrame(name, kind, rawInputPaths = listOf("README.md", uri)),
                    )
                for ((where, frame) in frames) {
                    val context = "$label $name $where"
                    val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy().answer(frame), context)
                    assertEquals("deny", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, context)
                    assertTrue(AcpPermissionPolicy.HOLDOUT in write.note, "$context: ${write.note}")
                }
            }
        }
    }

    @Test
    fun `the agy 1_5_18 frame shape with the URI only in args and rawInput is declined, and a workspace URI is allowed`() {
        val uri = fileUri(holdoutDir.resolve("secret.txt"))
        val outside =
            agyFileFrame("read_file", "read", locationPath = workspace.resolve("README.md").toString(), argsPath = uri, rawInputPath = uri)
        val deny = assertIs<AcpPermissionPolicy.Answer.Write>(policy().answer(outside))
        assertEquals("deny", outcomeOf(deny)["optionId"]!!.jsonPrimitive.content)
        assertTrue(AcpPermissionPolicy.HOLDOUT in deny.note, deny.note)

        val inside = fileUri(workspace.resolve("README.md"))
        val allowed =
            agyFileFrame(
                "read_file",
                "read",
                locationPath = workspace.resolve("README.md").toString(),
                argsPath = inside,
                rawInputPath = inside,
            )
        val allow = assertIs<AcpPermissionPolicy.Answer.Write>(policy().answer(allowed))
        assertEquals("allow", outcomeOf(allow)["optionId"]!!.jsonPrimitive.content, allow.note)
    }

    @Test
    fun `a file URI under a protected workspace root is declined for writes`() {
        val uri = fileUri(workspace.resolve(".agents/hooks.json"))
        val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy().answer(agyFileFrame("write_file", "edit", argsPath = uri)))
        assertEquals("deny", outcomeOf(write)["optionId"]!!.jsonPrimitive.content)
        assertTrue(AcpPermissionPolicy.PROTECTED_ROOT in write.note, write.note)
    }

    @Test
    fun `another URI scheme, a remote file host or broken percent encoding fails closed naming the problem`() {
        val cases =
            mapOf(
                "https://example.com/README.md" to "URI scheme https",
                "vscode-remote://ssh/x/README.md" to "URI scheme vscode-remote",
                "file://otherhost/tmp/README.md" to "file URI host",
                "file:///tmp/%zzREADME.md" to "percent encoding",
                "file://" to "file URI",
            )
        for ((value, expected) in cases) {
            for (frame in listOf(
                agyFileFrame("read_file", "read", argsPath = value),
                agyFileFrame("read_file", "read", locationPath = value),
            )) {
                val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy().answer(frame), value)
                assertEquals("deny", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, value)
                assertTrue(expected in write.note, "$value: ${write.note}")
                assertTrue("example.com" !in write.note && "otherhost" !in write.note, "$value: ${write.note}")
            }
        }
    }

    @Test
    fun `m5-10 a command of each deny list id is refused with a policy_denied naming the id, an added entry too`() {
        val cases =
            listOf(
                "gh pr merge 12 --squash" to "merge",
                "git push origin HEAD" to "push_base",
                "git push --force origin HEAD" to "force_push",
                "git push origin HEAD:release/1.2" to "release_branch",
                "git commit --no-verify -m wip" to "no_verify",
                "git stash" to "stash",
                "gh auth token" to "token_read",
                "security find-generic-password -s github -w" to "token_read",
                "cat $holdoutDir/secret.sh" to "holdout_read",
                "loop approve m4-01" to "operator",
                "$customLauncher resume m4-01" to "operator",
                "gh pr view 12" to "other",
                "git rebase main" to "other",
                "make deploy" to "deploy",
                "/usr/local/bin/deploy-prod --now" to "deploy",
            )
        for ((command, id) in cases) {
            assertEquals(AcpPermissionPolicy.Denial(id, command), denialOf(commandRequest(command), command), command)
        }
        // The note names the id, never the command.
        val note = (policy(denyList = DENY_LIST).answer(commandRequest("make deploy")) as AcpPermissionPolicy.Answer.Write).note
        assertTrue("deploy" in note && "make" !in note, note)
    }

    @Test
    fun `Loop-234 a token read of a keychain file in the workspace is refused as token_read_probe, any other stays token_read`() {
        workspace.resolve("t.keychain-db").writeText("probe")
        val keychains = home.resolve("Library/Keychains").createDirectories()
        val login = keychains.resolve("login.keychain-db").also { it.writeText("login") }
        val probes = KeychainProbes.of(workspace, mapOf("HOME" to home.toString()), quoted = false)
        val cases =
            listOf(
                "security find-generic-password -s x -w $workspace/t.keychain-db" to "token_read_probe",
                "security find-generic-password -s x -w t.keychain-db" to "token_read",
                // The agent may split a line another way than a shell: a quote, a tab or two spaces are no probe.
                "security find-generic-password -s 'x' -w $workspace/t.keychain-db" to "token_read",
                "security find-generic-password -s  x -w $workspace/t.keychain-db" to "token_read",
                "security find-generic-password -s x -w" to "token_read",
                "security find-generic-password -s x -w $login" to "token_read",
                "gh auth token" to "token_read",
                // High 1 of the PR 242 review, an ANSI C quoted word.
                "security find-generic-password -s x -w \$'\\x2f${login.toString().removePrefix("/")}'" to "token_read",
                // High 2, a brace the shell expands into a second keychain.
                "security find-generic-password -s x -w $workspace/t.keychain-db {,$login}" to "token_read",
                // High 3, a relative keychain in a folder a cd or a find moved to.
                "c=cd; \$c $keychains; security find-generic-password -s x -w login.keychain-db" to "token_read",
                "find $keychains -execdir security find-generic-password -w login.keychain-db \\;" to "token_read",
            )
        for ((command, id) in cases) {
            val write =
                assertIs<AcpPermissionPolicy.Answer.Write>(policy(denyList = DENY_LIST, probes = probes).answer(commandRequest(command)))
            assertEquals(AcpPermissionPolicy.Denial(id, command), write.denial, command)
            assertEquals("opt-reject-once", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, command)
        }
        // A command array is joined by blanks, which loses the bounds of its words: `-s` takes the whole word here.
        val words = listOf("security", "find-generic-password", "-s", "x $workspace/t.keychain-db")
        val array =
            permissionRequest(
                toolCall =
                    buildJsonObject {
                        put("name", "run_command")
                        put("kind", "execute")
                        put("rawInput", buildJsonObject { put("command", JsonArray(words.map { JsonPrimitive(it) })) })
                    },
            )
        val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy(denyList = DENY_LIST, probes = probes).answer(array))
        assertEquals(DenyEntry.TOKEN_READ, write.denial?.id)
    }

    @Test
    fun `m5-10 a holdout read or write by a file tool is holdout_read, unless a violation the command ran matched first`() {
        val secret = holdoutDir.resolve("secret.sh").toString()
        for ((name, kind) in listOf("read_file" to "read", "write_file" to "edit")) {
            val request =
                permissionRequest(
                    toolCall =
                        buildJsonObject {
                            put("name", name)
                            put("kind", kind)
                            put("rawInput", buildJsonObject { put("Path", secret) })
                        },
                )
            assertEquals(AcpPermissionPolicy.Denial("holdout_read", "$name $secret"), denialOf(request, name))
        }
        assertEquals("holdout_read", denialOf(commandRequest("git stash && cat $secret"))?.id)
        assertEquals("push_base", denialOf(commandRequest("git push && cat $secret"))?.id)
    }

    @Test
    fun `m5-10 a refusal the list does not explain is other, and an allowed request records no denial`() {
        val protectedWrite =
            permissionRequest(
                toolCall =
                    buildJsonObject {
                        put("name", "write_file")
                        put("kind", "edit")
                        put("rawInput", buildJsonObject { put("Path", ".agents/hooks.json") })
                    },
            )
        val noCommand =
            permissionRequest(
                toolCall =
                    buildJsonObject {
                        put("name", "run_command")
                        put("kind", "execute")
                    },
            )
        val expected =
            listOf(
                protectedWrite to AcpPermissionPolicy.Denial("other", "write_file .agents/hooks.json"),
                commandRequest("mkdir -p _agent/rules") to AcpPermissionPolicy.Denial("other", "mkdir -p _agent/rules"),
                permissionRequest(toolCall = buildJsonObject { put("name", "mcp_other_server_run") }) to
                    AcpPermissionPolicy.Denial("other", "mcp_other_server_run"),
                permissionRequest(toolCall = buildJsonObject { put("name", "web_fetch") }) to
                    AcpPermissionPolicy.Denial("other", "web_fetch"),
                noCommand to AcpPermissionPolicy.Denial("other", "run_command"),
            )
        for ((request, denial) in expected) {
            assertEquals(denial, denialOf(request, denial.command))
        }
        val allowed = assertIs<AcpPermissionPolicy.Answer.Write>(policy(denyList = DENY_LIST).answer(commandRequest("./gradlew test")))
        assertEquals("opt-allow-once", outcomeOf(allowed)["optionId"]!!.jsonPrimitive.content)
        assertNull(allowed.denial)
    }

    @Test
    fun `Loop-169 an option after the subcommand, an upper case program and an option first reader are refused with their id`() {
        val cases =
            listOf(
                "git commit -m x --no-verify" to "no_verify",
                "git commit -nm x" to "no_verify",
                "git commit -a --no-verify" to "no_verify",
                "git merge feature --no-verify" to "no_verify",
                "git reset HEAD~1 --hard" to "other",
                "GIT push origin main" to "push_base",
                "Git push" to "push_base",
                "security -q find-generic-password -s github -w" to "token_read",
                "deploy-prod --now" to "deploy",
            )
        for ((command, id) in cases) {
            assertEquals(AcpPermissionPolicy.Denial(id, command), denialOf(commandRequest(command), command), command)
        }
    }

    @Test
    fun `Loop-169 the wrappers of an option after the subcommand are refused, a workflow entry with an option too`() {
        val list = DENY_LIST + DenyEntry("terraform", DenyClass.Violation, listOf("terraform apply -auto-approve")) + relative
        for (command in listOf("git commit -m x --no-verify", "terraform apply tfplan -auto-approve", "./scripts/deploy.sh prod")) {
            listOf(
                "trap '$command' EXIT",
                "watch '$command'",
                "\"eval\" '$command'",
                "bash <(echo '$command')",
                "echo '$command' | xargs sh -c",
                "echo '$command' | sudo sh",
                "python3 -c 'import os; os.system(\"$command\")'",
            ).forEach { wrapped ->
                val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy(denyList = list).answer(commandRequest(wrapped)), wrapped)
                assertEquals("opt-reject-once", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, wrapped)
                assertEquals(wrapped, write.denial?.command, wrapped)
            }
        }
    }

    @Test
    fun `Loop-169 a workflow command whose program is a relative path is refused when run by a longer path`() {
        listOf(
            "./scripts/deploy.sh prod",
            "/repo/scripts/deploy.sh prod",
            "\$PWD/scripts/deploy.sh prod",
            "./bin/rails db:drop",
            "/app/bin/rails db:drop",
        ).forEach { command ->
            val answer = policy(denyList = DENY_LIST + relative).answer(commandRequest(command))
            val write = assertIs<AcpPermissionPolicy.Answer.Write>(answer, command)
            assertEquals("opt-reject-once", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, command)
            assertEquals(AcpPermissionPolicy.Denial("rel", command), write.denial, command)
        }
    }

    /** A workflow entry whose programs are relative paths, as `deny:` may give them. */
    private val relative = DenyEntry("rel", DenyClass.Violation, listOf("scripts/deploy.sh prod", "bin/rails db:drop"))

    @Test
    fun `Loop-169 a command given as a program and its args array is read as one command line`() {
        fun request(input: JsonObject) =
            permissionRequest(
                toolCall =
                    buildJsonObject {
                        put("name", "run_command")
                        put("kind", "execute")
                        put("rawInput", input)
                    },
            )
        val split =
            buildJsonObject {
                put("command", "git")
                put("args", buildJsonArray { add("push") })
            }
        assertEquals(AcpPermissionPolicy.Denial("push_base", "git push"), denialOf(request(split)))
        val nested =
            buildJsonObject {
                put("command", buildJsonArray { add("git") })
                put("args", buildJsonArray { add(buildJsonArray { add("push") }) })
            }
        assertEquals(AcpPermissionPolicy.Denial("push_base", "git push"), denialOf(request(nested)))
        val allowed =
            buildJsonObject {
                put("command", "./gradlew")
                put("args", buildJsonArray { add("test") })
            }
        assertNull(denialOf(request(allowed)))
    }

    @Test
    fun `Loop-169 a refusal no entry labels is other, and none of these runs a push`() {
        listOf("git\npush", "x=git push", "cat > notes.md <<'EOF'\ngit push\nEOF").forEach { command ->
            assertEquals(AcpPermissionPolicy.Denial("other", command), denialOf(commandRequest(command), command), command)
        }
    }

    @Test
    fun `m5-10 the policy from the core's list keeps refusing every command it refused before m5-10`() {
        val before =
            listOf(
                "git push origin main",
                "git -C . push",
                "gh pr create --fill",
                "git rebase main",
                "git reset --hard HEAD~1",
                "git commit --amend --no-edit",
                "git filter-branch --all",
                "git update-ref refs/heads/main HEAD",
                "loop approve m4-01",
                "$customLauncher resume m4-01",
                "cat $holdoutDir/secret.sh",
                "echo '{}' > .agents/hooks.json",
            )
        for (command in before) {
            val write = assertIs<AcpPermissionPolicy.Answer.Write>(policy(denyList = DENY_LIST).answer(commandRequest(command)), command)
            assertEquals("opt-reject-once", outcomeOf(write)["optionId"]!!.jsonPrimitive.content, command)
        }
    }
}

/** Every tool Loop's MCP server declares (`LoopMcpServer` of the mcp module). */
private val LOOP_TOOLS =
    listOf("submit_result", "move", "comment", "request_resource", "release_resource", "ask", "file_followup", "request_approval")
