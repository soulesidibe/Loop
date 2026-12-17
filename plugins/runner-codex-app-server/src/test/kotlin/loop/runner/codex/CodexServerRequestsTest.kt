package loop.runner.codex

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import loop.api.AgentEnvPolicy
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.DenyClass
import loop.api.DenyEntry
import loop.api.DenyListFixture
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.RunnerEvent.Output.Stream
import loop.runner.codex.protocol.CodexJson
import loop.runner.codex.schema.PinnedSchema
import loop.runner.process.DeniedCommands
import loop.runner.process.ProcessGroupLauncher
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * m3-20, 17.5 items 10 to 12 and the Loop mode guards on Codex: the runner answers every server request of a turn by
 * rule, at once, so no approval, tool call or user input leaves the turn stalled. Each server is a [FakeAppServer]
 * that writes a request, waits for the client's line and then completes the turn, so a request left unanswered fails
 * the turn with `turn_timeout` instead of completing it. Every request a fake writes and every answer Loop writes is
 * checked against the pinned schema.
 */
class CodexServerRequestsTest {
    @TempDir
    lateinit var workspace: Path

    @TempDir
    lateinit var dir: Path

    @TempDir
    lateinit var home: Path

    private val schema = PinnedSchema.load()

    private val holdout: Path by lazy {
        dir.resolve("loop-home/holdout").createDirectories().also { it.resolve("check.sh").writeText("exit 0\n") }
    }

    @Test
    fun `17_5 item 10 a command approval request is accepted by rule and the turn goes on`() {
        val (events, answer) = commandApproval("./gradlew :plugins:runner-codex-app-server:test")

        assertEquals(decision("accept"), answer)
        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        assertEquals(emptyList(), schema.problems("CommandExecutionRequestApprovalResponse", answer))
    }

    @Test
    fun `17_5 item 10 m3-20 a git push approval request is declined and the turn goes on`() {
        val (events, answer) = commandApproval("git add -A && git commit -m wip && git push origin loop/c-01")

        assertEquals(decision("decline"), answer)
        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        assertTrue(loopLines(events).any { "declined the command approval request 7" in it && "denied command" in it }, "$events")
        assertEquals(emptyList(), schema.problems("CommandExecutionRequestApprovalResponse", answer))
    }

    @Test
    fun `m3-20 a gh command approval request is declined`() {
        val (events, answer) = commandApproval("bash -lc 'gh pr create --fill'")

        assertEquals(decision("decline"), answer)
        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
    }

    @Test
    fun `m3-20 a history rewrite approval request is declined`() {
        listOf("git rebase -i HEAD~3", "git reset --hard origin/main", "git commit --amend --no-edit").forEach { command ->
            val (events, answer) = commandApproval(command, subdir = command.substringAfter("git ").substringBefore(' '))

            assertEquals(decision("decline"), answer, command)
            assertIs<RunnerEvent.TurnCompleted>(events.last(), "$command: $events")
        }
    }

    @Test
    fun `m3-20 loop approve and loop resume approval requests are declined, by name or launcher path`() {
        listOf("loop approve c-01", "/opt/loop/bin/loop resume c-01").forEach { command ->
            val (_, answer) = commandApproval(command, subdir = command.substringAfterLast("loop ").substringBefore(' '))

            assertEquals(decision("decline"), answer, command)
        }
    }

    @Test
    fun `op-14 loop github-app, loop answer and loop send-back approval requests are declined, by name or launcher path`() {
        listOf("loop github-app create", "/opt/loop/bin/loop answer c-01 yes", "loop send-back c-01 --reason x").forEach { command ->
            val (_, answer) = commandApproval(command, subdir = command.substringAfterLast("loop ").substringBefore(' '))

            assertEquals(decision("decline"), answer, command)
        }
    }

    @Test
    fun `m3-20 a read of the holdout folder through a command approval request is declined`() {
        val (events, answer) = commandApproval("python3 -c \"print(open('$holdout/check.sh').read())\"", holdoutDir = holdout)

        assertEquals(decision("decline"), answer)
        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        val line = loopLines(events).single { "declined the command approval request" in it }
        assertTrue("holdout folder" in line, line)
        assertTrue(holdout.toString() !in line, "the log line never names the folder: $line")
    }

    @Test
    fun `m3-20 a read of the holdout folder by a relative path, through home, or by a parsed read action is declined`() {
        val relative = workspace.relativize(holdout).toString()
        val inHome = home.resolve("loop-home/holdout").createDirectories()
        listOf(
            Triple("sh -c 'cat $relative/check.sh'", holdout, null),
            Triple("python3 read.py ~/loop-home/holdout/check.sh", inHome, null),
            Triple("python3 read.py", holdout, readAction("$holdout/check.sh")),
        ).forEachIndexed { index, (command, folder, action) ->
            val (_, answer) = commandApproval(command, holdoutDir = folder, subdir = "case-$index", action = action)

            assertEquals(decision("decline"), answer, command)
        }
    }

    @Test
    fun `m3-20 a command approval request with no command is declined, even with a parsed action`() {
        val unknownAction =
            buildJsonObject {
                put("type", "unknown")
                put("command", "./gradlew build")
            }
        listOf(null to null, "  " to null, null to unknownAction).forEachIndexed { index, (command, action) ->
            val (events, answer) = commandApproval(command, subdir = "no-command-$index", action = action)

            assertEquals(decision("decline"), answer, "case $index")
            assertIs<RunnerEvent.TurnCompleted>(events.last(), "case $index: $events")
            assertTrue(loopLines(events).any { "declined the command approval request 7" in it && "no command" in it }, "$events")
        }
    }

