package loop.runner.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import loop.api.DenyClass
import loop.api.DenyEntry
import loop.runner.process.DeniedCommands
import loop.runner.process.DenyMatcher
import loop.runner.process.HoldoutFolder
import loop.runner.process.KeychainProbes
import loop.runner.process.ProtectedWorkspaceRoots
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale

/**
 * Fail-closed handler for agent-initiated JSON-RPC requests in ACP sessions (`session/request_permission`,
 * human-input prompts, and unsupported methods).
 *
 * Uses the shared matchers from `plugins/runner-process` ([DenyMatcher], [HoldoutFolder], and
 * [ProtectedWorkspaceRoots]). This is a guardrail, not an OS sandbox.
 *
 * Commands are refused from the deny list the core hands the runner (m5-10, `denyList`), the built in entries and
 * those `deny:` adds; the shared [DeniedCommands] list when the runner is built without it. Every refused permission
 * request carries a [Denial] naming the entry it matched, or [DenyEntry.OTHER], for its `policy_denied` event.
 *
 * With [readOnly], the mode of the Gemini merge risk reviewer (bl-205), every command, write, edit, delete, move and MCP
 * tool is declined, with [READ_ONLY] when no other rule refuses it first; reads and searches keep their rules, so only
 * the holdout folder is refused to them.
 *
 * With [noTools], the mode of the guard model (Loop-361), which reads only its prompt, every tool call is declined with
 * [NO_TOOLS], reads, searches and `think` included; only a request for human input still ends the turn.
 */
