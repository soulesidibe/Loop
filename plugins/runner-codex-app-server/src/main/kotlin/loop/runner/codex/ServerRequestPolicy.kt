package loop.runner.codex

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import loop.api.DenyClass
import loop.api.DenyEntry
import loop.runner.codex.protocol.CodexJson
import loop.runner.codex.protocol.JSONRPCError
import loop.runner.codex.protocol.JSONRPCErrorError
import loop.runner.codex.protocol.JSONRPCResponse
import loop.runner.process.DeniedCommands
import loop.runner.process.DenyMatcher
import loop.runner.process.HoldoutFolder
import loop.runner.process.KeychainProbes
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * How the Codex runner answers the requests the app server sends during a turn (m3-20, spec 10.5, 17.5 items 10 to
 * 12): each one at once, by rule, so no request leaves a turn stalled. The thread asks for approvals with the policy
 * `untrusted`, see [StartupHandshake.APPROVAL_POLICY], and every request is answered whatever thread or turn it names,
 * so a subagent's requests follow the same rules.
 *
 * - `item/commandExecution/requestApproval`: `decline` when its `kind` is set to anything but `command`, the schema's
 *   default, since input written to a running shell (`writeStdin`) or a human checkpoint (`humanCommand`) is not a
 *   command the rules can read; when it has no `command` text, the parsed `commandActions` being for display only;
 *   when the command holds a command of [denyList] or names the [holdout] folder, by its text or by the path of a
 *   parsed action. Else `accept`. `decline` lets the agent go on.
 * - `item/fileChange/requestApproval`: `decline` when a change of the item, its path or the path it moves to, or the
 *   root it asks to be granted, lies under the [holdout] folder, or when no change of the item was seen; else
 *   `accept`. A request names only its item, so the changes come from the item's `item/started` notification and
 *   `item/fileChange/patchUpdated`, which [observe] reads.
 * - `execCommandApproval` and `applyPatchApproval`, the older forms, follow the same rules with `approved`, or `denied`
 *   with a `rejection` text that gives the reason, which the pinned schema requires. An empty command is denied.
 * - `item/permissions/requestApproval`: granted nothing. `mcpServer/elicitation/request`: declined.
 * - `item/tool/requestUserInput`: not answered; the turn ends with `turn_input_required` (story 41), see
 *   [Answer.InputRequired].
 * - `item/tool/call`: a call of one of [tools], the client tools the thread declared (m3-22), with an object as its
 *   arguments is [Answer.CallTool], which the runner runs through `loop tool mcp`. Any other call, to a tool Loop does
 *   not declare, namespaced, or with arguments that are not an object, gets a failure result, `success: false` with a
 *   text naming the tool, and the turn goes on.
 * - Any other request: a JSON-RPC error, method not found, and the turn goes on.
 *
 * A request whose params do not have the shape its rule reads is declined or refused, never accepted.
 *
 * With [readOnly], the merge risk reviewer's posture (bl-214), every command and file change approval, in both forms, is
 * declined: when no rule above refuses it, with the reason that the reviewer runs read only. An accepted command would
 * run outside the read-only sandbox.
 *
 * The deny list (m5-09): [denyList] is the list the core hands the runner, built in entries and those `deny:` adds,
 * the shared [DeniedCommands] list when the runner is built without it. Its commands are matched by a [DenyMatcher],
 * as whole words anywhere in a command's text, its operator commands also through the attempt's [launcher] path. Each
 * declined command or file change approval, in both forms, carries a [Denial] for its `policy_denied` event. A
 * command Codex holds as known safe never comes as a request, so a holdout read by one is not refused here (bl-134).
 */