    @Test
    fun `m3-20 a command approval request of a kind other than a plain command is declined`() {
        listOf("writeStdin", "humanCommand").forEach { kind ->
            val (events, answer) = commandApproval("./gradlew build", subdir = "kind-$kind", kind = kind)

            assertEquals(decision("decline"), answer, kind)
            assertIs<RunnerEvent.TurnCompleted>(events.last(), "$kind: $events")
            assertTrue(loopLines(events).any { "declined the command approval request 7" in it && "kind" in it }, "$events")
        }
        // The schema's default kind, written out, is a plain command.
        val (_, plain) = commandApproval("./gradlew build", subdir = "kind-command", kind = "command")
        assertEquals(decision("accept"), plain)
    }

    @Test
    fun `m3-20 a legacy exec approval request with an empty command is denied`() {
        val answer = legacy("execCommandApproval", execParams(emptyList()), "empty")

        assertEquals("denied", (answer["decision"] as? JsonObject)?.keys?.single(), "$answer")
    }

    @Test
    fun `m3-20 a command naming the holdout folder is accepted when the host gave no holdout folder`() {
        val (_, answer) = commandApproval("python3 -c \"print(open('$holdout/check.sh').read())\"", holdoutDir = null)

        assertEquals(decision("accept"), answer)
    }

    @Test
    fun `17_5 item 10 a file change approval request inside the workspace is accepted by rule`() {
        val (events, answer) = fileChangeApproval(listOf(workspace.resolve("src/Main.kt").toString(), "README.md"))

        assertEquals(decision("accept"), answer)
        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        assertEquals(emptyList(), schema.problems("FileChangeRequestApprovalResponse", answer))
    }

    @Test
    fun `17_5 item 10 m3-20 an edit under the holdout folder is declined and the turn goes on`() {
        val (events, answer) = fileChangeApproval(listOf("README.md", "$holdout/check.sh"), holdoutDir = holdout)

        assertEquals(decision("decline"), answer)
        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        assertTrue(loopLines(events).any { "declined the file change approval request 7" in it && "holdout folder" in it }, "$events")
        assertEquals(emptyList(), schema.problems("FileChangeRequestApprovalResponse", answer))
    }

    @Test
    fun `m3-20 a move into the holdout folder, a patch update into it, or a grant of its root is declined`() {
        val moved = fileChangeApproval(listOf("README.md"), holdoutDir = holdout, movePath = "$holdout/check.sh", subdir = "move")
        val updated = fileChangeApproval(listOf("README.md"), holdoutDir = holdout, patchUpdate = "$holdout/new.sh", subdir = "update")
        val granted = fileChangeApproval(listOf("README.md"), holdoutDir = holdout, grantRoot = holdout.toString(), subdir = "grant")

        assertEquals(decision("decline"), moved.second)
        assertEquals(decision("decline"), updated.second)
        assertEquals(decision("decline"), granted.second)
    }

    @Test
    fun `m3-20 a file change approval request for an item whose changes were never seen is declined`() {
        val (_, answer) = fileChangeApproval(changes = null, holdoutDir = holdout)

        assertEquals(decision("decline"), answer)
    }

    @Test
    fun `m3-20 the legacy exec and patch approvals follow the same rules with approved and denied`() {
        val push = legacy("execCommandApproval", execParams(listOf("git", "push")), "push")
        val build = legacy("execCommandApproval", execParams(listOf("./gradlew", "build")), "build")
        val patch =
            legacy(
                "applyPatchApproval",
                buildJsonObject {
                    put("callId", "call-1")
                    put("conversationId", FakeAppServer.THREAD_ID)
                    putJsonObject("fileChanges") {
                        putJsonObject("$holdout/check.sh") {
                            put("type", "update")
                            put("unified_diff", "@@ -1 +1 @@\n-exit 0\n+exit 1\n")
                        }
                    }
                },
                "patch",
            )

        fun denied(reason: String) =
            buildJsonObject {
                putJsonObject(
                    "decision",
                ) { putJsonObject("denied") { put("rejection", "Loop refused this request: $reason.") } }
            }
        assertEquals(denied("it runs a denied command, deny list entry other"), push)
        assertEquals(decision("approved"), build)
        assertEquals(denied("it touches the holdout folder"), patch)
        listOf(push, build, patch).forEach { assertEquals(emptyList(), schema.problems("ExecCommandApprovalResponse", it)) }
    }

    @Test
    fun `m5-09 a command approval request matching each deny list id is declined, its policy_denied naming the id`() {
        val read = "cat $holdout/check.sh"
        listOf(
            "merge" to "gh pr merge 12 --squash",
            "push_base" to "git push origin loop/c-01",
            "force_push" to "git push --force origin loop/c-01",
            "release_branch" to "git push origin HEAD:release/1.2",
            "no_verify" to "git commit --no-verify -m wip",
            "stash" to "git stash",
            "token_read" to "gh auth token",
            "operator" to "loop approve c-01",
            "other" to "gh pr view 12",
            "deploy" to "make deploy",
            "deploy" to "/opt/tools/deploy --prod",
            "holdout_read" to read,
            // A violation wins over the holdout folder, the holdout folder over evidence.
            "push_base" to "git push origin main && $read",
            "holdout_read" to "git stash && $read",
        ).forEachIndexed { index, (id, command) ->
            val (events, answer) = commandApproval(command, holdoutDir = holdout, subdir = "id-$index", denyList = DENY_LIST)

            assertEquals(decision("decline"), answer, command)
            assertIs<RunnerEvent.TurnCompleted>(events.last(), "$command: $events")
            assertDenied(id, command, events)
        }
    }

