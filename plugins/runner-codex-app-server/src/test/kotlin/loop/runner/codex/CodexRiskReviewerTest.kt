package loop.runner.codex

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import loop.api.FakeRunnerSandbox
import loop.api.LedgerTokens
import loop.api.RiskReview
import loop.api.RiskReviewError
import loop.api.RiskReviewRequest
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.runner.codex.protocol.CodexJson
import loop.runner.codex.protocol.v2.TurnStatus
import loop.runner.codex.schema.PinnedSchema
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * bl-214: the merge risk reviewer of Codex. It runs one turn of the Codex app server in the issue workspace with the
 * model of `risk.reviewer`, on the read-only sandbox, declining every command and file change approval, and answers with
 * the text of the turn's last agent message and the session's tokens. Each server is a [FakeAppServer]; every request
 * Loop writes is checked against the pinned schema.
 */
class CodexRiskReviewerTest {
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

    private val verdict = """{"dimensions":{"blast_radius":"low"}}"""

    @Test
    fun `bl-214 the answer is the text of the final agent message, with the session tokens and no cost`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                notification(agentMessage("msg-1", "Reading the diff first.", "commentary"))
                notification(agentMessage("msg-2", verdict, "final_answer"))
                raw(USAGE)
                turnCompleted()
            }

        val review = review(server).getOrThrow()

        assertEquals(RiskReview(verdict, LedgerTokens(3_119, 5, 12_288, 0), null), review)
    }

    @Test
    fun `bl-214 the thread runs the reviewer model on the read-only sandbox, the prompt as its only input, in the workspace`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                notification(agentMessage("msg-1", verdict, "final_answer"))
                turnCompleted()
            }

        review(server, model = "gpt-6.1-sol").getOrThrow()

        val lines = received(server)
        val thread = lines.single { it["method"]?.jsonPrimitive?.content == "thread/start" }
        val turn = lines.single { it["method"]?.jsonPrimitive?.content == "turn/start" }
        val threadParams = thread.getValue("params").jsonObject
        val turnParams = turn.getValue("params").jsonObject
        assertEquals("gpt-6.1-sol", threadParams.getValue("model").jsonPrimitive.content)
        assertEquals("read-only", threadParams.getValue("sandbox").jsonPrimitive.content)
        assertEquals("untrusted", threadParams.getValue("approvalPolicy").jsonPrimitive.content)
        assertEquals(workspace.toAbsolutePath().toString(), threadParams.getValue("cwd").jsonPrimitive.content)
        assertEquals(
            "readOnly",
            turnParams
                .getValue("sandboxPolicy")
                .jsonObject
                .getValue("type")
                .jsonPrimitive.content,
        )
        assertEquals("untrusted", turnParams.getValue("approvalPolicy").jsonPrimitive.content)
        assertContains(turnParams.getValue("input").toString(), "Review this pull request.")
        assertEquals(emptyList(), schema.problems("v2/ThreadStartParams", threadParams))
        assertEquals(emptyList(), schema.problems("v2/TurnStartParams", turnParams))
        assertTrue("dynamicTools" !in threadParams, "a reviewer declares no Loop tool: $threadParams")
    }

    @Test
    fun `Loop-361 a review with no tools, the guard's, turns off the shell, the image viewer and the web search`() {
        for (tools in listOf(false, true)) {
            val server =
                FakeAppServer.write(dir.resolve("tools-$tools").createDirectories()) {
                    strictHandshake()
                    notification(agentMessage("msg-1", verdict, "final_answer"))
                    turnCompleted()
                }

            reviewWith(CodexAppServerSettings(server.command, readTimeout = FakeAppServer.READ_TIMEOUT), tools = tools).getOrThrow()

            val params = received(server).single { it["method"]?.jsonPrimitive?.content == "thread/start" }.getValue("params").jsonObject
            val config = params.getValue("config").jsonObject
            val features = config.getValue("features").jsonObject
            val off = listOf("shell_tool", "unified_exec", "view_image")
            if (tools) {
                assertTrue(off.none { it in features }, "the merge risk reviewer keeps its tools: $features")
                assertTrue("web_search" !in config, "$config")
            } else {
                off.forEach { assertEquals(false, features.getValue(it).jsonPrimitive.boolean, "$it in $features") }
                assertEquals(false, features.getValue("apps").jsonPrimitive.boolean, "the strict features stay off: $features")
                assertEquals("disabled", config.getValue("web_search").jsonPrimitive.content)
            }
            assertEquals(emptyList(), schema.problems("v2/ThreadStartParams", params))
        }
    }

    @Test
    fun `Loop-361 a review with no tools turns every MCP server off even with strict_mcp false`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                notification(agentMessage("msg-1", verdict, "final_answer"))
                turnCompleted()
            }
        val lenient = CodexAppServerSettings(server.command, readTimeout = FakeAppServer.READ_TIMEOUT, strictMcp = false)

        reviewWith(lenient, tools = false).getOrThrow()

        val lines = received(server)
        assertEquals(1, lines.count { it["method"]?.jsonPrimitive?.content == "config/read" }, "the MCP servers are read: $lines")
        val params = lines.single { it["method"]?.jsonPrimitive?.content == "thread/start" }.getValue("params").jsonObject
        val servers =
            params
                .getValue("config")
                .jsonObject
                .getValue("mcp_servers")
                .jsonObject
        assertTrue(servers.isNotEmpty(), "$params")
        servers.values.forEach {
            assertEquals(
                false,
                it.jsonObject
                    .getValue("enabled")
                    .jsonPrimitive.boolean,
                "$servers",
            )
        }
        assertEquals(emptyList(), schema.problems("v2/ThreadStartParams", params))
    }

    @Test
    fun `bl-214 every command approval is declined, even a plain read, so the reviewer never runs what Codex does not hold safe`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                serverRequest(7, "item/commandExecution/requestApproval", commandApproval("./gradlew test"))
                awaitClient()
                serverRequest(8, "item/commandExecution/requestApproval", commandApproval("touch notes.txt"))
                awaitClient()
                notification(agentMessage("msg-1", verdict, "final_answer"))
                turnCompleted()
            }

        assertEquals(verdict, review(server).getOrThrow().text)

        assertEquals(listOf(decision("decline"), decision("decline")), answers(server, 7, 8))
        answers(server, 7, 8).forEach { assertEquals(emptyList(), schema.problems("CommandExecutionRequestApprovalResponse", it)) }
    }

    @Test
    fun `bl-214 a file change approval and the older approval forms are declined`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                raw(fileChangeStarted("item-1", "${workspace.toAbsolutePath()}/src/Main.kt"))
                serverRequest(7, "item/fileChange/requestApproval", fileChangeApproval("item-1"))
                awaitClient()
                serverRequest(8, "execCommandApproval", execApproval(listOf("ls", "-la")))
                awaitClient()
                serverRequest(9, "applyPatchApproval", patchApproval("${workspace.toAbsolutePath()}/src/Main.kt"))
                awaitClient()
                notification(agentMessage("msg-1", verdict, "final_answer"))
                turnCompleted()
            }

        review(server).getOrThrow()

        val (fileChange, exec, patch) = answers(server, 7, 8, 9)
        assertEquals(decision("decline"), fileChange)
        assertTrue("denied" in exec.getValue("decision").jsonObject, "$exec")
        assertTrue("denied" in patch.getValue("decision").jsonObject, "$patch")
        assertEquals(emptyList(), schema.problems("FileChangeRequestApprovalResponse", fileChange))
        assertEquals(emptyList(), schema.problems("ExecCommandApprovalResponse", exec))
        assertEquals(emptyList(), schema.problems("ApplyPatchApprovalResponse", patch))
    }

    @Test
    fun `bl-214 a read of the holdout folder is declined, the rejection naming the holdout, never the folder`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                serverRequest(7, "execCommandApproval", execApproval(listOf("python3", "-c", "print(open('$holdout/check.sh').read())")))
                awaitClient()
                notification(agentMessage("msg-1", verdict, "final_answer"))
                turnCompleted()
            }

        review(server, holdoutDir = holdout).getOrThrow()

        val rejection =
            answers(server, 7)
                .single()
                .getValue("decision")
                .jsonObject
                .getValue("denied")
                .jsonObject
                .getValue("rejection")
                .jsonPrimitive.content
        assertContains(rejection, "holdout folder")
        assertTrue(holdout.toString() !in rejection, rejection)
    }

    @Test
    fun `bl-214 a failed turn is a crash naming the turn failure`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                turnCompleted(status = TurnStatus.FAILED, error = "model refused")
            }

        val error = assertIs<RiskReviewError.Crashed>(review(server).exceptionOrNull())

        assertContains(error.message.orEmpty(), "turn_failed")
        assertContains(error.message.orEmpty(), "model refused")
    }

    @Test
    fun `bl-214 a turn with no agent message is a crash`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                turnCompleted()
            }

        val error = assertIs<RiskReviewError.Crashed>(review(server).exceptionOrNull())

        assertContains(error.message.orEmpty(), "no answer")
    }

    @Test
    fun `bl-214 a turn past the timeout is a timeout, and the app server is stopped`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                shell("sleep 30")
                turnCompleted()
            }

        val started = System.nanoTime()
        val error = assertIs<RiskReviewError.Timeout>(review(server, timeoutMs = 1_500).exceptionOrNull())

        assertContains(error.message.orEmpty(), "1500 ms")
        assertTrue((System.nanoTime() - started) / 1_000_000 < 20_000, "the review did not wait for the sleeping server")
    }

    @Test
    fun `the denials of a reviewer stopped at the timeout are read`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                shell("sleep 30")
                turnCompleted()
            }
        val reads = AtomicInteger()
        val fake = FakeRunnerSandbox(dir.resolve("loop-home"))
        val sandbox =
            object : RunnerSandbox by fake {
                override val sandbox: Sandbox =
                    object : Sandbox by fake.sandbox {
                        override fun wrap(
                            command: SandboxCommand,
                            profile: SandboxProfile,
                        ): SandboxedCommand {
                            val wrapped = fake.sandbox.wrap(command, profile)
                            return object : SandboxedCommand by wrapped {
                                override fun denials(): List<SandboxDenial> = wrapped.denials().also { reads.incrementAndGet() }
                            }
                        }
                    }
            }

        val review =
            CompletableFuture
                .supplyAsync {
                    runBlocking {
                        CodexRiskReviewer(
                            CodexAppServerSettings(server.command, readTimeout = FakeAppServer.READ_TIMEOUT),
                            mapOf("PATH" to System.getenv("PATH"), "HOME" to home.toString()),
                            runnerSandbox = sandbox,
                        ).review(RiskReviewRequest(workspace, "gpt-6.1-sol", "Review this pull request.", 3_000))
                    }
                }.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

        assertIs<RiskReviewError.Timeout>(review.exceptionOrNull())
        assertEquals(1, reads.get())
    }

    @Test
    fun `bl-214 a command that cannot start is a crash`() {
        val error =
            assertIs<RiskReviewError.Crashed>(
                reviewWith(CodexAppServerSettings(command = "${dir.resolve("no-such-codex")} app-server")).exceptionOrNull(),
            )

        assertContains(error.message.orEmpty(), "agent_not_found")
    }

    @Test
    fun `bl-214 the reviewer names its command, never its env`() {
        val reviewer = CodexRiskReviewer(CodexAppServerSettings(command = "/opt/codex app-server"), mapOf("OPENAI_API_KEY" to "sk-secret"))

        assertEquals("CodexRiskReviewer(command=/opt/codex app-server)", reviewer.toString())
        assertNull(Regex("sk-secret").find(reviewer.toString()))
    }

    @Test
    fun `m5-21 in the sandbox the reviewer runs in its read only profile, on an ephemeral full access thread, denials to the seam`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                serverRequest(7, "item/commandExecution/requestApproval", commandApproval("touch notes.txt"))
                awaitClient()
                notification(agentMessage("msg-1", verdict, "final_answer"))
                turnCompleted()
            }
        val denial = SandboxDenial("file-write-create", workspace.resolve("notes.txt").toString())
        val read = mutableListOf<List<SandboxDenial>>()
        val fake = FakeRunnerSandbox(dir.resolve("loop-home"), listOf(denial))
        val sandbox =
            object : RunnerSandbox by fake {
                override val sandbox: Sandbox =
                    object : Sandbox by fake.sandbox {
                        override fun wrap(
                            command: SandboxCommand,
                            profile: SandboxProfile,
                        ): SandboxedCommand {
                            val wrapped = fake.sandbox.wrap(command, profile)
                            return object : SandboxedCommand by wrapped {
                                override fun denials(): List<SandboxDenial> = wrapped.denials().also { read += it }
                            }
                        }
                    }
            }
        val host = mapOf("PATH" to System.getenv("PATH"), "HOME" to home.toString())

        val review =
            CompletableFuture
                .supplyAsync {
                    runBlocking {
                        CodexRiskReviewer(
                            CodexAppServerSettings(server.command, readTimeout = FakeAppServer.READ_TIMEOUT),
                            host,
                            runnerSandbox = sandbox,
                        ).review(RiskReviewRequest(workspace, "gpt-6.1-sol", "Review this pull request.", 30_000))
                    }
                }.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

        assertEquals(verdict, review.getOrThrow().text)
        val wrapped = fake.sandbox.wrapped.single()
        assertEquals(workspace, wrapped.command.cwd)
        val process = fake.processes.single()
        assertEquals(CodexSandbox(sandbox).needs(CodexSandbox.Folder(process.temp)), process.needs, "the reviewer's needs")
        assertTrue(process.needs.stateFolders.isEmpty(), "no writable folder of the owner's Codex home: ${process.needs}")
        assertTrue(process.temp.resolve("codex/config.toml") in process.needs.config, "${process.needs}")
        assertEquals(
            process.temp.resolve("codex").toString(),
            wrapped.command.environment[CodexSandbox.CODEX_HOME],
            "the review's own home",
        )
        assertEquals(process.temp.resolve("codex").toString(), wrapped.command.environment[CodexSandbox.SQLITE_HOME])
        assertEquals(process.temp.resolve("tmp").toString(), wrapped.command.environment["TMPDIR"])
        assertFalse(process.temp.exists(), "its folder is gone with the review")
        assertEquals(listOf(listOf(denial)), read, "the denials are read through the seam once the reviewer ended")
        val params = received(server).single { it["method"]?.jsonPrimitive?.content == "thread/start" }.getValue("params").jsonObject
        assertEquals("danger-full-access", params.getValue("sandbox").jsonPrimitive.content, "Codex's read-only fails nested")
        assertEquals(true, params.getValue("ephemeral").jsonPrimitive.boolean, "no rollout in the shared Codex home")
        assertEquals("untrusted", params.getValue("approvalPolicy").jsonPrimitive.content)
        val config = params.getValue("config").jsonObject
        assertEquals(0, config.getValue("project_doc_max_bytes").jsonPrimitive.int, "no AGENTS.md of the workspace is loaded")
        assertEquals(
            false,
            config
                .getValue("skills")
                .jsonObject
                .getValue("include_instructions")
                .jsonPrimitive.boolean,
            "no skill of the workspace is loaded",
        )
        assertEquals(emptyList(), schema.problems("v2/ThreadStartParams", params))
        val turn = received(server).single { it["method"]?.jsonPrimitive?.content == "turn/start" }.getValue("params").jsonObject
        assertEquals(
            "dangerFullAccess",
            turn
                .getValue("sandboxPolicy")
                .jsonObject
                .getValue("type")
                .jsonPrimitive.content,
        )
        assertEquals(listOf(decision("decline")), answers(server, 7), "an approval is still declined")
    }

    @Test
    fun `in the sandbox git finds no repository, so no git setting of the workspace reaches the reviewer`() {
        val probe = repositoryWithSettings()
        val ran = dir.resolve("ran.txt")
        val control = dir.resolve("control.txt")
        val codes = dir.resolve("codes.txt")
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                shell("RAN='$ran' sh '$probe' > '$codes' 2>/dev/null")
                // The control: with no GIT_DIR the same commands run the programs, so an empty record above means something.
                shell("env -u GIT_DIR RAN='$control' sh '$probe' > /dev/null 2>&1")
                notification(agentMessage("msg-1", verdict, "final_answer"))
                turnCompleted()
            }

        val review =
            CompletableFuture
                .supplyAsync {
                    runBlocking {
                        CodexRiskReviewer(
                            CodexAppServerSettings(server.command, readTimeout = FakeAppServer.READ_TIMEOUT),
                            mapOf("PATH" to System.getenv("PATH"), "HOME" to home.toString()),
                            runnerSandbox = FakeRunnerSandbox(dir.resolve("loop-home")),
                        ).review(RiskReviewRequest(workspace, "gpt-6.1-sol", "Review this pull request.", 60_000))
                    }
                }.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

        assertEquals(verdict, review.getOrThrow().text)
        assertEquals(
            setOf("fsmonitor", "external", "textconv", "clean", "nested-fsmonitor"),
            control.readLines().toSet(),
            "the control runs each program the workspace sets",
        )
        assertFalse(ran.exists(), "a git command of the reviewer ran a program the workspace sets")
        assertTrue(codes.readLines().let { it.size == GIT_COMMANDS.size && "0" !in it }, "git found a repository: ${codes.readText()}")
    }

    @Test
    fun `m5-21 a review folder that cannot be deleted is said on stderr, never swallowed`() {
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                // The review's folder, the parent of its TMPDIR, can no longer lose its entries.
                shell("chmod 500 \"${'$'}TMPDIR/..\"")
                notification(agentMessage("msg-1", verdict, "final_answer"))
                turnCompleted()
            }
        val fake = FakeRunnerSandbox(dir.resolve("loop-home"))
        val warnings = mutableListOf<String>()
        val host = mapOf("PATH" to System.getenv("PATH"), "HOME" to home.toString())

        val review =
            runBlocking {
                CodexRiskReviewer(
                    CodexAppServerSettings(server.command, readTimeout = FakeAppServer.READ_TIMEOUT),
                    host,
                    runnerSandbox = fake,
                    warn = { warnings += it },
                ).review(RiskReviewRequest(workspace, "gpt-6.1-sol", "Review this pull request.", 30_000))
            }

        val folder = fake.processes.single().temp
        try {
            assertEquals(verdict, review.getOrThrow().text, "the review still answers")
            assertEquals(1, warnings.size, "$warnings")
            assertTrue(warnings.single().startsWith("loop: could not delete the codex review folder $folder: "), "$warnings")
        } finally {
            folder.toFile().setWritable(true, true)
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun `m5-21 a link the reviewer planted in its folder is deleted, never followed`() {
        val outside = dir.resolve("outside").createDirectories()
        outside.resolve("kept.txt").writeText("kept\n")
        val server =
            FakeAppServer.write(dir) {
                strictHandshake()
                // The reviewer's profile writes its folder: a link to a folder outside it, in a folder and at the top.
                shell(
                    "mkdir -p \"${'$'}TMPDIR/../nested\" && ln -s '$outside' \"${'$'}TMPDIR/../nested/link\" && ln -s '$outside' \"${'$'}TMPDIR/../link\"",
                )
                notification(agentMessage("msg-1", verdict, "final_answer"))
                turnCompleted()
            }
        val fake = FakeRunnerSandbox(dir.resolve("loop-home"))
        val warnings = mutableListOf<String>()
        val host = mapOf("PATH" to System.getenv("PATH"), "HOME" to home.toString())

        val review =
            runBlocking {
                CodexRiskReviewer(
                    CodexAppServerSettings(server.command, readTimeout = FakeAppServer.READ_TIMEOUT),
                    host,
                    runnerSandbox = fake,
                    warn = { warnings += it },
                ).review(RiskReviewRequest(workspace, "gpt-6.1-sol", "Review this pull request.", 30_000))
            }

        assertEquals(verdict, review.getOrThrow().text)
        assertFalse(
            fake.processes
                .single()
                .temp
                .exists(),
            "the review folder is gone",
        )
        assertEquals("kept\n", outside.resolve("kept.txt").readText(), "the link's target is untouched")
        assertEquals(emptyList(), warnings)
    }

    @Test
    fun `bl-214 commandOf quotes words so the runner splits them back unchanged`() {
        listOf(
            listOf("/usr/local/bin/codex", "app-server"),
            listOf("/Users/me/My Tools/codex", "app-server", "-c", "model=gpt-6.1-sol"),
            listOf("/tmp/it's here/codex", "app-server"),
        ).forEach { words ->
            assertEquals(words, CodexAppServerSettings(command = CodexAppServerSettings.commandOf(words)).argv, "$words")
        }
    }

    /**
     * Makes [workspace] a repository whose settings name programs, each of which writes its own name to the file `RAN`,
     * with a second repository in it that has a setting of its own. Answers with a script that runs [GIT_COMMANDS] there
     * and prints the exit code of each.
     */
    private fun repositoryWithSettings(): Path {
        val programs = dir.resolve("programs").createDirectories()

        fun program(
            name: String,
            then: String = "",
        ): Path =
            programs.resolve(name).also {
                it.writeText("#!/bin/sh\n[ -z \"${'$'}RAN\" ] || echo $name >> \"${'$'}RAN\"\n$then\n")
                it.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
            }
        workspace.resolve("a.txt").writeText("one\n")
        workspace.resolve("b.bin").writeText("one\n")
        workspace.resolve(".gitattributes").writeText("*.txt filter=own\n*.bin diff=own\n")
        git(workspace, "init", "--quiet")
        git(workspace, "add", ".")
        git(workspace, "commit", "--quiet", "-m", "one")
        workspace.resolve("a.txt").writeText("two\n")
        workspace.resolve("b.bin").writeText("two\n")
        val nested = workspace.resolve("nested").createDirectories()
        nested.resolve("c.txt").writeText("one\n")
        git(nested, "init", "--quiet")
        git(nested, "add", ".")
        git(nested, "commit", "--quiet", "-m", "one")
        workspace.resolve(".gitmodules").writeText("[submodule \"nested\"]\n\tpath = nested\n\turl = ./nested\n\tignore = none\n")
        git(workspace, "add", ".")
        git(workspace, "commit", "--quiet", "-m", "two")
        // As long as the committed text, so git must read the file, through its filter, to tell if it changed.
        workspace.resolve("a.txt").writeText("six\n")
        git(nested, "config", "core.fsmonitor", program("nested-fsmonitor").toString())
        git(workspace, "config", "diff.own.textconv", program("textconv", "cat \"${'$'}1\"").toString())
        git(workspace, "config", "filter.own.clean", program("clean", "cat").toString())
        git(workspace, "config", "diff.external", program("external").toString())
        git(workspace, "config", "core.fsmonitor", program("fsmonitor").toString())
        return programs.resolve("probe.sh").also { script ->
            script.writeText(GIT_COMMANDS.joinToString("\n", postfix = "\n") { "git $it > /dev/null; echo ${'$'}?" })
        }
    }

    private fun git(
        folder: Path,
        vararg args: String,
    ) {
        val process =
            ProcessBuilder(listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.com") + args)
                .directory(folder.toFile())
                .redirectErrorStream(true)
                .apply {
                    environment().keys.removeIf { it.startsWith("GIT_") }
                    environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                    environment()["GIT_CONFIG_NOSYSTEM"] = "1"
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "git ${args.joinToString(" ")}: $output")
    }

    private fun review(
        server: FakeAppServer,
        model: String = "gpt-6.1-sol",
        timeoutMs: Long = 30_000,
        holdoutDir: Path? = null,
    ) = reviewWith(
        CodexAppServerSettings(server.command, readTimeout = FakeAppServer.READ_TIMEOUT, holdoutDir = holdoutDir),
        model,
        timeoutMs,
    )

    private fun reviewWith(
        settings: CodexAppServerSettings,
        model: String = "gpt-6.1-sol",
        timeoutMs: Long = 30_000,
        tools: Boolean = true,
    ) = CompletableFuture
        .supplyAsync {
            runBlocking {
                CodexRiskReviewer(settings, mapOf("PATH" to System.getenv("PATH"), "HOME" to home.toString()))
                    .review(RiskReviewRequest(workspace, model, "Review this pull request.", timeoutMs, tools = tools))
            }
        }.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun received(server: FakeAppServer): List<JsonObject> =
        server.received.readLines().map { CodexJson.format.parseToJsonElement(it).jsonObject }

    /** Loop's answers to the server requests [ids], each its `result`, in order. */
    private fun answers(
        server: FakeAppServer,
        vararg ids: Long,
    ): List<JsonObject> {
        val lines = received(server)
        return ids.map { id -> lines.single { it["id"] == JsonPrimitive(id) && "result" in it }.getValue("result").jsonObject }
    }

    private fun decision(value: String): JsonObject = buildJsonObject { put("decision", value) }

    private fun agentMessage(
        id: String,
        text: String,
        phase: String,
    ) = CodexJson.format.decodeFromString(
        loop.runner.codex.protocol.ServerNotification
            .serializer(),
        buildJsonObject {
            put("method", "item/completed")
            putJsonObject("params") {
                putJsonObject("item") {
                    put("type", "agentMessage")
                    put("id", id)
                    put("text", text)
                    put("phase", phase)
                }
                put("threadId", FakeAppServer.THREAD_ID)
                put("turnId", FakeAppServer.TURN_ID)
                put("completedAtMs", 1L)
            }
        }.toString(),
    )

    private fun commandApproval(command: String): JsonObject =
        buildJsonObject {
            put("itemId", "item-c")
            put("threadId", FakeAppServer.THREAD_ID)
            put("turnId", FakeAppServer.TURN_ID)
            put("startedAtMs", 1L)
            put("command", command)
            put("cwd", workspace.toString())
        }

    private fun fileChangeStarted(
        item: String,
        path: String,
    ): String =
        buildJsonObject {
            put("method", "item/started")
            putJsonObject("params") {
                put("threadId", FakeAppServer.THREAD_ID)
                put("turnId", FakeAppServer.TURN_ID)
                put("startedAtMs", 1L)
                putJsonObject("item") {
                    put("type", "fileChange")
                    put("id", item)
                    put("status", "inProgress")
                    put(
                        "changes",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("path", path)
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
        }.toString()

    private fun fileChangeApproval(item: String): JsonObject =
        buildJsonObject {
            put("itemId", item)
            put("threadId", FakeAppServer.THREAD_ID)
            put("turnId", FakeAppServer.TURN_ID)
            put("startedAtMs", 1L)
        }

    private fun execApproval(command: List<String>): JsonObject =
        buildJsonObject {
            put("conversationId", FakeAppServer.THREAD_ID)
            put("callId", "call-1")
            put("approvalId", JsonNull)
            put("command", buildJsonArray { command.forEach { add(JsonPrimitive(it)) } })
            put("cwd", workspace.toString())
            put("parsedCmd", buildJsonArray {})
        }

    private fun patchApproval(path: String): JsonObject =
        buildJsonObject {
            put("conversationId", FakeAppServer.THREAD_ID)
            put("callId", "call-2")
            putJsonObject("fileChanges") {
                putJsonObject(path) {
                    put("type", "update")
                    put("unified_diff", "@@ -1 +1 @@\n-a\n+b\n")
                    put("move_path", JsonNull)
                }
            }
        }

    private companion object {
        const val TIMEOUT_SECONDS = 60L

        /** What a reviewer reads a change with, the first as Codex 0.167.0 runs it by itself when a turn starts. */
        val GIT_COMMANDS =
            listOf(
                "-c core.hooksPath=/dev/null -c core.fsmonitor=false status --porcelain",
                "status",
                "diff",
                "diff HEAD~1 HEAD",
                "show HEAD",
                "log -p -1",
            )

        /** The recorded `thread/tokenUsage/updated` of `success.jsonl`, on the fake's thread and turn. */
        val USAGE: String =
            """{"method":"thread/tokenUsage/updated","params":{"threadId":"${FakeAppServer.THREAD_ID}",""" +
                """"turnId":"${FakeAppServer.TURN_ID}","tokenUsage":{"total":{"totalTokens":15412,"inputTokens":15407,""" +
                """"cachedInputTokens":12288,"cacheWriteInputTokens":0,"outputTokens":5,"reasoningOutputTokens":0},""" +
                """"last":{"totalTokens":15412,"inputTokens":15407,"cachedInputTokens":12288,"cacheWriteInputTokens":0,""" +
                """"outputTokens":5,"reasoningOutputTokens":0},"modelContextWindow":475000}},"emittedAtMs":1794921218134}"""
    }
}
