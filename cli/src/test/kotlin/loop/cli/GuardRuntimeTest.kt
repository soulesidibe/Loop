package loop.cli

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RiskReviewError
import loop.api.RiskReviewer
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.approvals.GuardQuestion
import loop.core.workflow.WorkflowFile
import loop.runner.acp.AgyAgentHome
import loop.runner.acp.GeminiRiskReviewer
import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.claudecode.ClaudeCodeRiskReviewer
import loop.runner.codex.CodexRiskReviewer
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * m5-36: the guard model's runtime follows the model name of `guard.model`, as `risk.reviewer`'s does (bl-214, bl-205),
 * and the guard runs as a read only reviewer, in a fresh folder outside the operator's checkout.
 */
class GuardRuntimeTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private fun host(): Host =
        Host(
            mapOf("LOOP_HOME" to fixture.loopHome.toString(), "HOME" to fixture.homeDir.toString()),
            launcherProperty = null,
            userHome = "/tmp",
        )

    private fun workflow(guard: String?): WorkflowFile {
        fixture.writeWorkflow(extra = guard?.let { "guard:\n  model: $it\n" }.orEmpty())
        return host().workflowLoader().load(fixture.workflow).getOrThrow()
    }

    private fun executable(
        path: Path,
        text: String = "#!/bin/sh\nexit 0\n",
    ): Path {
        Files.createDirectories(path.parent)
        path.writeText(text)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }

    @Test
    fun `the guard's runtime follows the model name, Claude Code, Codex for a Codex model, agy for a gemini- model`() {
        val bin = root.resolve("bin")
        listOf("claude", "codex", "agy").forEach { executable(bin.resolve(it)) }
        val env = mapOf("PATH" to "$bin", "HOME" to root.toString())
        val cases =
            listOf(
                "claude-haiku-4-5" to RiskReviewerRuntime.ClaudeCode,
                "sonnet" to RiskReviewerRuntime.ClaudeCode,
                "gpt-6.1-sol" to RiskReviewerRuntime.Codex,
                "codex-mini-latest" to RiskReviewerRuntime.Codex,
                "gemini-4-neon-high" to RiskReviewerRuntime.Gemini,
            )
        for ((model, runtime) in cases) {
            val workflow = workflow(model)
            assertEquals(runtime, guardRuntime(workflow), model)
            val reviewer = guardReviewerFor(workflow, hostEnv = env, allowedEnvNames = emptySet())
            when (runtime) {
                RiskReviewerRuntime.ClaudeCode -> assertIs<ClaudeCodeRiskReviewer>(reviewer, model)
                RiskReviewerRuntime.Codex -> assertIs<CodexRiskReviewer>(reviewer, model)
                RiskReviewerRuntime.Gemini -> assertIs<GeminiRiskReviewer>(reviewer, model)
            }
        }
    }

    @Test
    fun `no guard key gives no guard, and a guard whose program cannot be found gives no runtime to run`() {
        val none = workflow(null)
        assertNull(guardRuntime(none))
        assertNull(guardReviewerFor(none, hostEnv = mapOf("PATH" to "$root"), allowedEnvNames = emptySet()))

        val codex = workflow("gpt-6.1-sol")
        val empty = mapOf("PATH" to root.resolve("empty").toString())
        assertNull(guardReviewerFor(codex, hostEnv = empty, allowedEnvNames = emptySet()))
        assertNull(guardModels({ codex }) { wf, model -> guardReviewerFor(wf, model, empty, emptySet()) }.of("gpt-6.1-sol"))
    }

    @Test
    fun `the guard runs read only, in plan mode with read tools only, in a fresh folder outside the checkout, deleted after`() {
        val record = root.resolve("record")
        val claude =
            executable(
                root.resolve("bin/claude"),
                "#!/bin/sh\ncat > /dev/null\n" +
                    "for a in \"$@\"; do echo \"${'$'}a\"; done > '$record.argv'\n" +
                    "pwd -P > '$record.pwd'\n" +
                    "echo '{\"type\":\"result\",\"is_error\":false,\"result\":\"{\\\"decision\\\":\\\"ask_human\\\"}\"}'\n",
            )
        val workflow = workflow("claude-haiku-4-5")
        val env = mapOf("PATH" to "${claude.parent}:/usr/bin:/bin", "HOME" to root.toString())
        val guards = guardModels({ workflow }) { wf, model -> guardReviewerFor(wf, model, env, emptySet()) }
        val guard = guards.of("claude-haiku-4-5") ?: error("no guard for claude-haiku-4-5")

        val answer =
            runBlocking {
                guard.ask(GuardQuestion("Judge this request.", 30.seconds, "default:t-1", "t-1", AttemptId("attempt-1")))
            }

        assertEquals("{\"decision\":\"ask_human\"}", answer.getOrThrow().trim())
        val argv = Path.of("$record.argv").readLines()
        assertEquals("plan", argv[argv.indexOf("--permission-mode") + 1], "$argv")
        // Loop-361: the guard reads only its prompt, so its session has no tool, read tools included.
        assertEquals("", argv[argv.indexOf("--tools") + 1], "$argv")
        assertFalse("--allowedTools" in argv, "$argv")
        assertContains(argv, "--disallowedTools")
        assertEquals("claude-haiku-4-5", argv[argv.indexOf("--model") + 1], "$argv")
        val folder = Path.of(Path.of("$record.pwd").readText().trim())
        val workspaceRoot = workflow.workspaceRoot.toRealPath()
        assertEquals(workspaceRoot, folder.parent, "the guard ran in $folder")
        assertTrue(folder.fileName.toString().startsWith(ReviewerGuardModel.FOLDER_PREFIX), "$folder")
        assertFalse(folder.exists(), "the guard's folder $folder is still there")
        assertEquals(emptyList(), workflow.workspaceRoot.listDirectoryEntries())
    }

    @Test
    fun `under a sandbox the guard runs in the reviewer's read only profile, its denials recorded`() {
        val bin = root.resolve("bin")
        listOf("claude", "codex", "agy").forEach { executable(bin.resolve(it)) }
        val env = mapOf("PATH" to "$bin", "HOME" to root.toString())
        for (model in listOf("claude-haiku-4-5", "gpt-6.1-sol", "gemini-4-neon-high")) {
            val workflow = workflow(model)
            val sandbox = StubRunnerSandbox(fixture.loopHome)
            val denials = ReviewerDenials.Record(ProjectId("p"), null, Redactor.NONE, Clock.System) {}
            assertIs<ReviewerDenials>(
                guardReviewerFor(workflow, hostEnv = env, allowedEnvNames = emptySet(), sandbox = sandbox, denials = denials),
                model,
            )
        }
    }

    @Test
    fun `a Codex and an agy guard start only in the reviewer's read only profile, in the guard's folder, never the agent's`() {
        val bin = root.resolve("bin")
        listOf("codex", "agy").forEach { executable(bin.resolve(it), "#!/bin/sh\necho 'codex-cli 0.130.0'\nexit 0\n") }
        val env = mapOf("PATH" to "$bin:/usr/bin:/bin", "HOME" to root.toString())
        // An empty file where agy's agent keychain is: its unlock runs through the stub sandbox, never `security`.
        AgyAgentHome
            .of(
                fixture.loopHome,
            ).agentKeychain.keychain
            .let { Files.createDirectories(it.parent).resolve(it.fileName).writeText("") }
        for (model in listOf("gpt-6.1-sol", "gemini-4-neon-high")) {
            val workflow = workflow(model)
            val sandbox = StubRunnerSandbox(fixture.loopHome).also { Files.createDirectories(it.userTemp) }
            val guards = guardModels({ workflow }) { wf, name -> guardReviewerFor(wf, name, env, emptySet(), sandbox = sandbox) }
            val guard = guards.of(model) ?: error("no guard for $model")

            val answer = runBlocking { guard.ask(GuardQuestion("Judge this request.", 30.seconds, null, null, AttemptId("a-1"))) }

            assertTrue(answer.isFailure, "$model: the stub sandbox starts no process, so the guard cannot answer")
            assertEquals(emptyList(), sandbox.agents, "$model never runs in the agent's profile")
            val folder =
                sandbox.reviewers.singleOrNull() ?: error("$model: reviewer profiles ${sandbox.reviewers}, ${answer.exceptionOrNull()}")
            assertEquals(workflow.workspaceRoot.toRealPath(), folder.toAbsolutePath().parent.toRealPath(), "$model ran in $folder")
            assertTrue(folder.fileName.toString().startsWith(ReviewerGuardModel.FOLDER_PREFIX), "$folder")
            assertTrue(sandbox.wrapped.isNotEmpty(), "$model: no process was wrapped")
            assertTrue(sandbox.wrapped.all { it == StubRunnerSandbox.REVIEWER }, "$model: wrapped in ${sandbox.wrapped}")
            assertEquals(emptyList(), workflow.workspaceRoot.listDirectoryEntries(), "$model left its folder")
        }
    }

    @Test
    fun `a guard past its time limit is a failure, and its folder is deleted`() {
        val claude = executable(root.resolve("bin/claude"), "#!/bin/sh\npwd -P > '$root/pwd'\nexec sleep 30\n")
        val workflow = workflow("claude-haiku-4-5")
        val env = mapOf("PATH" to "${claude.parent}:/usr/bin:/bin", "HOME" to root.toString())
        val guard =
            guardModels({ workflow }) { wf, model -> guardReviewerFor(wf, model, env, emptySet()) }.of("claude-haiku-4-5")
                ?: error("no guard")

        val answer = runBlocking { guard.ask(GuardQuestion("Judge this request.", 1.seconds, null, null, AttemptId("a-1"))) }

        assertIs<RiskReviewError.Timeout>(answer.exceptionOrNull(), "$answer")
        assertTrue(root.resolve("pwd").exists(), "the guard never started")
        assertEquals(emptyList(), workflow.workspaceRoot.listDirectoryEntries())
    }

    @Test
    fun `a guard cancelled while it runs leaves no folder`() {
        val claude = executable(root.resolve("bin/claude"), "#!/bin/sh\npwd -P > '$root/pwd'\nexec sleep 30\n")
        val workflow = workflow("claude-haiku-4-5")
        val env = mapOf("PATH" to "${claude.parent}:/usr/bin:/bin", "HOME" to root.toString())
        val guard =
            guardModels({ workflow }) { wf, model -> guardReviewerFor(wf, model, env, emptySet()) }.of("claude-haiku-4-5")
                ?: error("no guard")

        runBlocking {
            val asking = launch { guard.ask(GuardQuestion("Judge this request.", 30.seconds, null, null, AttemptId("a-1"))) }
            withTimeout(10.seconds) { while (!root.resolve("pwd").exists()) delay(20) }
            asking.cancelAndJoin()
        }

        assertEquals(emptyList(), workflow.workspaceRoot.listDirectoryEntries())
    }

    @Test
    fun `Loop-361 a cancel that lands while the guard's folder is made is rethrown, never a failed guard, and leaves no folder`() {
        val workflow = workflow("claude-haiku-4-5")
        val reviewer = RiskReviewer { error("the guard never runs once cancelled") }
        val question = GuardQuestion("Judge this request.", 30.seconds, null, null, AttemptId("a-1"))

        // Cancelled before the folder is made.
        var before: Result<String>? = null
        runBlocking {
            launch {
                coroutineContext.cancel()
                before = ReviewerGuardModel("claude-haiku-4-5", reviewer, workflow.workspaceRoot).ask(question)
            }.join()
        }
        assertNull(before, "a cancel is no failed guard: $before")

        // Cancelled once the folder exists, so withContext throws on its return.
        var after: Result<String>? = null
        var made: Path? = null
        runBlocking {
            launch {
                val asking = coroutineContext[Job] ?: error("no job")
                val guard =
                    ReviewerGuardModel("claude-haiku-4-5", reviewer, workflow.workspaceRoot) { root ->
                        Files.createTempDirectory(root, ReviewerGuardModel.FOLDER_PREFIX).also {
                            made = it
                            asking.cancel()
                        }
                    }
                after = guard.ask(question)
            }.join()
        }
        assertNull(after, "a cancel is no failed guard: $after")
        assertTrue(made != null, "the folder was never made")
        assertEquals(emptyList(), workflow.workspaceRoot.listDirectoryEntries(), "the guard's folder $made is left behind")
    }

    @Test
    fun `a guard whose program cannot be found is warned about once at the start, a found one is not`() {
        val workflow = workflow("gpt-6.1-sol")
        val warning = guardWarning(workflow, mapOf("PATH" to root.resolve("empty").toString())) ?: error("no warning")
        assertContains(warning, "guard.model is gpt-6.1-sol")
        assertContains(warning, "the operator answers every approval request")
        val bin = root.resolve("bin")
        executable(bin.resolve("codex"))
        assertNull(guardWarning(workflow, mapOf("PATH" to "$bin")))
        assertNull(guardWarning(workflow(null), mapOf("PATH" to root.resolve("empty").toString())))
    }

    @Test
    fun `Loop-361 a Claude Code guard in the sandbox under another runner is refused at start while Claude Code has no login`() {
        fun inSandbox(guard: String?): WorkflowFile {
            fixture.writeWorkflow(extra = guard?.let { "guard:\n  model: $it\n" }.orEmpty(), sandbox = "seatbelt")
            return host().workflowLoader().load(fixture.workflow).getOrThrow()
        }
        val sandbox = StubRunnerSandbox(fixture.loopHome)

        val refusal = claudeCodeLoginRefusal(inSandbox("claude-haiku-4-5"), sandbox, emptyMap()) ?: error("no refusal")

        assertContains(refusal, ClaudeAgentHome.SIGN_IN_COMMAND)
        assertNull(claudeCodeLoginRefusal(inSandbox("gpt-6.1-sol"), sandbox, emptyMap()), "a Codex guard needs no Claude Code login")
        assertNull(claudeCodeLoginRefusal(inSandbox(null), sandbox, emptyMap()), "no guard, a command runner")
        assertNull(claudeCodeLoginRefusal(workflow("claude-haiku-4-5"), sandbox, emptyMap()), "no sandbox")
    }

    @Test
    fun `Loop-361 a reload that names a guard that cannot run warns, once`() {
        val none = workflow(null)
        val codex = workflow("gpt-6.1-sol")
        val empty = mapOf("PATH" to root.resolve("empty").toString())

        val warnings = reloadWarnings(none, codex, empty).filter { "guard.model" in it }

        assertEquals(1, warnings.size, "$warnings")
        assertContains(warnings.single(), "the operator answers every approval request")
        assertEquals(emptyList(), reloadWarnings(codex, workflow("gpt-6.1-sol"), empty).filter { "guard.model" in it })
    }

    @Test
    fun `Loop-361 the guard's sandbox is built once per workflow load, not at each question`() {
        val claude =
            executable(
                root.resolve("bin/claude"),
                "#!/bin/sh\ncat > /dev/null\necho '{\"type\":\"result\",\"is_error\":false,\"result\":\"{}\"}'\n",
            )
        val env = mapOf("PATH" to "${claude.parent}:/usr/bin:/bin", "HOME" to root.toString())
        var current = workflow("claude-haiku-4-5")
        val built = CopyOnWriteArrayList<WorkflowFile>()
        val sandboxes = PerWorkflow { wf: WorkflowFile -> built.add(wf).let { null as RunnerSandbox? } }
        val guards =
            guardModels({ current }) { wf, model -> guardReviewerFor(wf, model, env, emptySet(), sandbox = sandboxes.of(wf)) }
        val question = GuardQuestion("Judge this request.", 30.seconds, null, null, AttemptId("a-1"))

        runBlocking {
            repeat(3) { guards.of("claude-haiku-4-5")!!.ask(question).getOrThrow() }
            current = workflow("claude-haiku-4-5")
            repeat(2) { guards.of("claude-haiku-4-5")!!.ask(question).getOrThrow() }
        }

        assertEquals(2, built.size, "one build per workflow load")
        assertTrue(built[0] !== built[1])
    }

    @Test
    fun `the start login checks cover the guard's runtime`() {
        assertEquals(setOf(RiskReviewerRuntime.Codex), reviewerRuntimes(workflow("gpt-6.1-sol")))
        assertEquals(setOf(RiskReviewerRuntime.Gemini), reviewerRuntimes(workflow("gemini-4-neon-high")))
        assertEquals(emptySet(), reviewerRuntimes(workflow(null)))
    }

    private fun channelWorkflow(
        comments: Boolean,
        reader: String? = null,
    ): WorkflowFile {
        val channel = "channel:\n  comments: $comments\n" + reader?.let { "  reader: $it\n" }.orEmpty()
        fixture.writeWorkflow(extra = channel)
        return host().workflowLoader().load(fixture.workflow).getOrThrow()
    }

    @Test
    fun `Loop-469 the start login checks cover the comment reader while channel comments is on, never when it is off`() {
        assertEquals(setOf(RiskReviewerRuntime.ClaudeCode), reviewerRuntimes(channelWorkflow(comments = true)))
        assertEquals(setOf(RiskReviewerRuntime.Codex), reviewerRuntimes(channelWorkflow(comments = true, reader = "gpt-6.1-sol")))
        assertEquals(emptySet(), reviewerRuntimes(channelWorkflow(comments = false)))
        assertEquals(emptySet(), reviewerRuntimes(channelWorkflow(comments = false, reader = "gpt-6.1-sol")))
    }

    @Test
    fun `Loop-469 the default Claude Code comment reader in the sandbox under another runner is refused at start with no login`() {
        fun inSandbox(comments: Boolean): WorkflowFile {
            fixture.writeWorkflow(extra = "channel:\n  comments: $comments\n", sandbox = "seatbelt")
            return host().workflowLoader().load(fixture.workflow).getOrThrow()
        }
        val sandbox = StubRunnerSandbox(fixture.loopHome)

        val refusal = claudeCodeLoginRefusal(inSandbox(comments = true), sandbox, emptyMap()) ?: error("no refusal")

        assertContains(refusal, ClaudeAgentHome.SIGN_IN_COMMAND)
        val alone = reviewerLoginRefusal(RiskReviewerRuntime.ClaudeCode, inSandbox(comments = true), sandbox, emptyMap())
        assertContains(alone ?: error("no refusal for the reader alone"), ClaudeAgentHome.SIGN_IN_COMMAND)
        assertNull(claudeCodeLoginRefusal(inSandbox(comments = false), sandbox, emptyMap()), "no reader, a command runner")
    }

    @Test
    fun `Loop-469 a comment reader whose program cannot be found is warned about at the start and on a reload, once`() {
        val empty = mapOf("PATH" to root.resolve("empty").toString())
        val on = channelWorkflow(comments = true)
        val off = channelWorkflow(comments = false)

        val warning = commentReaderWarning(on, empty)

        assertNotNull(warning)
        assertContains(warning, "channel.reader is claude-haiku-4-5")
        assertContains(warning, "loop approve or loop send-back")
        assertContains(warning, "Install Claude Code")
        assertNull(commentReaderWarning(off, empty))
        val bin = root.resolve("bin")
        executable(bin.resolve("claude"))
        assertNull(commentReaderWarning(on, mapOf("PATH" to "$bin")))
        assertEquals(1, reloadWarnings(off, on, empty).count { "channel.reader" in it })
        assertEquals(0, reloadWarnings(on, channelWorkflow(comments = true), empty).count { "channel.reader" in it })
    }

    /**
     * A sandbox that starts no process, for the cases that only build the guard's reviewer or check its profile: it
     * records the folder of each reviewer profile, each agent profile asked, and the profile of each process wrapped.
     */
    private class StubRunnerSandbox(
        override val loopHome: Path,
    ) : RunnerSandbox {
        val reviewers = CopyOnWriteArrayList<Path>()
        val agents = CopyOnWriteArrayList<AttemptContext>()
        val wrapped = CopyOnWriteArrayList<SandboxProfile>()

        override val userTemp: Path = loopHome.resolve("user-temp")

        override val sandbox: Sandbox =
            object : Sandbox {
                override val kind: String = "seatbelt"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand {
                    // agy unlocks its agent keychain in the agent home profile first: that `security` is never run.
                    if (profile == AGENT_HOME) {
                        return object : SandboxedCommand {
                            override val argv = listOf("/usr/bin/true")
                            override val environment = emptyMap<String, String>()

                            override fun denials() = emptyList<SandboxDenial>()
                        }
                    }
                    wrapped.add(profile)
                    error("no process starts in these cases")
                }
            }

        override fun environment(
            ctx: AttemptContext,
            env: Map<String, String>,
            temp: Path,
        ): Map<String, String> = env

        override fun agent(
            ctx: AttemptContext,
            process: RunnerProcess,
        ): SandboxProfile {
            agents.add(ctx)
            return AGENT
        }

        override fun reviewer(
            workspace: Path,
            process: RunnerProcess,
        ): SandboxProfile {
            reviewers.add(workspace)
            return REVIEWER
        }

        override fun agentHome(needs: SandboxNeeds): SandboxProfile = AGENT_HOME

        companion object {
            /** The profiles it gives, told apart by a mark. */
            val REVIEWER = SandboxProfile(metadata = listOf("reviewer"))
            val AGENT = SandboxProfile(metadata = listOf("agent"))
            val AGENT_HOME = SandboxProfile(metadata = listOf("agent-home"))
        }
    }
}