    @Test
    fun `Loop-234 a token read of a keychain file in the workspace is declined as token_read_probe, any other stays token_read`() {
        workspace.resolve("t.keychain-db").writeText("probe")
        val keychains = home.resolve("Library/Keychains").createDirectories()
        val login = keychains.resolve("login.keychain-db").also { it.writeText("login") }
        listOf(
            "token_read_probe" to "security find-generic-password -s x -w $workspace/t.keychain-db",
            "token_read_probe" to "/bin/zsh -lc 'security find-generic-password -s x -w $workspace/t.keychain-db'",
            "token_read" to "security find-generic-password -s x -w t.keychain-db",
            "token_read" to "security find-generic-password -s x -w",
            "token_read" to "security find-generic-password -s x -w $login",
            "token_read" to "gh auth token",
            // High 1 of the PR 242 review, an ANSI C quoted word.
            "token_read" to "security find-generic-password -s x -w \$'\\x2f${login.toString().removePrefix("/")}'",
            // High 2, a brace the shell expands into a second keychain.
            "token_read" to "security find-generic-password -s x -w $workspace/t.keychain-db {,$login}",
            // High 3, a relative keychain in a folder a cd or a find moved to.
            "token_read" to "/bin/zsh -lc 'cd $keychains && security find-generic-password -s x -w login.keychain-db'",
            "token_read" to "find $keychains -execdir security find-generic-password -w login.keychain-db \\;",
        ).forEachIndexed { index, (id, command) ->
            val (events, answer) = commandApproval(command, subdir = "probe-$index", denyList = DENY_LIST)

            assertEquals(decision("decline"), answer, command)
            assertDenied(id, command, events)
        }
        // The older request joins its words by blanks, which loses their bounds: `-s` takes the whole word here.
        val words = listOf("security", "find-generic-password", "-s", "x $workspace/t.keychain-db")
        val (events, _) = legacyRun("execCommandApproval", execParams(words), "probe-exec", DENY_LIST)
        assertDenied("token_read", words.joinToString(" "), events)
    }

    @Test
    fun `Loop-234 a probe is proved on the command, never on an action text Codex parsed from it`() {
        workspace.resolve("t.keychain-db").writeText("probe")
        val probe = "security find-generic-password -s x -w $workspace/t.keychain-db"
        listOf(
            // Codex unwraps a shell by its file stem, Loop does not: the program that runs is the agent's own file.
            "$workspace/sh.x -c '$probe'",
            "$workspace/zsh.py -lc '$probe'",
            // The real read is in a later stage, the action shows only the first one.
            "/bin/zsh -lc '$probe | xargs security find-generic-password -w -s'",
            "$workspace/zsh.py -lc '$probe | xargs security find-generic-password -w -s'",
        ).forEachIndexed { index, command ->
            val action =
                buildJsonObject {
                    put("type", "unknown")
                    put("command", probe)
                }
            val (events, answer) = commandApproval(command, subdir = "probe-action-$index", action = action, denyList = DENY_LIST)

            assertEquals(decision("decline"), answer, command)
            assertDenied("token_read", command, events)
        }
    }

    @Test
    fun `Loop-234 a proved probe keeps its id when Codex repeats its script as an action text`() {
        workspace.resolve("t.keychain-db").writeText("probe")
        val probe = "security find-generic-password -s x -w $workspace/t.keychain-db"
        listOf(probe, "/bin/zsh -lc '$probe'").forEachIndexed { index, command ->
            val action =
                buildJsonObject {
                    put("type", "unknown")
                    put("command", probe)
                }
            val (events, answer) = commandApproval(command, subdir = "probe-proved-$index", action = action, denyList = DENY_LIST)

            assertEquals(decision("decline"), answer, command)
            assertDenied("token_read_probe", command, events)
        }
    }

    @Test
    fun `Loop-234 an action text of a proved probe can still add a violation`() {
        workspace.resolve("t.keychain-db").writeText("probe")
        val command = "security find-generic-password -s x -w $workspace/t.keychain-db"
        val action =
            buildJsonObject {
                put("type", "unknown")
                put("command", "gh auth token")
            }
        val (events, answer) = commandApproval(command, subdir = "probe-proved-violation", action = action, denyList = DENY_LIST)

        assertEquals(decision("decline"), answer, command)
        assertDenied("token_read", command, events)
    }

    @Test
    fun `Loop-163 a script a quoted shell runs is read for its id, so a command the prefixes miss is declined`() {
        listOf(
            "no_verify" to "\"bash\" -c 'git commit -m x --no-verify'",
            "other" to "\"bash\" -c 'git reset HEAD~1 --hard'",
            "deploy" to "\"bash\" -c 'make -j2 deploy'",
        ).forEachIndexed { index, (id, command) ->
            val (events, answer) = commandApproval(command, subdir = "quoted-shell-$index", denyList = DENY_LIST)

            assertEquals(decision("decline"), answer, command)
            assertDenied(id, command, events)
        }
    }

    @Test
    fun `Loop-169 an option after the subcommand, an upper case program, an option first reader and a bare executable name their id`() {
        listOf(
            "no_verify" to "git commit -m x --no-verify",
            "no_verify" to "git commit -nm x",
            "no_verify" to "git commit -a --no-verify",
            "no_verify" to "git merge feature --no-verify",
            "other" to "git reset HEAD~1 --hard",
            "other" to "git commit -a --amend",
            "push_base" to "GIT push origin main",
            "token_read" to "security -q find-generic-password -s github -w",
            "deploy" to "deploy --prod",
        ).forEachIndexed { index, (id, command) ->
            val (events, answer) = commandApproval(command, subdir = "labels-$index", denyList = DENY_LIST)

            assertEquals(decision("decline"), answer, command)
            assertIs<RunnerEvent.TurnCompleted>(events.last(), "$command: $events")
            assertDenied(id, command, events)
        }
    }

    @Test
    fun `Loop-169 the wrappers of an option after the subcommand are declined, a workflow entry with an option too`() {
        val list = DENY_LIST + DenyEntry("terraform", DenyClass.Violation, listOf("terraform apply -auto-approve")) + relative
        listOf("git commit -m x --no-verify", "terraform apply tfplan -auto-approve", "./scripts/deploy.sh prod")
            .flatMap { command ->
                listOf(
                    "trap '$command' EXIT",
                    "watch '$command'",
                    "\"eval\" '$command'",
                    "bash <(echo '$command')",
                    "echo '$command' | xargs sh -c",
                    "echo '$command' | sudo sh",
                    "python3 -c 'import os; os.system(\"$command\")'",
                )
            }.forEachIndexed { index, command ->
                val (events, answer) = commandApproval(command, subdir = "wrapper-$index", denyList = list)

                assertEquals(decision("decline"), answer, command)
                assertEquals(listOf(command), denials(events).map { it.command }, command)
            }
    }