internal class AcpPermissionPolicy(
    private val workspace: Path,
    private val holdout: HoldoutFolder?,
    private val protectedRoots: ProtectedWorkspaceRoots,
    private val strictMcp: Boolean,
    private val launcher: String? = null,
    /** Internal Loop directories (isolated `--gemini-dir`, attempt folder) that the agent must never modify. */
    private val protectedWriteDirs: () -> List<HoldoutFolder> = { emptyList() },
    private val readOnly: Boolean = false,
    denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
    /**
     * The attempt's probe keychains (Loop-234), read only for a command given as one string, as its shell reads it, when
     * the request is answered; null for none.
     */
    private val probes: KeychainProbes? = null,
    private val noTools: Boolean = false,
) {
    private val matcher = DenyMatcher(denyList)

    /** The ids of the violation entries of the deny list, which name a refused command first. */
    private val violations: Set<String> = denyList.filter { it.denyClass == DenyClass.Violation }.map { it.id }.toSet()

    sealed interface Answer {
        /**
         * Send [line] to the agent stdin and log [note] as a `loop:` stderr line (never quoting request data). [denial]
         * is set when [line] refuses a permission request, for its `policy_denied` event.
         */
        data class Write(
            val line: String,
            val note: String,
            val denial: Denial? = null,
        ) : Answer

        /** Do not answer; kill the session and end the turn at once with [loop.api.RunnerEvent.TurnInputRequired]. */
        data class InputRequired(
            val reason: String,
        ) : Answer
    }

    /**
     * A refused permission request (m5-10): [id] is the deny list entry it matched, [DenyEntry.OTHER] when none did.
     * [command] is the call as the agent wrote it, a command's text, else the tool's name with the paths it was given.
     */
    data class Denial(
        val id: String,
        val command: String,
    )

    /** Evaluates one agent-initiated [request]. */
    fun answer(request: AcpFrame.Request): Answer {
        val method = request.method
        if (isHumanInputMethod(method)) {
            return Answer.InputRequired(method)
        }
        if (method != AcpHandshake.METHOD_REQUEST_PERMISSION) {
            return Answer.Write(
                line = AcpFraming.errorResponse(request.id, METHOD_NOT_FOUND, "unsupported client method: $method"),
                note = "rejected unsupported server request $method (${request.id})",
            )
        }

        val params = request.params as? JsonObject
        if (params == null) {
            return decline(request.id, null, Refusal(UNREADABLE), method)
        }
        val toolCall = params["toolCall"] as? JsonObject
        if (toolCall == null) {
            return decline(request.id, params, Refusal(UNREADABLE), method)
        }

        val name = extractToolName(toolCall)?.lowercase(Locale.ROOT)
        val kind = toolCall.string("kind")?.lowercase(Locale.ROOT)
        if (name != null && name in HUMAN_INPUT_TOOLS) {
            return Answer.InputRequired("human input requested by tool $name")
        }

        val args = toolCall["args"] as? JsonObject
        val rawInput = toolCall["rawInput"] as? JsonObject
        // agy 1.5.30 asks for any MCP tool as `call_mcp_tool`, naming the server and tool in its input (Loop-406).
        val mcpCall = name == CALL_MCP_TOOL
        val target = if (mcpCall) mcpTargetOf(rawInput, args) else null
        val label = target?.let { "${it.server}/${it.tool}" } ?: name ?: kind ?: "tool"

        val refusal =
            try {
                val locations = extractLocationPaths(toolCall["locations"])
                val cwd = extractCwd(rawInput, args)
                when {
                    noTools -> Refusal(NO_TOOLS)
                    // Before the kind, since agy gives this request the kind `execute`.
                    mcpCall ->
                        when {
                            readOnly -> Refusal(READ_ONLY)
                            target == null -> Refusal(NO_MCP_TARGET)
                            else -> evaluateMcpServer(target.server)?.let(::Refusal)
                        }
                    isMcpTool(name) -> (if (readOnly) READ_ONLY else evaluateMcp(name!!))?.let(::Refusal)
                    isCommandTool(name, kind) -> evaluateCommand(rawInput, args, locations, cwd) ?: Refusal(READ_ONLY).takeIf { readOnly }
                    isWriteTool(name, kind) -> evaluateFileWrite(rawInput, args, locations, cwd) ?: Refusal(READ_ONLY).takeIf { readOnly }
                    isReadTool(name, kind) -> evaluateFileRead(rawInput, args, locations, cwd)
                    kind == "think" -> null
                    else -> Refusal(UNSUPPORTED_TOOL)
                }
            } catch (e: UnreadablePath) {
                Refusal(e.reason)
            }

        val called = calledAs(label, name, kind, toolCall, rawInput, args)
        return if (refusal == null) {
            allow(request.id, params, label, called)
        } else {
            decline(request.id, params, refusal, called)
        }
    }

    /** Why a request is refused, and the deny list [id] its `policy_denied` event names. */
    private class Refusal(
        val reason: String,
        val id: String = DenyEntry.OTHER,
    )

    private fun evaluateMcp(name: String): String? {
        if (name.startsWith("mcp_loop_") || name.startsWith("mcp__loop__")) return null
        return if (strictMcp) NON_LOOP_MCP else null
    }

    /** The rule of [evaluateMcp] for a tool of the MCP server [server], named by a `call_mcp_tool` request (Loop-406). */
    private fun evaluateMcpServer(server: String): String? = if (server == AcpMcpConfig.SERVER || !strictMcp) null else NON_LOOP_MCP

    /** The MCP server and tool a `call_mcp_tool` request names (Loop-406). */
    private data class McpTarget(
        val server: String,
        val tool: String,
    )

    /**
     * The server and tool a `call_mcp_tool` request names by `ServerName` and `ToolName` in [rawInput] and [args], or
     * null when the rules cannot read them: neither names one, one names half of it or a name that is not a plain word,
     * or the two name different ones. An object naming neither is left out.
     */
    private fun mcpTargetOf(
        rawInput: JsonObject?,
        args: JsonObject?,
    ): McpTarget? {
        val named = listOfNotNull(rawInput, args).filter { SERVER_NAME in it || TOOL_NAME in it }
        if (named.isEmpty()) return null
        val targets =
            named.map { obj ->
                val server = obj.string(SERVER_NAME)?.takeIf { MCP_WORD.matches(it) } ?: return null
                val tool = obj.string(TOOL_NAME)?.takeIf { MCP_WORD.matches(it) } ?: return null
                McpTarget(server, tool)
            }
        return targets.distinct().singleOrNull()
    }

    private fun evaluateCommand(
        rawInput: JsonObject?,
        args: JsonObject?,
        locations: List<String>,
        cwd: Path,
    ): Refusal? {
        val commands = commandsOf(rawInput, args)
        if (commands.isEmpty()) return Refusal(NO_COMMAND)
        val internalDirs = protectedWriteDirs()
        val touchesHoldout = holdout != null && (commands.any { holdout.names(it, cwd) } || locations.any { holdout.covers(it, cwd) })
        val reason =
            when {
                // Either reading may catch what the other misses, as on Codex (Loop-169).
                commands.any { matcher.idOf(it, launcher) != null || matcher.isDenied(it, launcher) } -> DENIED_COMMAND
                touchesHoldout -> HOLDOUT
                commands.any { protectedRoots.names(it, cwd) } || locations.any { protectedRoots.covers(it, cwd) } -> PROTECTED_ROOT
                internalDirs.any { dir ->
                    commands.any { dir.names(it, cwd) } || locations.any { dir.covers(it, cwd) }
                } -> INTERNAL_LOOP_DIR
                else -> return null
            }
        // A command array or an `args` array is joined by blanks, which loses the bounds of its words, so it is no probe.
        val probes = probes.takeIf { commands.size == 1 && stringsOnly(rawInput) && stringsOnly(args) }
        return Refusal(reason, commandId(commands, touchesHoldout, probes))
    }

    /**
     * The deny list id of refused [commands], as the Claude Code runner names a denial (m5-08): a violation entry one of
     * them matched ([DenyMatcher.idOf]), else [DenyEntry.HOLDOUT_READ] when they [touchHoldout], else the evidence entry
     * one matched, else [DenyEntry.OTHER]. With the attempt's [probes], a probe keychain read is `token_read_probe`
     * (Loop-234).
     */
    private fun commandId(
        commands: List<String>,
        touchHoldout: Boolean,
        probes: KeychainProbes?,
    ): String {
        val listed = commands.mapNotNull { matcher.idOf(it, launcher, probes) }
        return listed.firstOrNull { it in violations }
            ?: DenyEntry.HOLDOUT_READ.takeIf { touchHoldout }
            ?: listed.firstOrNull()
            ?: DenyEntry.OTHER
    }

    private fun evaluateFileWrite(
        rawInput: JsonObject?,
        args: JsonObject?,
        locations: List<String>,
        cwd: Path,
    ): Refusal? {
        val paths = (locations + extractInputPaths(rawInput) + extractInputPaths(args)).distinct()
        if (paths.isEmpty()) return Refusal(NO_PATH)
        val internalDirs = protectedWriteDirs()
        return when {
            holdout != null && paths.any { holdout.covers(it, cwd) } -> Refusal(HOLDOUT, DenyEntry.HOLDOUT_READ)
            paths.any { protectedRoots.covers(it, cwd) } -> Refusal(PROTECTED_ROOT)
            internalDirs.any { dir -> paths.any { dir.covers(it, cwd) } } -> Refusal(INTERNAL_LOOP_DIR)
            else -> null
        }
    }

    private fun evaluateFileRead(
        rawInput: JsonObject?,
        args: JsonObject?,
        locations: List<String>,
        cwd: Path,
    ): Refusal? {
        val paths = (locations + extractInputPaths(rawInput) + extractInputPaths(args)).distinct()
        if (paths.isEmpty()) return Refusal(NO_PATH)
        return if (holdout != null && paths.any { holdout.covers(it, cwd) }) Refusal(HOLDOUT, DenyEntry.HOLDOUT_READ) else null
    }

    /**
     * The call as the agent wrote it, for a `policy_denied` event: a command tool's text (each distinct command of
     * `rawInput` and `args`, one per line), a file tool's [label] with every path it names, else the [label] alone. A path
     * the rules cannot read is left out.
     */
    private fun calledAs(
        label: String,
        name: String?,
        kind: String?,
        toolCall: JsonObject,
        rawInput: JsonObject?,
        args: JsonObject?,
    ): String =
        when {
            isMcpTool(name) || name == CALL_MCP_TOOL -> label
            isCommandTool(name, kind) -> commandsOf(rawInput, args).joinToString("\n").ifEmpty { label }
            isWriteTool(name, kind) || isReadTool(name, kind) -> {
                val paths =
                    try {
                        (extractLocationPaths(toolCall["locations"]) + extractInputPaths(rawInput) + extractInputPaths(args)).distinct()
                    } catch (e: UnreadablePath) {
                        emptyList()
                    }
                (listOf(label) + paths).joinToString(" ")
            }
            else -> label
        }

    private fun allow(
        id: JsonElement,
        params: JsonObject,
        label: String,
        called: String,
    ): Answer.Write {
        val optionId = selectAllowOptionId(params["options"])
        if (optionId == null) {
            return decline(id, params, Refusal(NO_ALLOW_OPTION), called)
        }
        return Answer.Write(
            line = selectedResponse(id, optionId),
            note = "allowed permission request $id ($label)",
        )
    }

    /** The refusal of request [id] for [refusal], with its [Denial] of the call [called] (m5-10). */
    private fun decline(
        id: JsonElement,
        params: JsonObject?,
        refusal: Refusal,
        called: String,
    ): Answer.Write {
        val rejectOptionId = selectRejectOptionId(params?.get("options"))
        val line =
            if (rejectOptionId != null) {
                selectedResponse(id, rejectOptionId)
            } else {
                cancelledResponse(id)
            }
        return Answer.Write(
            line = line,
            note = "declined permission request $id: ${refusal.reason} (deny list id ${refusal.id})",
            denial = Denial(refusal.id, called),
        )
    }

    private fun selectedResponse(
        id: JsonElement,
        optionId: String,
    ): String =
        AcpFraming.response(
            id = id,
            result =
                buildJsonObject {
                    put(
                        "outcome",
                        buildJsonObject {
                            put("outcome", "selected")
                            put("optionId", optionId)
                        },
                    )
                },
        )

    private fun cancelledResponse(id: JsonElement): String =
        AcpFraming.response(
            id = id,
            result =
                buildJsonObject {
                    put(
                        "outcome",
                        buildJsonObject {
                            put("outcome", "cancelled")
                        },
                    )
                },
        )

    private fun selectAllowOptionId(optionsElement: JsonElement?): String? {
        val options = (optionsElement as? JsonArray)?.filterIsInstance<JsonObject>()
        if (options.isNullOrEmpty()) return DEFAULT_ALLOW_OPTION
        // Only accept allow_once so later calls of the same tool class never bypass Loop's policy.
        options.firstOrNull { it.string("kind") == "allow_once" }?.string("optionId")?.let { return it }
        return options
            .firstOrNull { it.string("kind") == null && it.string("optionId") == "allow_once" }
            ?.string("optionId")
    }

    private fun selectRejectOptionId(optionsElement: JsonElement?): String? {
        val options = (optionsElement as? JsonArray)?.filterIsInstance<JsonObject>() ?: return null
        options.firstOrNull { it.string("kind") == "reject_once" }?.string("optionId")?.let { return it }
        options.firstOrNull { it.string("optionId") == "reject_once" }?.string("optionId")?.let { return it }
        options.firstOrNull { it.string("optionId") in setOf("reject", "deny") }?.string("optionId")?.let { return it }
        return options.firstOrNull { it.string("kind")?.startsWith("reject") == true }?.string("optionId")
    }

    private fun extractToolName(toolCall: JsonObject): String? {
        toolCall.string("name")?.takeIf { it.isNotBlank() }?.let { return it }
        val meta = toolCall["_meta"] as? JsonObject
        return meta?.string("name")?.takeIf { it.isNotBlank() }
    }

    /** True when [obj] gives its command as a string only: no array under a command key and no `args` (Loop-234). */
    private fun stringsOnly(obj: JsonObject?): Boolean = obj == null || (ARGS !in obj && COMMAND_KEYS.none { obj[it] is JsonArray })

    /** The distinct commands a command tool names in [rawInput] and [args]. */
    private fun commandsOf(
        rawInput: JsonObject?,
        args: JsonObject?,
    ): List<String> = (extractCommands(rawInput) + extractCommands(args)).distinct()

    /**
     * The commands [obj] names, one per command key: a string as written, an array as its words joined by blanks, and
     * either one followed by the words of an `args` array beside it (Loop-169), so `{"command": "git", "args":
     * ["push"]}` is `git push`. A nested array gives its words in place.
     */
    private fun extractCommands(obj: JsonObject?): List<String> {
        if (obj == null) return emptyList()
        val args = wordsOf(obj[ARGS])
        val result = mutableListOf<String>()
        for (key in COMMAND_KEYS) {
            val words =
                when (val value = obj[key]) {
                    is JsonPrimitive -> listOfNotNull(value.takeIf { it.isString }?.contentOrNull)
                    is JsonArray -> wordsOf(value)
                    else -> continue
                }
            val joined = (words + args).joinToString(" ").trim()
            if (words.any { it.isNotBlank() } && joined.isNotEmpty()) result += joined
        }
        return result
    }

    /** The strings of [element], a string or an array of them at any depth, in order; nothing for any other value. */
    private fun wordsOf(element: JsonElement?): List<String> =
        when (element) {
            is JsonArray -> element.flatMap(::wordsOf)
            is JsonPrimitive -> listOfNotNull(element.takeIf { it.isString }?.contentOrNull)
            else -> emptyList()
        }

    private fun extractLocationPaths(element: JsonElement?): List<String> =
        (element as? JsonArray)
            .orEmpty()
            .filterIsInstance<JsonObject>()
            .flatMap { loc ->
                listOfNotNull(
                    loc.string("path")?.takeIf { it.isNotBlank() },
                    loc.string("uri")?.takeIf { it.isNotBlank() },
                ).map(::normalizePath)
            }

    private fun extractInputPaths(obj: JsonObject?): List<String> {
        if (obj == null) return emptyList()
        val paths = mutableListOf<String>()
        for (key in PATH_KEYS) {
            when (val value = obj[key]) {
                is JsonPrimitive ->
                    value
                        .takeIf { it.isString }
                        ?.contentOrNull
                        ?.takeIf { it.isNotBlank() }
                        ?.let { paths += normalizePath(it) }
                is JsonArray ->
                    value.forEach { item ->
                        (item as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.contentOrNull
                            ?.takeIf { it.isNotBlank() }
                            ?.let { paths += normalizePath(it) }
                    }
                else -> Unit
            }
        }
        return paths
    }

    private fun extractCwd(
        rawInput: JsonObject?,
        args: JsonObject?,
    ): Path {
        val given =
            CWD_KEYS.firstNotNullOfOrNull { key -> rawInput?.string(key)?.takeIf { it.isNotBlank() } }
                ?: CWD_KEYS.firstNotNullOfOrNull { key -> args?.string(key)?.takeIf { it.isNotBlank() } }
                ?: return workspace
        val raw = normalizePath(given)
        return try {
            val path = Path.of(raw)
            if (path.isAbsolute) path else workspace.resolve(path)
        } catch (e: InvalidPathException) {
            workspace
        }
    }

    private fun isHumanInputMethod(method: String): Boolean {
        val lower = method.lowercase(Locale.ROOT)
        return lower in HUMAN_INPUT_METHODS ||
            "request_user_input" in lower ||
            "requestuserinput" in lower ||
            "ask_user" in lower ||
            "askuser" in lower
    }

    private fun isMcpTool(name: String?): Boolean = name != null && (name.startsWith("mcp_") || name.startsWith("mcp__"))

    private fun isCommandTool(
        name: String?,
        kind: String?,
    ): Boolean = name in COMMAND_TOOLS || kind == "execute"

    private fun isWriteTool(
        name: String?,
        kind: String?,
    ): Boolean = name in WRITE_TOOLS || kind in WRITE_KINDS

    private fun isReadTool(
        name: String?,
        kind: String?,
    ): Boolean = name in READ_TOOLS || kind in READ_KINDS

    /** Thrown by [normalizePath] for a path value the rules cannot read; the request is declined with [reason]. */
    private class UnreadablePath(
        val reason: String,
    ) : Exception(reason)

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

    companion object {
        private const val METHOD_NOT_FOUND = -32601L
        private const val DEFAULT_ALLOW_OPTION = "allow_once"

        private val COMMAND_TOOLS = setOf("run_command", "bash", "shell", "execute_command", "terminal")
        private val WRITE_TOOLS =
            setOf(
                "write_file",
                "edit_file",
                "replace",
                "multi_edit",
                "delete_file",
                "move_file",
                "create_file",
                "patch_file",
                "apply_patch",
                "write_to_file",
                "replace_file_content",
                "multi_replace_file_content",
            )
        private val READ_TOOLS =
            setOf(
                "read_file",
                "view_file",
                "list_dir",
                "find_by_name",
                "grep_search",
                "glob",
                "search_files",
                "read_many_files",
                "list_files",
            )
        private val WRITE_KINDS = setOf("edit", "delete", "move")
        private val READ_KINDS = setOf("read", "search")

        private val HUMAN_INPUT_METHODS = setOf("session/request_user_input", "user/input", "elicitation/create")
        private val HUMAN_INPUT_TOOLS = setOf("ask_question", "ask_user", "ask_user_question", "request_user_input")

        /** The tool name agy 1.5.30 asks for an MCP tool by, with the server and tool in its input (Loop-406). */
        private const val CALL_MCP_TOOL = "call_mcp_tool"
        private const val SERVER_NAME = "ServerName"
        private const val TOOL_NAME = "ToolName"

        /** A server or tool name the rules read: letters, digits, `_`, `-` and `.`, so a note never quotes odd text. */
        private val MCP_WORD = Regex("""[A-Za-z0-9_.-]{1,128}""")

        private val COMMAND_KEYS = listOf("CommandLine", "commandLine", "command", "cmd")

        /** The key of the arguments a command key's program takes, read after it (Loop-169). */
        private const val ARGS = "args"
        private val CWD_KEYS = listOf("Cwd", "cwd", "workingDirectory", "workdir")
        private val PATH_KEYS =
            listOf(
                "Path",
                "path",
                "file_path",
                "filePath",
                "TargetFile",
                "target_file",
                "Destination",
                "destination",
                "Source",
                "source",
                "DirectoryPath",
                "directory_path",
                "SearchPath",
                "search_path",
                "SearchDirectory",
                "dir",
                "directory",
                "root",
                "paths",
            )

        /** A URI scheme of two letters or more, so a Windows drive letter or `README.md:10` is never read as one. */
        private val URI_SCHEME = Regex("""^([A-Za-z][A-Za-z0-9+.-]+):/""")
        private val FILE_SCHEME = Regex("""^(file):""", RegexOption.IGNORE_CASE)

        /**
         * The path [raw] names, read the same way wherever the request carries it (`locations[].path`,
         * `locations[].uri`, a `rawInput` or `args` path key, a working directory key). A `file:` URI (`file:///x`,
         * `file://localhost/x`, `file:/x`, any case of the scheme) becomes its absolute path with percent encoding
         * decoded. Any other URI scheme, a `file:` URI naming another host, no path or broken percent encoding throws
         * [UnreadablePath], so the request is declined and never read as a workspace relative path. A plain path is
         * returned unchanged.
         */
        private fun normalizePath(raw: String): String {
            val scheme = (FILE_SCHEME.find(raw) ?: URI_SCHEME.find(raw))?.groupValues?.get(1) ?: return raw
            if (!scheme.equals("file", ignoreCase = true)) {
                val safe = scheme.lowercase(Locale.ROOT)
                throw UnreadablePath("it names a path by the URI scheme $safe, which the rules do not read")
            }
            val rest = raw.substring(scheme.length + 1)
            val encodedPath =
                if (rest.startsWith("//")) {
                    val afterSlashes = rest.substring(2)
                    val slash = afterSlashes.indexOf('/')
                    val host = if (slash < 0) afterSlashes else afterSlashes.substring(0, slash)
                    if (host.isNotEmpty() && !host.equals("localhost", ignoreCase = true)) {
                        throw UnreadablePath("it names a file URI host other than localhost, which the rules do not read")
                    }
                    if (slash < 0) throw UnreadablePath("it names a file URI with no path")
                    afterSlashes.substring(slash)
                } else {
                    rest
                }
            val decoded = percentDecode(encodedPath) ?: throw UnreadablePath("it names a file URI with broken percent encoding")
            if (!decoded.startsWith("/") || '\u0000' in decoded) throw UnreadablePath("it names a file URI with no absolute path")
            return decoded
        }

        /** Decodes `%XX` escapes as UTF-8 bytes, or null when an escape is broken or the bytes are not UTF-8. */
        private fun percentDecode(text: String): String? {
            if ('%' !in text) return text
            val bytes = ByteArrayOutputStream()
            var i = 0
            while (i < text.length) {
                if (text[i] == '%') {
                    if (i + 2 >= text.length) return null
                    val hi = Character.digit(text[i + 1], 16)
                    val lo = Character.digit(text[i + 2], 16)
                    if (hi < 0 || lo < 0) return null
                    bytes.write(hi * 16 + lo)
                    i += 3
                } else {
                    val next = text.indexOf('%', i).let { if (it < 0) text.length else it }
                    bytes.write(text.substring(i, next).toByteArray(Charsets.UTF_8))
                    i = next
                }
            }
            val decoder =
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
            return try {
                decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
            } catch (e: CharacterCodingException) {
                null
            }
        }

        const val UNREADABLE: String = "its params are not the shape the rule reads"
        const val NO_COMMAND: String = "it has no command, so the rules cannot read what would run"
        const val NO_PATH: String = "it has no path, so the rules cannot read what it touches"
        const val DENIED_COMMAND: String = "it runs a command of the deny list"
        const val HOLDOUT: String = "it touches the holdout folder"
        const val PROTECTED_ROOT: String = "it targets a protected workspace customization root"
        const val INTERNAL_LOOP_DIR: String = "it targets an internal Loop config or attempt directory"
        const val NON_LOOP_MCP: String = "strict_mcp declines non-Loop MCP tools"
        const val NO_MCP_TARGET: String = "it names no MCP server and tool the rules can read"
        const val UNSUPPORTED_TOOL: String = "the tool is not allowed by Loop's fail-closed permission policy"
        const val NO_ALLOW_OPTION: String = "no allow option was offered"
        const val READ_ONLY: String = "the merge risk reviewer runs read only"
        const val NO_TOOLS: String = "the guard model reads only its prompt, so it has no tool"
    }
}