internal class ServerRequestPolicy(
    private val workspace: Path,
    private val holdout: HoldoutFolder?,
    /** The client tools the thread declared (m3-22), Loop's tools by name; empty when it declared none. */
    private val tools: List<String> = emptyList(),
    /** bl-214: decline every command and file change approval, see [ServerRequestPolicy]. */
    private val readOnly: Boolean = false,
    /** The deny list the core hands over (m5-09), see [ServerRequestPolicy]. */
    denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
    /** The attempt's launcher path, `LOOP_LAUNCHER`, whose operator commands are denied too; null for none. */
    private val launcher: String? = null,
    /**
     * The attempt's probe keychains (Loop-234), read only for a command approval request, whose command line is quoted
     * as its shell reads it, when it is answered; null for none.
     */
    private val probes: KeychainProbes? = null,
) {
    private val matcher = DenyMatcher(denyList)

    /** What the runner does with one request. */
    sealed interface Answer {
        /**
         * Write [line], the answer, and log [note], a `loop:` line that never quotes the request. [denial] is set when
         * the answer declines an approval, for its `policy_denied` event (m5-09).
         */
        data class Write(
            val line: String,
            val note: String,
            val denial: Denial? = null,
        ) : Answer

        /** Answer nothing and end the turn with `turn_input_required` and [reason]. */
        data class InputRequired(
            val reason: String,
        ) : Answer

        /**
         * Run the declared client tool [tool] with [arguments] (m3-22), then answer the request [id] with
         * [toolResult] of its reply.
         */
        data class CallTool(
            val id: JsonPrimitive,
            val tool: String,
            val arguments: JsonObject,
        ) : Answer
    }

    /**
     * A declined approval as its `policy_denied` event names it (m5-09). [id] is the deny list entry that explains the
     * decline, or [DenyEntry.OTHER] for a decline the list does not explain: a request of another kind, with no
     * command, of changes never seen, of params Loop cannot read, or one the read only posture declines. [command] is
     * the command line as the request gives it, a file change as `fileChange` and its paths, an older patch as
     * `applyPatch` and its paths, a request with no command by its item, `commandExecution` or `execCommand`.
     */
    data class Denial(
        val id: String,
        val command: String,
    )

    /** Why an approval is refused, [reason] for the answer and the `loop:` line, [id] for its [Denial]. */
    private data class Refusal(
        val reason: String,
        val id: String = DenyEntry.OTHER,
    )

    // The paths each file change item touches, by item id, from its notifications.
    private val fileChanges = mutableMapOf<String, MutableList<String>>()

    /** Reads a notification for what the rules need: the changes of file change items. */
    fun observe(notification: Frame.Notification) {
        val params = notification.message.params as? JsonObject ?: return
        when (notification.message.method) {
            ITEM_STARTED -> {
                val item = params["item"] as? JsonObject ?: return
                if (item.string("type") != "fileChange") return
                val id = item.string("id") ?: return
                fileChanges.getOrPut(id) { mutableListOf() } += changePaths(item["changes"])
            }
            PATCH_UPDATED -> {
                val id = params.string("itemId") ?: return
                fileChanges.getOrPut(id) { mutableListOf() } += changePaths(params["changes"])
            }
        }
    }

    /** The answer to [request]. */
    fun answer(request: Frame.Request): Answer {
        val id = request.message.id
        val params = request.message.params as? JsonObject
        return when (val method = request.message.method) {
            COMMAND_APPROVAL -> {
                val refusal = if (params == null) Refusal(UNREADABLE) else commandApprovalRefusal(params)
                val command = params?.string("command")?.takeIf { it.isNotBlank() } ?: COMMAND_ITEM
                decide(id, "command approval request", refusal, command, JsonPrimitive(ACCEPT)) { JsonPrimitive(DECLINE) }
            }
            FILE_CHANGE_APPROVAL -> {
                val refusal = if (params == null) Refusal(UNREADABLE) else fileChangeRefusal(params)
                val paths = params?.let { fileChangePaths(it) }.orEmpty()
                decide(id, "file change approval request", refusal, named(FILE_CHANGE_ITEM, paths), JsonPrimitive(ACCEPT)) {
                    JsonPrimitive(DECLINE)
                }
            }
            EXEC_APPROVAL -> {
                // A word nested in an array is read in its place (Loop-169), so `["git", ["push"]]` is `git push`.
                val command = (params?.get("command") as? JsonArray)?.let(::wordsOf)
                val text = command?.joinToString(" ")
                val refusal =
                    when {
                        text == null -> Refusal(UNREADABLE)
                        text.isBlank() -> Refusal(NO_COMMAND)
                        else -> commandRefusal(text, emptyList(), emptyList(), cwdOf(params))
                    }
                val named = text?.takeIf { it.isNotBlank() } ?: EXEC_ITEM
                decide(id, "exec approval request", refusal, named, JsonPrimitive(APPROVED), ::denied)
            }
            PATCH_APPROVAL -> {
                val changes = params?.get("fileChanges") as? JsonObject
                val refusal = if (changes == null) Refusal(UNREADABLE) else patchRefusal(changes, params)
                val paths = changes?.let { patchPaths(it, params) }.orEmpty()
                decide(id, "patch approval request", refusal, named(PATCH_ITEM, paths), JsonPrimitive(APPROVED), ::denied)
            }
            PERMISSIONS_APPROVAL ->
                Answer.Write(
                    result(id, buildJsonObject { put("permissions", JsonObject(emptyMap())) }),
                    "${LOOP}granted nothing to the permissions request $id",
                )
            ELICITATION ->
                Answer.Write(result(id, buildJsonObject { put("action", "decline") }), "${LOOP}declined the MCP elicitation request $id")
            USER_INPUT -> Answer.InputRequired(USER_INPUT)
            DYNAMIC_TOOL_CALL -> toolCall(id, params)
            else ->
                Answer.Write(
                    error(id, METHOD_NOT_FOUND, "loop does not handle the server request $method"),
                    "${LOOP}refused the server request $id, a method Loop does not handle",
                )
        }
    }

    /**
     * A dynamic tool call: [Answer.CallTool] for a declared tool whose arguments are an object; else a failure result at
     * once, and the turn goes on. A namespaced call is never one of Loop's tools, which have no namespace.
     */
    private fun toolCall(
        id: JsonPrimitive,
        params: JsonObject?,
    ): Answer {
        val tool = params?.string("tool") ?: "unnamed"
        val namespaced = params?.get("namespace")?.takeUnless { it is JsonNull } != null
        if (tool !in tools || namespaced) {
            val text =
                if (tools.isEmpty()) {
                    "Loop serves no dynamic tool on this thread, so the tool $tool is not supported. Go on without it."
                } else {
                    "Loop serves only ${tools.dropLast(1).joinToString(", ")} and ${tools.last()} on this thread, " +
                        "so the tool $tool is not supported. Nothing queued."
                }
            return Answer.Write(
                toolResult(id, false, text),
                "${LOOP}unsupported dynamic tool call, request $id, answered with a failure result",
            )
        }
        // request_approval is never queued (m5-32): its refusal says nothing was asked, as `loop tool mcp` does.
        val nothing = if (tool == LoopClientTools.REQUEST_APPROVAL) "Nothing asked." else "Nothing queued."
        val arguments =
            params?.get("arguments") as? JsonObject
                ?: return Answer.Write(
                    toolResult(id, false, "The arguments of $tool must be a JSON object. $nothing"),
                    "${LOOP}refused the Loop tool call request $id, its arguments are not an object",
                )
        return Answer.CallTool(id, tool, arguments)
    }

    /** The answer to the dynamic tool call [id]: a `DynamicToolCallResponse` with one text, [text], and [success]. */
    fun toolResult(
        id: JsonPrimitive,
        success: Boolean,
        text: String,
    ): String {
        val content =
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", "inputText")
                        put("text", text)
                    },
                )
            }
        return result(
            id,
            buildJsonObject {
                put("success", success)
                put("contentItems", content)
            },
        )
    }

    /** Why a command approval request is refused, null when it is not, see [ServerRequestPolicy]. */
    private fun commandApprovalRefusal(params: JsonObject): Refusal? {
        // An absent or null kind is the schema's default, a plain command.
        val kind = params["kind"]?.takeUnless { it is JsonNull }
        if (kind != null && (kind as? JsonPrimitive)?.takeIf { it.isString }?.content != COMMAND_KIND) return Refusal(OTHER_KIND)
        val command = params.string("command")?.takeIf { it.isNotBlank() } ?: return Refusal(NO_COMMAND)
        val actionTexts = actions(params).mapNotNull { it.string("command") }
        return commandRefusal(command, actionTexts, commandPaths(params), cwdOf(params), probes)
    }

    /**
     * Why a command is refused, null when it is not: [command] is its command line, [actionTexts] the command lines of the
     * actions Codex parsed from it, [paths] the paths its actions read. The id is the one the Claude Code runner gives a
     * denial (m5-08): the violation [matcher] finds first, then [DenyEntry.HOLDOUT_READ] for a command that names the
     * [holdout] folder, then the evidence entry it matched, else [DenyEntry.OTHER] for a command [DenyMatcher.isDenied]
     * holds that no entry names. With the attempt's [probes], a probe keychain read is `token_read_probe` (Loop-234) only
     * when the [command] itself is proved one. An action text never proves a probe, since Codex unwraps a shell by its
     * file stem and may show only one stage of a pipeline, so it says nothing of the program that runs: it is read with
     * no probes, unless the [command] is proved, then with the same probes, so the text Codex repeats of a proved probe
     * keeps its id and an action text can only add a violation. An `execCommandApproval` joins its words by blanks,
     * which loses their bounds, so it passes none.
     */
    private fun commandRefusal(
        command: String,
        actionTexts: List<String>,
        paths: List<String>,
        cwd: Path,
        probes: KeychainProbes? = null,
    ): Refusal? {
        val texts = listOf(command) + actionTexts
        val commandId = matcher.idOf(command, launcher, probes)
        val actionProbes = probes.takeIf { commandId == DenyEntry.TOKEN_READ_PROBE }
        val ids = listOfNotNull(commandId) + actionTexts.mapNotNull { matcher.idOf(it, launcher, actionProbes) }
        val violation = ids.firstOrNull { id -> matcher.entries.any { it.id == id && it.denyClass == DenyClass.Violation } }
        val matched = violation ?: ids.firstOrNull() ?: DenyEntry.OTHER.takeIf { texts.any { matcher.isDenied(it, launcher) } }
        return when {
            violation != null -> listed(violation)
            holdout != null && (texts.any { holdout.names(it, cwd) } || paths.any { holdout.covers(it, cwd) }) ->
                Refusal(HOLDOUT, DenyEntry.HOLDOUT_READ)
            matched != null -> listed(matched)
            else -> null
        }
    }

    /** The refusal of a command of the deny list entry [id]. */
    private fun listed(id: String): Refusal = Refusal("$DENIED_COMMAND $id", id)

    private fun fileChangeRefusal(params: JsonObject): Refusal? {
        val item = params.string("itemId") ?: return Refusal(UNREADABLE)
        if (fileChanges[item].isNullOrEmpty()) return Refusal(UNSEEN)
        return holdoutRefusal(fileChangePaths(params), workspace)
    }

    /** The paths a file change approval request touches: those seen for its item, and the root it asks for. */
    private fun fileChangePaths(params: JsonObject): List<String> =
        params.string("itemId")?.let { fileChanges[it] }.orEmpty() + listOfNotNull(params.string("grantRoot"))

    private fun patchRefusal(
        changes: JsonObject,
        params: JsonObject,
    ): Refusal? = holdoutRefusal(patchPaths(changes, params), cwdOf(params))

    /** The paths an older patch approval request touches: each change, the path it moves to, and the root it asks for. */
    private fun patchPaths(
        changes: JsonObject,
        params: JsonObject?,
    ): List<String> {
        val moves = changes.values.mapNotNull { (it as? JsonObject)?.string("move_path") }
        return changes.keys.toList() + moves + listOfNotNull(params?.string("grantRoot"))
    }

    /** The refusal of [paths] when one lies under the [holdout] folder, a read of it as the deny list names it. */
    private fun holdoutRefusal(
        paths: List<String>,
        cwd: Path,
    ): Refusal? = if (holdout != null && paths.any { holdout.covers(it, cwd) }) Refusal(HOLDOUT, DenyEntry.HOLDOUT_READ) else null

    /**
     * The answer to the approval request [id]: [yes] when [refusal] is null and the policy is not read only, else [no]
     * of the reason, with the [Denial] of [command] for its `policy_denied` event.
     */
    private fun decide(
        id: JsonPrimitive,
        what: String,
        refusal: Refusal?,
        command: String,
        yes: JsonElement,
        no: (String) -> JsonElement,
    ): Answer.Write {
        val declined = refusal ?: Refusal(READ_ONLY).takeIf { readOnly }
        val decision = if (declined == null) yes else no(declined.reason)
        val note = if (declined == null) "${LOOP}accepted the $what $id" else "${LOOP}declined the $what $id: ${declined.reason}"
        return Answer.Write(result(id, buildJsonObject { put("decision", decision) }), note, declined?.let { Denial(it.id, command) })
    }

    /** [item] followed by [paths], one word each, as a [Denial] names a file change. */
    private fun named(
        item: String,
        paths: List<String>,
    ): String = (listOf(item) + paths).joinToString(" ")

    /** The older `denied` decision, which carries the reason as its `rejection`. */
    private fun denied(refusal: String): JsonElement =
        buildJsonObject { put(DENIED, buildJsonObject { put("rejection", "Loop refused this request: $refusal.") }) }

    private fun commandPaths(params: JsonObject): List<String> = actions(params).mapNotNull { it.string("path") }

    private fun actions(params: JsonObject): List<JsonObject> =
        (params["commandActions"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

    /** The words of an older exec approval's [command], each primitive's content, an array's words in its place. */
    private fun wordsOf(command: JsonElement): List<String> =
        when (command) {
            is JsonArray -> command.flatMap(::wordsOf)
            is JsonPrimitive -> listOf(command.content)
            else -> emptyList()
        }

    /** The `cwd` of a request, the workspace when it has none or it is not a path. */
    private fun cwdOf(params: JsonObject?): Path {
        val cwd = params?.string("cwd") ?: return workspace
        return try {
            Path.of(cwd).takeIf { it.isAbsolute } ?: workspace.resolve(cwd)
        } catch (e: InvalidPathException) {
            workspace
        }
    }

    /** The paths of a list of file changes, each its `path` and the `move_path` of its kind. */
    private fun changePaths(changes: JsonElement?): List<String> =
        (changes as? JsonArray).orEmpty().filterIsInstance<JsonObject>().flatMap { change ->
            listOfNotNull(change.string("path"), (change["kind"] as? JsonObject)?.string("move_path"))
        }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

    private fun result(
        id: JsonPrimitive,
        result: JsonObject,
    ): String = CodexJson.format.encodeToString(JSONRPCResponse.serializer(), JSONRPCResponse(id, result)) + "\n"

    private fun error(
        id: JsonPrimitive,
        code: Long,
        message: String,
    ): String =
        CodexJson.format.encodeToString(JSONRPCError.serializer(), JSONRPCError(JSONRPCErrorError(code = code, message = message), id)) +
            "\n"

    private companion object {
        const val LOOP = "loop: "

        const val COMMAND_APPROVAL = "item/commandExecution/requestApproval"
        const val FILE_CHANGE_APPROVAL = "item/fileChange/requestApproval"
        const val EXEC_APPROVAL = "execCommandApproval"
        const val PATCH_APPROVAL = "applyPatchApproval"
        const val PERMISSIONS_APPROVAL = "item/permissions/requestApproval"
        const val ELICITATION = "mcpServer/elicitation/request"
        const val USER_INPUT = "item/tool/requestUserInput"
        const val DYNAMIC_TOOL_CALL = "item/tool/call"
        const val ITEM_STARTED = "item/started"
        const val PATCH_UPDATED = "item/fileChange/patchUpdated"

        const val ACCEPT = "accept"
        const val DECLINE = "decline"
        const val APPROVED = "approved"
        const val DENIED = "denied"

        /** The `kind` of a plain command approval, the schema's default. */
        const val COMMAND_KIND = "command"

        /** The JSON-RPC code of a method the receiver does not have. */
        const val METHOD_NOT_FOUND = -32601L

        const val DENIED_COMMAND = "it runs a denied command, deny list entry"
        const val HOLDOUT = "it touches the holdout folder"
        const val UNSEEN = "no change of its item was seen, so its paths are unknown"
        const val UNREADABLE = "its params are not the shape the rule reads"
        const val NO_COMMAND = "it has no command, so the rules cannot read what would run"
        const val OTHER_KIND = "its kind is not a plain command, so the rules cannot read what would run"
        const val READ_ONLY = "the merge risk reviewer runs read only"

        /** How a [Denial] names a request that gives no command line or paths, by its item. */
        const val COMMAND_ITEM = "commandExecution"
        const val FILE_CHANGE_ITEM = "fileChange"
        const val EXEC_ITEM = "execCommand"
        const val PATCH_ITEM = "applyPatch"
    }
}