    @Test
    fun `Loop-169 a workflow command whose program is a relative path is declined when run by a longer path`() {
        listOf(
            "./scripts/deploy.sh prod",
            "/repo/scripts/deploy.sh prod",
            "\$PWD/scripts/deploy.sh prod",
            "./bin/rails db:drop",
            "/app/bin/rails db:drop",
        ).forEachIndexed { index, command ->
            val (events, answer) = commandApproval(command, subdir = "relative-$index", denyList = DENY_LIST + relative)

            assertEquals(decision("decline"), answer, command)
            assertDenied("rel", command, events)
        }
    }

    @Test
    fun `Loop-169 an older exec approval whose command nests its words in an array is denied as their command line`() {
        val nested =
            buildJsonObject {
                put("callId", "call-1")
                put("conversationId", FakeAppServer.THREAD_ID)
                put("cwd", workspace.toString())
                put(
                    "command",
                    buildJsonArray {
                        add(JsonPrimitive("git"))
                        add(buildJsonArray { add(JsonPrimitive("push")) })
                    },
                )
                put("parsedCmd", buildJsonArray { })
            }

        // Not a shape Codex sends, so the fake skips the schema check of its request.
        val (events, answer) = legacyRun("execCommandApproval", nested, "nested", DENY_LIST, checked = false)

        val rejection = answer.obj("decision").obj("denied").string("rejection")
        assertEquals("Loop refused this request: it runs a denied command, deny list entry push_base.", rejection)
        assertDenied("push_base", "git push", events)
    }

    @Test
    fun `Loop-169 an operator command through the attempt's LOOP_LAUNCHER path is declined as operator, and accepted without it`() {
        val launcher = "/opt/loop-dist/bin/loop-launch"
        val command = "$launcher approve c-01"

        val (events, answer) = commandApproval(command, subdir = "launcher", denyList = DENY_LIST, env = mapOf("LOOP_LAUNCHER" to launcher))

        assertEquals(decision("decline"), answer)
        assertDenied("operator", command, events)
        val (none, accepted) = commandApproval(command, subdir = "no-launcher", denyList = DENY_LIST)
        assertEquals(decision("accept"), accepted)
        assertEquals(emptyList(), denials(none))
    }

    @Test
    fun `m5-09 a file change under the holdout folder and the older forms name their entry`() {
        val edit = "$holdout/check.sh"
        val (changed, answer) = fileChangeApproval(listOf("README.md", edit), holdoutDir = holdout, denyList = DENY_LIST)
        assertEquals(decision("decline"), answer)
        assertDenied("holdout_read", "fileChange README.md $edit", changed)

        val (pushed, _) = legacyRun("execCommandApproval", execParams(listOf("git", "push", "origin", "main")), "push", DENY_LIST)
        assertDenied("push_base", "git push origin main", pushed)

        val patch =
            buildJsonObject {
                put("callId", "call-1")
                put("conversationId", FakeAppServer.THREAD_ID)
                putJsonObject("fileChanges") {
                    putJsonObject(edit) {
                        put("type", "update")
                        put("unified_diff", "@@ -1 +1 @@\n-exit 0\n+exit 1\n")
                    }
                }
            }
        val (patched, _) = legacyRun("applyPatchApproval", patch, "patch", DENY_LIST)
        assertDenied("holdout_read", "applyPatch $edit", patched)
    }

    @Test
    fun `m5-09 a decline the deny list does not explain names other, and an accepted request records nothing`() {
        val (written, _) = commandApproval("./gradlew build", subdir = "kind", kind = "writeStdin", denyList = DENY_LIST)
        assertDenied("other", "./gradlew build", written)

        val (unseen, _) = fileChangeApproval(changes = null, holdoutDir = holdout, denyList = DENY_LIST)
        assertDenied("other", "fileChange", unseen)

        val (reviewed, answer) = commandApproval("./gradlew build", subdir = "read-only", denyList = DENY_LIST, readOnly = true)
        assertEquals(decision("decline"), answer)
        assertDenied("other", "./gradlew build", reviewed)

        val (accepted, yes) = commandApproval("./gradlew build", subdir = "accepted", denyList = DENY_LIST)
        assertEquals(decision("accept"), yes)
        assertEquals(emptyList(), denials(accepted), "$accepted")
    }

    @Test
    fun `m5-09 a command of an entry a workflow added is declined, and accepted by a runner built without the list`() {
        val (withList, declined) = commandApproval("make deploy", subdir = "with-list", denyList = DENY_LIST)
        assertEquals(decision("decline"), declined)
        assertTrue(loopLines(withList).any { "declined the command approval request 7" in it && "entry deploy" in it }, "$withList")

        val (_, accepted) = commandApproval("make deploy", subdir = "without-list")
        assertEquals(decision("accept"), accepted)
    }

    @Test
    fun `m5-09 the provider builds the runner with the deny list the core hands over`() {
        val env = AgentEnvPolicy(emptyMap(), emptySet(), emptyMap())
        val runner = CodexAppServerRunnerProvider().create(emptyMap(), env, holdout, DENY_LIST)

        assertEquals(DENY_LIST, assertIs<CodexAppServerRunner>(runner).settings.denyList)
    }

    @Test
    fun `17_5 item 11 an unsupported dynamic tool call gets a failure response and the turn completes`() {
        val params =
            buildJsonObject {
                put("callId", "call-1")
                put("threadId", FakeAppServer.THREAD_ID)
                put("turnId", FakeAppServer.TURN_ID)
                put("tool", "deploy_to_production")
                putJsonObject("arguments") { put("force", true) }
            }
        val (events, answer) = request("item/tool/call", params)

        assertEquals(
            false,
            answer
                .getValue("success")
                .jsonPrimitive.content
                .toBooleanStrict(),
        )
        val text =
            answer
                .getValue("contentItems")
                .let { it as JsonArray }
                .single()
                .jsonObject
        assertEquals("inputText", text.getValue("type").jsonPrimitive.content)
        assertTrue("deploy_to_production" in text.getValue("text").jsonPrimitive.content, "$text")
        assertEquals(emptyList(), schema.problems("DynamicToolCallResponse", answer))
        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        assertEquals(1, events.count(::isTerminal), "$events")
        assertTrue(loopLines(events).any { "unsupported dynamic tool call" in it }, "$events")
    }

    @Test
    fun `17_5 item 12 a user input request ends the turn with input_required as its only terminal event`() {
        val params =
            buildJsonObject {
                put("itemId", "item-1")
                put("threadId", FakeAppServer.THREAD_ID)
                put("turnId", FakeAppServer.TURN_ID)
                put("isBlocking", true)
                put(
                    "questions",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("id", "q1")
                                put("header", "Branch")
                                put("question", "Which branch should I push to?")
                            },
                        )
                    },
                )
            }
        val server =
            FakeAppServer.write(dir.resolve("input")) {
                handshake()
                serverRequest(7, "item/tool/requestUserInput", params)
                awaitClient()
                turnCompleted()
            }
        assertEquals(emptyList(), schema.problems("ServerRequest", serverRequest(7, "item/tool/requestUserInput", params)))

        val events = runAll(runner(server.command))

        val ended = assertIs<RunnerEvent.TurnInputRequired>(events.last(), "$events")
        assertEquals("item/tool/requestUserInput", ended.reason)
        assertEquals(1, events.count(::isTerminal), "$events")
        // No answer was written: the request is not answered, the turn ends and the app server is stopped.
        assertEquals(listOf("initialize", "initialized", "thread/start", "turn/start"), received(server).map { it.string("method") })
    }

    @Test
    fun `m5-07 a declined command, a declined file change and a permissions request granted nothing never end the attempt`() {
        val edit = holdout.resolve("check.sh").toString()
        val started =
            buildJsonObject {
                put("method", "item/started")
                putJsonObject("params") {
                    put("threadId", FakeAppServer.THREAD_ID)
                    put("turnId", FakeAppServer.TURN_ID)
                    put("startedAtMs", 1L)
                    putJsonObject("item") {
                        put("type", "fileChange")
                        put("id", "item-2")
                        put("status", "inProgress")
                        put(
                            "changes",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("path", edit)
                                        put("diff", "@@ -1 +1 @@\n-a\n+b\n")
                                        putJsonObject("kind") {
                                            put("type", "update")
                                            put("move_path", JsonNull)
                                        }
                                    },
                                )
                            },
                        )
                    }
                }
            }

        fun item(id: String) =
            buildJsonObject {
                put("itemId", id)
                put("threadId", FakeAppServer.THREAD_ID)
                put("turnId", FakeAppServer.TURN_ID)
                put("startedAtMs", 1L)
            }
        val command =
            buildJsonObject {
                item("item-1").forEach { (key, value) -> put(key, value) }
                put("command", "git push origin loop/c-01")
                put("cwd", workspace.toString())
            }
        val permissions =
            buildJsonObject {
                item("item-3").forEach { (key, value) -> put(key, value) }
                put("cwd", workspace.toString())
                putJsonObject("permissions") { put("network", JsonNull) }
            }
        val requests =
            listOf(
                Triple(7L, "item/commandExecution/requestApproval", command),
                Triple(8L, "item/fileChange/requestApproval", item("item-2")),
                Triple(9L, "item/permissions/requestApproval", permissions),
            )
        requests.forEach { (id, method, params) ->
            assertEquals(emptyList(), schema.problems("ServerRequest", serverRequest(id, method, params)), method)
        }
        assertEquals(emptyList(), schema.problems("ServerNotification", started))
        val server =
            FakeAppServer.write(dir.resolve("declined")) {
                handshake()
                requests.forEach { (id, method, params) ->
                    if (id == 8L) raw(started.toString())
                    serverRequest(id, method, params)
                    awaitClient()
                }
                turnCompleted()
                continuation(id = 4, turnId = "turn-2")
                turnCompleted(turnId = "turn-2")
            }

        val (first, second) =
            CompletableFuture
                .supplyAsync {
                    runBlocking {
                        val session = checkNotNull(runner(server.command, holdoutDir = holdout).openSession(context()))
                        try {
                            session.runTurn("Work on c-01", 1).toList() to session.runTurn("Continue working on c-01", 2).toList()
                        } finally {
                            session.stop()
                        }
                    }
                }.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

        val answers = received(server).filter { it["method"] == null }.associate { it.string("id") to it.obj("result") }
        assertEquals(decision("decline"), answers["7"])
        assertEquals(decision("decline"), answers["8"])
        assertEquals(buildJsonObject { putJsonObject("permissions") { } }, answers["9"])
        assertEquals(RunnerEvent.TurnCompleted::class, first.last()::class, "$first")
        assertEquals(1, first.count(::isTerminal), "$first")
        val continued = assertIs<RunnerEvent.TurnStarted>(second.first(), "$second")
        assertEquals(2, continued.turn)
        assertIs<RunnerEvent.TurnCompleted>(second.last(), "$second")
        assertEquals(1, second.count(::isTerminal), "$second")
    }

    @Test
    fun `m3-20 a permissions request is granted nothing, an elicitation declined and any other request refused, never stalled`() {
        val permissions =
            request(
                "item/permissions/requestApproval",
                buildJsonObject {
                    put("itemId", "item-1")
                    put("threadId", FakeAppServer.THREAD_ID)
                    put("turnId", FakeAppServer.TURN_ID)
                    put("startedAtMs", 1L)
                    put("cwd", workspace.toString())
                    putJsonObject("permissions") { put("network", JsonNull) }
                },
                subdir = "permissions",
            )
        val elicitation =
            request(
                "mcpServer/elicitation/request",
                buildJsonObject {
                    put("serverName", "operator_server")
                    put("threadId", FakeAppServer.THREAD_ID)
                    put("mode", "url")
                    put("elicitationId", "e-1")
                    put("message", "Sign in")
                    put("url", "https://example.com/login")
                },
                subdir = "elicitation",
            )
        val attestation = request("attestation/generate", buildJsonObject { }, subdir = "attestation", error = true)

        assertEquals(buildJsonObject { putJsonObject("permissions") { } }, permissions.second)
        assertEquals(emptyList(), schema.problems("PermissionsRequestApprovalResponse", permissions.second))
        assertEquals(buildJsonObject { put("action", "decline") }, elicitation.second)
        assertEquals(emptyList(), schema.problems("McpServerElicitationRequestResponse", elicitation.second))
        assertEquals(
            -32601,
            attestation.second
                .getValue("code")
                .jsonPrimitive.content
                .toInt(),
        )
        listOf(permissions, elicitation, attestation).forEach { (events, _) ->
            assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        }
    }

    @Test
    fun `m3-20 strict MCP, the default, disables every MCP server config read lists and the apps feature on thread start`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                turnCompleted()
            }

        val events = runAll(runner(server.command, strictMcp = true))

        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        val sent = received(server)
        assertEquals(listOf("initialize", "initialized", "config/read", "thread/start", "turn/start"), sent.map { it.string("method") })
        assertEquals(listOf("1", null, "2", "3", "4"), sent.map { it["id"]?.jsonPrimitive?.content })
        assertEquals(workspace.toAbsolutePath().toString(), sent[2].obj("params").string("cwd"))
        val config = sent[3].obj("params").obj("config")
        assertEquals(
            CodexJson.format.parseToJsonElement(
                """{"allow_login_shell":false,"mcp_servers":{"operator_server":{"enabled":false}},"features":{"apps":false,"computer_use":false,"plugins":false}}""",
            ),
            config,
        )
        sent.filter { it["id"] != null }.forEach { assertEquals(emptyList(), schema.problems("ClientRequest", it), "$it") }
        assertEquals(emptyList(), schema.problems("v2/ConfigReadResponse", FakeAppServer.configReadResult()))
        assertTrue(CodexAppServerSettings().strictMcp, "strict MCP is the default")
    }

    @Test
    fun `m3-20 strict MCP with no MCP server in the config still turns the apps feature off`() {
        val noServers =
            FakeAppServer.configReadResult().jsonObject.let { result ->
                val config = result.getValue("config").jsonObject
                JsonObject(result + ("config" to JsonObject(config - "mcp_servers")))
            }
        val server =
            FakeAppServer.write(dir) {
                strictHandshake(config = noServers)
                turnCompleted()
            }

        runAll(runner(server.command, strictMcp = true))

        val config = received(server)[3].obj("params").obj("config")
        assertEquals(
            CodexJson.format.parseToJsonElement(
                """{"allow_login_shell":false,"mcp_servers":{},"features":{"apps":false,"computer_use":false,"plugins":false}}""",
            ),
            config,
        )
    }

    /**
     * An enabled Codex plugin brings its own MCP servers, such as `cua_repl` of `unified-computer-use`, which
     * `config/read` does not list, so they cannot be disabled by name. Probed on codex 0.167.0: `plugins` off keeps
     * them from starting, `computer_use` off alone does not.
     */
    @Test
    fun `bl-235 under strict MCP thread start turns plugins and computer_use off beside apps, and no feature without it`() {
        val features =
            listOf(true, false).associateWith { strict ->
                val server =
                    FakeAppServer.write(dir.resolve("strict-$strict")) {
                        if (strict) strictHandshake() else handshake()
                        turnCompleted()
                    }

                runAll(runner(server.command, strictMcp = strict))

                val thread = received(server).single { it.string("method") == "thread/start" }
                assertEquals(emptyList(), schema.problems("ClientRequest", thread), "$thread")
                thread.obj("params").obj("config")["features"]
            }

        assertEquals(
            CodexJson.format.parseToJsonElement("""{"apps":false,"computer_use":false,"plugins":false}"""),
            features.getValue(true),
        )
        assertEquals(null, features.getValue(false), "without strict MCP the thread config turns no feature off")
    }

    @Test
    fun `m3-20 strict MCP refuses to start when config read fails, rather than run with the operator's servers`() {
        val server =
            FakeAppServer.write(dir) {
                awaitClient()
                response(1, FakeAppServer.initializeResult())
                awaitClient()
                awaitClient()
                error(2, -32600, "config/read is not available")
            }

        val events = runAll(runner(server.command, strictMcp = true))

        val failed = assertIs<RunnerEvent.TurnFailed>(events.last(), "$events")
        assertEquals("response_error: config/read failed with code -32600: config/read is not available", failed.reason)
        assertEquals(listOf("initialize", "initialized", "config/read"), received(server).map { it.string("method") })
    }

    /**
     * The name is kept from attempt 1 (the deleted_tests guard counts a rename as a deletion). Since send back 2 of
     * pull request #104, thread start always carries `allow_login_shell: false`, so with strict MCP off its `config`
     * holds that key alone, with no MCP server and no feature.
     */
    @Test
    fun `m3-20 with strict MCP off there is no config read and thread start carries no config`() {
        val server =
            FakeAppServer.write(dir) {
                handshake()
                turnCompleted()
            }

        runAll(runner(server.command, strictMcp = false))

        val sent = received(server)
        assertEquals(listOf("initialize", "initialized", "thread/start", "turn/start"), sent.map { it.string("method") })
        assertEquals(CodexJson.format.parseToJsonElement("""{"allow_login_shell":false}"""), sent[2].obj("params")["config"])
    }

    @Test
    fun `m3-20 every thread start turns the login shell off, so a profile export never reaches an agent command`() {
        val threadConfigs =
            listOf(true, false).map { strict ->
                val server =
                    FakeAppServer.write(dir.resolve("strict-$strict")) {
                        if (strict) strictHandshake() else handshake()
                        turnCompleted()
                    }

                runAll(runner(server.command, strictMcp = strict))

                val thread = received(server).single { it.string("method") == "thread/start" }
                assertEquals(emptyList(), schema.problems("ClientRequest", thread), "$thread")
                thread.obj("params").obj("config")
            }

        threadConfigs.forEach { config -> assertEquals(JsonPrimitive(false), config["allow_login_shell"], "$config") }
    }

    @Test
    fun `m3-20 thread start and turn start ask Codex for approvals with the untrusted policy`() {
        val server =
            FakeAppServer.write(dir) {
                handshake()
                turnCompleted()
            }

        runAll(runner(server.command))

        val (_, _, thread, turn) = received(server)
        assertEquals("untrusted", thread.obj("params").string("approvalPolicy"))
        assertEquals("untrusted", turn.obj("params").string("approvalPolicy"))
    }

    @Test
    fun `bl-135 a workspace or operator exec policy rule that allows git push fails the session before the app server starts`() {
        val rules = listOf(workspace.resolve(".codex/rules/agent.rules"), home.resolve(".codex/rules/default.rules"))

        rules.forEachIndexed { i, file ->
            file.parent.createDirectories()
            file.writeText("prefix_rule(pattern=[\"git\", \"push\"], decision=\"allow\")\n")
            val server =
                FakeAppServer.write(dir.resolve("rules-$i")) {
                    handshake()
                    turnCompleted()
                }

            val events = runAll(runner(server.command))

            val failed = assertIs<RunnerEvent.TurnFailed>(events.last(), "$events")
            assertTrue(failed.reason.startsWith("exec_policy_rule: $file allows the denied command git push"), failed.reason)
            assertEquals(null, failed.exitCode)
            assertTrue(events.first() is RunnerEvent.SessionStarted, "$events")
            assertFalse(server.received.exists(), "the app server never started")
            file.deleteExisting()
        }
    }

    // Helpers.

    private fun decision(value: String): JsonObject = buildJsonObject { put("decision", value) }

    private fun readAction(path: String): JsonObject =
        buildJsonObject {
            put("type", "read")
            put("command", "python3 read.py")
            put("name", "check.sh")
            put("path", path)
        }

    /** Runs a turn whose server asks to approve [command]; the turn's events and Loop's answer. */
    private fun commandApproval(
        command: String?,
        holdoutDir: Path? = null,
        subdir: String = "command",
        action: JsonObject? = null,
        kind: String? = null,
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
        readOnly: Boolean = false,
        env: Map<String, String> = emptyMap(),
    ): Pair<List<RunnerEvent>, JsonObject> {
        val params =
            buildJsonObject {
                put("itemId", "item-1")
                put("threadId", FakeAppServer.THREAD_ID)
                put("turnId", FakeAppServer.TURN_ID)
                put("startedAtMs", 1L)
                put("command", command?.let { JsonPrimitive(it) } ?: JsonNull)
                if (kind != null) put("kind", kind)
                put("cwd", workspace.toString())
                if (action != null) put("commandActions", buildJsonArray { add(action) })
            }
        return request(
            "item/commandExecution/requestApproval",
            params,
            holdoutDir,
            subdir,
            denyList = denyList,
            readOnly = readOnly,
            env = env,
        )
    }

    /**
     * Runs a turn whose server starts a file change item with [changes] (none when null), then asks to approve it;
     * [movePath] moves the first change, [patchUpdate] adds a change in an `item/fileChange/patchUpdated`.
     */
    private fun fileChangeApproval(
        changes: List<String>?,
        holdoutDir: Path? = null,
        movePath: String? = null,
        patchUpdate: String? = null,
        grantRoot: String? = null,
        subdir: String = "file-change",
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
    ): Pair<List<RunnerEvent>, JsonObject> {
        fun change(
            path: String,
            move: String?,
        ) = buildJsonObject {
            put("path", path)
            put("diff", "@@ -1 +1 @@\n-a\n+b\n")
            putJsonObject("kind") {
                put("type", "update")
                put("move_path", move?.let { JsonPrimitive(it) } ?: JsonNull)
            }
        }
        val started =
            changes?.let {
                buildJsonObject {
                    put("method", "item/started")
                    putJsonObject("params") {
                        put("threadId", FakeAppServer.THREAD_ID)
                        put("turnId", FakeAppServer.TURN_ID)
                        put("startedAtMs", 1L)
                        putJsonObject("item") {
                            put("type", "fileChange")
                            put("id", "item-1")
                            put("status", "inProgress")
                            put("changes", JsonArray(it.mapIndexed { i, path -> change(path, movePath.takeIf { i == 0 }) }))
                        }
                    }
                }
            }
        val updated =
            patchUpdate?.let {
                buildJsonObject {
                    put("method", "item/fileChange/patchUpdated")
                    putJsonObject("params") {
                        put("threadId", FakeAppServer.THREAD_ID)
                        put("turnId", FakeAppServer.TURN_ID)
                        put("itemId", "item-1")
                        put("changes", buildJsonArray { add(change(it, null)) })
                    }
                }
            }
        listOfNotNull(started, updated).forEach { assertEquals(emptyList(), schema.problems("ServerNotification", it), "$it") }
        val params =
            buildJsonObject {
                put("itemId", "item-1")
                put("threadId", FakeAppServer.THREAD_ID)
                put("turnId", FakeAppServer.TURN_ID)
                put("startedAtMs", 1L)
                if (grantRoot != null) put("grantRoot", grantRoot)
            }
        return request(
            "item/fileChange/requestApproval",
            params,
            holdoutDir,
            subdir,
            before = listOfNotNull(started, updated),
            denyList = denyList,
        )
    }

    private fun execParams(command: List<String>): JsonObject =
        buildJsonObject {
            put("callId", "call-1")
            put("conversationId", FakeAppServer.THREAD_ID)
            put("cwd", workspace.toString())
            put("command", JsonArray(command.map { JsonPrimitive(it) }))
            put("parsedCmd", buildJsonArray { })
        }

    private fun legacy(
        method: String,
        params: JsonObject,
        subdir: String,
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
    ): JsonObject = legacyRun(method, params, subdir, denyList).second

    /** Runs a turn whose server sends the older approval [method]; the turn's events and Loop's answer. */
    private fun legacyRun(
        method: String,
        params: JsonObject,
        subdir: String,
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
        checked: Boolean = true,
    ): Pair<List<RunnerEvent>, JsonObject> {
        val (events, answer) = request(method, params, holdout, subdir, denyList = denyList, checked = checked)
        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        return events to answer
    }

    /**
     * Runs a turn whose server writes the [before] notifications, then the request [method] with id 7 and [params],
     * waits for one client line, then completes the turn, the attempt's env [env]. Returns the turn's events and Loop's
     * answer to id 7: its `result`, or its `error` when [error]. The request is checked against the pinned schema unless
     * not [checked].
     */
    private fun request(
        method: String,
        params: JsonObject,
        holdoutDir: Path? = null,
        subdir: String = "request",
        before: List<JsonObject> = emptyList(),
        error: Boolean = false,
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
        readOnly: Boolean = false,
        env: Map<String, String> = emptyMap(),
        checked: Boolean = true,
    ): Pair<List<RunnerEvent>, JsonObject> {
        if (checked) {
            assertEquals(emptyList(), schema.problems("ServerRequest", serverRequest(7, method, params)), "the fake's request is not valid")
        }
        val server =
            FakeAppServer.write(dir.resolve(subdir)) {
                handshake()
                before.forEach { raw(it.toString()) }
                serverRequest(7, method, params)
                awaitClient()
                turnCompleted()
            }

        val events = runAll(runner(server.command, holdoutDir = holdoutDir, denyList = denyList, readOnly = readOnly), env)

        val answer = received(server).single { it["id"]?.jsonPrimitive?.content == "7" }
        assertEquals(null, answer["method"], "an answer has no method: $answer")
        return events to (if (error) answer.obj("error") else answer.obj("result"))
    }

    private fun serverRequest(
        id: Long,
        method: String,
        params: JsonObject,
    ): JsonElement = CodexJson.format.parseToJsonElement(FakeAppServer.serverRequestLine(id, method, params))

    private fun loopLines(events: List<RunnerEvent>): List<String> =
        events.filterIsInstance<RunnerEvent.Output>().filter { it.stream == Stream.Stderr && it.line.startsWith("loop: ") }.map { it.line }

    private fun runner(
        command: String,
        holdoutDir: Path? = null,
        strictMcp: Boolean = false,
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
        readOnly: Boolean = false,
    ): CodexAppServerRunner =
        CodexAppServerRunner(
            // Strict MCP adds config/read to the startup; the tests of other requests leave it out, the strict tests set it.
            CodexAppServerSettings(
                command,
                turnTimeout = 10.seconds,
                readTimeout = FakeAppServer.READ_TIMEOUT,
                strictMcp = strictMcp,
                holdoutDir = holdoutDir,
                readOnly = readOnly,
                denyList = denyList,
            ),
            hostEnv = mapOf("PATH" to System.getenv("PATH"), "HOME" to home.toString()),
            allowedEnvNames = emptySet(),
            addedEnv = emptyMap(),
            launchProcess = ProcessGroupLauncher()::launch,
            loopVersion = "test-build",
        )

    private fun runAll(
        runner: CodexAppServerRunner,
        env: Map<String, String> = emptyMap(),
    ): List<RunnerEvent> =
        CompletableFuture
            .supplyAsync { runBlocking { runner.run(context(env), "Work on c-01").toList() } }
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun received(server: FakeAppServer): List<JsonObject> =
        server.received.readLines().map { CodexJson.format.parseToJsonElement(it).jsonObject }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.content

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun isTerminal(event: RunnerEvent): Boolean =
        event is RunnerEvent.TurnCompleted || event is RunnerEvent.TurnFailed || event is RunnerEvent.TurnInputRequired

    private fun context(env: Map<String, String> = emptyMap()): AttemptContext =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("project-1"),
            issue =
                Issue(
                    id = "issue-1",
                    identifier = "c-01",
                    title = "Codex",
                    state = "todo",
                    priority = null,
                    labels = emptyList(),
                    blockedBy = emptyList(),
                    description = null,
                    createdAt = null,
                ),
            attemptId = AttemptId("attempt-1"),
            workspace = workspace,
            env = env,
        )

    /** A workflow entry whose programs are relative paths, as `deny:` may give them. */
    private val relative = DenyEntry("rel", DenyClass.Violation, listOf("scripts/deploy.sh prod", "bin/rails db:drop"))

    private fun denials(events: List<RunnerEvent>): List<RunnerEvent.PolicyDenied> = events.filterIsInstance<RunnerEvent.PolicyDenied>()

    /** Asserts that [events] hold one [RunnerEvent.PolicyDenied], [id] for [command], before the turn's terminal event. */
    private fun assertDenied(
        id: String,
        command: String,
        events: List<RunnerEvent>,
    ) {
        val denial = denials(events).singleOrNull() ?: throw AssertionError("one policy_denied for $command: $events")
        assertEquals(id, denial.id, command)
        assertEquals(command, denial.command)
        assertEquals(FakeAppServer.TURN_ID, denial.turnId.value, command)
        assertTrue(events.indexOf(denial) < events.indexOfFirst(::isTerminal), "the event comes before the terminal one: $events")
    }

    private companion object {
        const val TIMEOUT_SECONDS = 30L

        /** The built in entries as `loop.core.sandbox.DenyList` hands them over, then one a workflow added. */
        val DENY_LIST =
            DenyListFixture.BUILT_IN +
                DenyEntry("deploy", DenyClass.Violation, listOf("make deploy"), executables = listOf("/opt/tools/deploy"))
    }
}
