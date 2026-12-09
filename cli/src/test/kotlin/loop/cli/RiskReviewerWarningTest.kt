package loop.cli

import loop.api.AttemptContext
import loop.api.IsolatedGit
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.workflow.WorkflowFile
import loop.runner.acp.GeminiRiskReviewer
import loop.runner.claudecode.ClaudeCodeRiskReviewer
import loop.runner.codex.CodexAgentHome
import loop.runner.codex.CodexRiskReviewer
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * m4-06: the merge risk reviewer runs through the Claude Code command whatever `runner.kind` is, so under `policy: auto`
 * with merge, startup warns when that command cannot be found: every result would wait for `loop approve`.
 */
class RiskReviewerWarningTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val token = "github_pat_m406WarnToken0123456789abcdefghijklmno"

    private fun host(): Host =
        Host(
            mapOf("LOOP_HOME" to fixture.loopHome.toString(), "HOME" to fixture.homeDir.toString(), "LOOP_PR_TOKEN" to token),
            launcherProperty = null,
            userHome = "/tmp",
        )

    /**
     * Sets `runner.kind: codex-app-server` with [codexCommand], [claudeCode] as the `runners.claude-code` section when
     * set, and [delivery].
     */
    private fun useCodex(
        claudeCode: String? = null,
        delivery: String = AUTO_MERGE,
        codexCommand: String = "codex app-server",
    ) {
        val text = fixture.workflow.readText()
        val start = text.indexOf("runner:\n")
        val end = text.indexOf("polling:\n")
        val section = claudeCode?.let { "  claude-code:\n    command: \"$it\"\n" }.orEmpty()
        val runner =
            "runner:\n  kind: codex-app-server\nrunners:\n  codex:\n    command: \"$codexCommand\"\n$section" +
                "kinds:\n  code:\n    delivery:\n$delivery    verify:\n      checks: []\n"
        fixture.workflow.writeText(text.substring(0, start) + runner + text.substring(end))
    }

    private fun workflow(): WorkflowFile =
        host()
            .workflowLoader()
            .load(fixture.workflow)
            .getOrThrow()

    /** Turns the project into a git repository with an `origin` remote, which pull request delivery needs at startup. */
    private fun withRemote() {
        val bare = Files.createDirectories(root.resolve("remote.git"))
        IsolatedGit.run(root, "init", "--bare", "-q", bare.toString(), identity = false)
        fixture.useGitWorktrees().git("remote", "add", "origin", bare.toString())
    }

    private fun executable(path: Path): Path {
        Files.createDirectories(path.parent)
        path.writeText("#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }

    @Test
    fun `m4-06 under policy auto a reviewer command missing from PATH warns, naming the command and the fix`() {
        useCodex()

        assertEquals(
            "kinds.code.delivery.risk.reviewer is claude-sonnet-5-5, but its command claude cannot be found, so no " +
                "merge risk reviewer can run and every result waits for loop approve. Install Claude Code or set " +
                "runners.claude-code.command",
            riskReviewerWarning(workflow(), mapOf("PATH" to root.resolve("empty").toString())),
        )
    }

    @Test
    fun `m4-06 an absolute reviewer command that is not an executable file warns`() {
        val missing = root.resolve("nowhere/claude")
        useCodex(claudeCode = missing.toString())

        assertContains(
            riskReviewerWarning(workflow(), mapOf("PATH" to "/usr/bin:/bin")).orEmpty(),
            "but its command $missing cannot be found",
        )
    }

    @Test
    fun `m4-06 a reviewer command found on PATH or at its path gives no warning`() {
        val bin = root.resolve("bin-claude")
        executable(bin.resolve("claude"))
        useCodex()
        assertNull(riskReviewerWarning(workflow(), mapOf("PATH" to "/usr/bin:$bin")))

        useCodex(claudeCode = executable(root.resolve("pinned/claude")).toString())
        assertNull(riskReviewerWarning(workflow(), mapOf("PATH" to root.resolve("empty").toString())))
    }

    @Test
    fun `m4-06 no warning when no reviewer would run, under policy human or without merge`() {
        val empty = mapOf("PATH" to root.resolve("empty").toString())
        useCodex(delivery = PULL_REQUEST.replace("POLICY", "human") + MERGE)
        assertNull(riskReviewerWarning(workflow(), empty), "policy human")

        useCodex(delivery = "      auto_merge: { enabled: true }\n" + PULL_REQUEST.replace("POLICY", "auto"))
        assertNull(riskReviewerWarning(workflow(), empty), "policy auto without merge runs no reviewer")
    }

    @Test
    fun `m4-06 loop run warns at startup when the reviewer command cannot be found`() {
        useCodex(claudeCode = root.resolve("nowhere/claude").toString())
        withRemote()

        val result = fixture.loop("run", "--once", env = mapOf("LOOP_PR_TOKEN" to token))

        assertEquals(0, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "loop run: warning: kinds.code.delivery.risk.reviewer is claude-sonnet-5-5, but its command " +
                "${root.resolve("nowhere/claude")} cannot be found",
        )
    }

    @Test
    fun `m4-06 loop run with no auto merge never mentions the reviewer`() {
        useCodex(delivery = PULL_REQUEST.replace("POLICY", "human") + MERGE)
        withRemote()

        val result = fixture.loop("run", "--once", env = mapOf("LOOP_PR_TOKEN" to token))

        assertEquals(0, result.exitCode, result.toString())
        assertFalse("risk.reviewer" in result.stderr, result.stderr)
    }

    @Test
    fun `bl-214 a Codex reviewer model whose codex cannot be found warns, naming codex and its fix`() {
        useCodex(delivery = AUTO_MERGE.replace("claude-sonnet-5-5", "gpt-6.1-sol"))

        assertEquals(
            "kinds.code.delivery.risk.reviewer is gpt-6.1-sol, but its command codex cannot be found, so no " +
                "merge risk reviewer can run and every result waits for loop approve. Install Codex or set " +
                "runners.codex.command",
            riskReviewerWarning(workflow(), mapOf("PATH" to root.resolve("empty").toString())),
        )
    }

    @Test
    fun `bl-214 a Codex reviewer model whose codex is on PATH gives no warning, even without claude`() {
        val bin = root.resolve("bin-codex")
        executable(bin.resolve("codex"))
        useCodex(delivery = AUTO_MERGE.replace("claude-sonnet-5-5", "gpt-6.1-sol"))

        assertNull(riskReviewerWarning(workflow(), mapOf("PATH" to "$bin")))
    }

    @Test
    fun `bl-214 loop run warns at startup when the Codex reviewer's codex cannot be found`() {
        val missing = root.resolve("nowhere/codex")
        useCodex(delivery = AUTO_MERGE.replace("claude-sonnet-5-5", "gpt-6.1-sol"), codexCommand = "$missing app-server")
        withRemote()

        val result = fixture.loop("run", "--once", env = mapOf("LOOP_PR_TOKEN" to token))

        assertEquals(0, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "loop run: warning: kinds.code.delivery.risk.reviewer is gpt-6.1-sol, but its command $missing cannot be " +
                "found, so no merge risk reviewer can run and every result waits for loop approve. Install Codex or set " +
                "runners.codex.command",
        )
    }

    @Test
    fun `bl-205 a Gemini reviewer model whose agy cannot be found warns, naming agy and its fix`() {
        useCodex(delivery = AUTO_MERGE.replace("claude-sonnet-5-5", "gemini-4-neon-high"))

        assertEquals(
            "kinds.code.delivery.risk.reviewer is gemini-4-neon-high, but its command agy cannot be found, so no " +
                "merge risk reviewer can run and every result waits for loop approve. Install the Antigravity CLI so " +
                "agy is on PATH",
            riskReviewerWarning(workflow(), mapOf("PATH" to root.resolve("empty").toString())),
        )
    }

    @Test
    fun `bl-205 a Gemini reviewer model whose agy is on PATH gives no warning, even without claude`() {
        val bin = root.resolve("bin-agy")
        executable(bin.resolve("agy"))
        useCodex(delivery = AUTO_MERGE.replace("claude-sonnet-5-5", "gemini-4-neon-high"))

        assertNull(riskReviewerWarning(workflow(), mapOf("PATH" to "$bin")))
    }

    /** Sets the workflow's `sandbox.kind` to [kind], the fixture's being `none`. */
    private fun withSandbox(kind: String) {
        fixture.workflow.writeText(fixture.workflow.readText().replace("sandbox:\n  kind: none\n", "sandbox:\n  kind: $kind\n"))
    }

    @Test
    fun `m5-22a a Gemini reviewer model under a sandbox is no longer refused, and gets a reviewer wrapped by the sandbox`() {
        val bin = root.resolve("bin-agy")
        executable(bin.resolve("agy"))
        useCodex(delivery = AUTO_MERGE.replace("claude-sonnet-5-5", "gemini-4-neon-high"))
        withSandbox("seatbelt")
        val workflow = workflow()

        val sandbox = StubRunnerSandbox(root.resolve("loop-home"))
        val records = ReviewerDenials.Record(ProjectId("p"), null, Redactor.NONE, Clock.System) {}
        assertIs<ReviewerDenials>(riskReviewerFor(workflow, mapOf("PATH" to "$bin"), emptySet(), sandbox = sandbox, denials = records))
        assertIs<GeminiRiskReviewer>(riskReviewerFor(workflow, mapOf("PATH" to "$bin"), emptySet(), sandbox = sandbox))
    }

    /**
     * The name is m5-19's, which refused a reviewer that could not run in the sandbox. Since m5-21 (Codex) and m5-22a
     * (Gemini) every runtime's reviewer runs in its read only profile, so neither model is refused: each gets a reviewer
     * wrapped by the sandbox, with its denials recorded, and no startup warning.
     */
    @Test
    fun `m5-19 a Codex or Gemini reviewer model under a sandbox is refused at startup, naming the model and the fix`() {
        val bin = root.resolve("bin")
        executable(bin.resolve("codex"))
        executable(bin.resolve("agy"))
        val host = mapOf("PATH" to "$bin", "HOME" to root.toString())
        val record = ReviewerDenials.Record(ProjectId("p"), null, Redactor.NONE, Clock.System) {}
        for (model in listOf("gpt-6.1-sol", "gemini-4-neon-high")) {
            fixture.writeWorkflow()
            useCodex(delivery = AUTO_MERGE.replace("claude-sonnet-5-5", model))
            withSandbox("seatbelt")
            val workflow = workflow()

            assertTrue(riskReviewerRuns(workflow), model)
            assertNull(riskReviewerWarning(workflow, host), model)
            val sandbox = StubRunnerSandbox(root.resolve("loop-home"))
            assertIs<ReviewerDenials>(riskReviewerFor(workflow, host, emptySet(), sandbox = sandbox, denials = record), model)
        }
    }

    /**
     * The name is m5-19's. A Claude reviewer under a sandbox runs wrapped by it, with its denials recorded; under sandbox
     * kind none it runs unwrapped; under policy human no reviewer runs.
     */
    @Test
    fun `m5-19 no refusal for a Claude reviewer under a sandbox, for sandbox kind none, or with no reviewer that runs`() {
        val bin = root.resolve("bin-claude")
        executable(bin.resolve("claude"))
        val host = mapOf("PATH" to "$bin")
        val record = ReviewerDenials.Record(ProjectId("p"), null, Redactor.NONE, Clock.System) {}
        val sandbox = StubRunnerSandbox(root.resolve("loop-home"))
        useCodex()
        withSandbox("seatbelt")
        assertIs<ReviewerDenials>(riskReviewerFor(workflow(), host, emptySet(), sandbox = sandbox, denials = record), "seatbelt")

        fixture.writeWorkflow()
        useCodex()
        withSandbox("none")
        assertIs<ClaudeCodeRiskReviewer>(riskReviewerFor(workflow(), host, emptySet()), "sandbox kind none")

        fixture.writeWorkflow()
        useCodex(delivery = PULL_REQUEST.replace("POLICY", "human") + MERGE)
        withSandbox("seatbelt")
        assertFalse(riskReviewerRuns(workflow()), "no reviewer runs under policy human")
    }

    /**
     * The name is m5-19's, whose reload named a reviewer the sandbox could not run. Since m5-21 and m5-22a every runtime's
     * reviewer runs in the sandbox, so a reload that names a Codex or Gemini reviewer gives no reviewer warning.
     */
    @Test
    fun `m5-19 a reload that names a Codex reviewer under a sandbox warns that every result waits for loop approve`() {
        useCodex()
        withSandbox("seatbelt")
        val previous = workflow()
        for (model in listOf("gpt-6.1-sol", "gemini-4-neon-high")) {
            fixture.writeWorkflow()
            useCodex(delivery = AUTO_MERGE.replace("claude-sonnet-5-5", model))
            withSandbox("seatbelt")

            assertEquals(emptyList(), reloadWarnings(previous, workflow(), emptyMap()).filter { "risk.reviewer" in it }, model)
        }
    }

    @Test
    fun `m5-21 a Codex reviewer model under a sandbox is not refused, its reviewer runs in the sandbox with its denials recorded`() {
        val bin = root.resolve("bin-codex")
        executable(bin.resolve("codex"))
        useCodex(delivery = AUTO_MERGE.replace("claude-sonnet-5-5", "gpt-6.1-sol"), codexCommand = "codex app-server")
        withSandbox("seatbelt")
        val workflow = workflow()
        val host = mapOf("PATH" to "$bin", "HOME" to root.toString())
        val record = ReviewerDenials.Record(ProjectId("p"), null, Redactor.NONE, Clock.System) {}

        assertNull(riskReviewerWarning(workflow, host))
        assertIs<ReviewerDenials>(riskReviewerFor(workflow, host, emptySet(), sandbox = NoRunnerSandbox(root), denials = record))
        assertIs<CodexRiskReviewer>(riskReviewerFor(workflow, host, emptySet(), sandbox = NoRunnerSandbox(root)))
        assertEquals(emptyList(), reloadWarnings(workflow, workflow, emptyMap()).filter { "risk.reviewer" in it })
    }

    @Test
    fun `m5-21 the Codex runner under a sandbox refuses to start while its agent home has no login, naming the sign in`() {
        useCodex()
        withSandbox("seatbelt")
        val sandbox = NoRunnerSandbox(fixture.loopHome)
        val home = CodexAgentHome.of(fixture.loopHome)

        assertEquals(
            "Codex has no agent login at ${home.login} to run in the sandbox: run `loop sign-in codex` and sign in",
            codexLoginRefusal(workflow(), sandbox),
        )

        home.writeConfig()
        home.login.writeText("{}")
        assertNull(codexLoginRefusal(workflow(), sandbox), "signed in, checked by its existence only")
    }

    @Test
    fun `m5-21 a Codex agent login that is a link refuses the start, never followed`() {
        useCodex()
        withSandbox("seatbelt")
        val home = CodexAgentHome.of(fixture.loopHome)
        home.writeConfig()
        Files.createSymbolicLink(home.login, root.resolve("elsewhere.json").also { it.writeText("{}") })

        assertEquals(
            "the Codex agent home holds a link, which Loop never follows: ${home.login}; " +
                "run `loop sign-in codex`, which removes it, and sign in",
            codexLoginRefusal(workflow(), NoRunnerSandbox(fixture.loopHome)),
        )
    }

    @Test
    fun `m5-21 a link beside a real Codex agent login refuses the start, naming the link`() {
        useCodex()
        withSandbox("seatbelt")
        val home = CodexAgentHome.of(fixture.loopHome)
        home.writeConfig()
        home.login.writeText("{}")
        val link = home.root.resolve(".auth-")
        Files.createSymbolicLink(link, root.resolve("elsewhere").also { Files.createDirectories(it) })

        assertEquals(
            "the Codex agent home holds a link, which Loop never follows: $link; run `loop sign-in codex`, which removes it, and sign in",
            codexLoginRefusal(workflow(), NoRunnerSandbox(fixture.loopHome)),
        )
    }

    @Test
    fun `m5-21 a Codex reviewer under a sandbox needs the agent login too, with any runner`() {
        useCodex(claudeCode = "claude", delivery = AUTO_MERGE.replace("claude-sonnet-5-5", "gpt-6.1-sol"))
        withSandbox("seatbelt")
        fixture.workflow.writeText(fixture.workflow.readText().replace("kind: codex-app-server", "kind: claude-code"))

        assertContains(codexLoginRefusal(workflow(), NoRunnerSandbox(fixture.loopHome)).orEmpty(), "Codex has no agent login")
    }

    @Test
    fun `m5-21 no Codex login refusal for sandbox kind none, another runner and reviewer, or no sandbox`() {
        useCodex()
        assertNull(codexLoginRefusal(workflow(), NoRunnerSandbox(fixture.loopHome)), "sandbox kind none")
        withSandbox("seatbelt")
        assertNull(codexLoginRefusal(workflow(), null), "no runner sandbox")

        fixture.writeWorkflow()
        withSandbox("seatbelt")
        assertNull(codexLoginRefusal(workflow(), NoRunnerSandbox(fixture.loopHome)), "the command runner, no Codex reviewer")
    }

    /** A [RunnerSandbox] whose profiles are empty and whose sandbox never runs, for the wiring only. */
    private class NoRunnerSandbox(
        override val loopHome: Path,
    ) : RunnerSandbox {
        override val userTemp: Path = loopHome.resolve("user-temp")

        override val sandbox: Sandbox =
            object : Sandbox {
                override val kind: String = "seatbelt"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand = error("not run")
            }

        override fun environment(
            ctx: AttemptContext,
            env: Map<String, String>,
            temp: Path,
        ): Map<String, String> = env

        override fun agent(
            ctx: AttemptContext,
            process: RunnerProcess,
        ): SandboxProfile = SandboxProfile()

        override fun reviewer(
            workspace: Path,
            process: RunnerProcess,
        ): SandboxProfile = SandboxProfile()

        override fun agentHome(needs: SandboxNeeds): SandboxProfile = SandboxProfile()
    }

    private companion object {
        const val PULL_REQUEST =
            "      policy: POLICY\n" +
                "      pull_request:\n" +
                "        repo: acme/widgets\n" +
                "        token: \$LOOP_PR_TOKEN\n" +
                "        base: main\n"
        const val MERGE = "        merge: { method: merge, ci: none }\n      on_delivered: { move_to: done }\n"
        const val AUTO_MERGE =
            "      auto_merge: { enabled: true }\n" +
                "      risk: { reviewer: claude-sonnet-5-5 }\n" +
                "      policy: auto\n" +
                "      pull_request:\n" +
                "        repo: acme/widgets\n" +
                "        token: \$LOOP_PR_TOKEN\n" +
                "        base: main\n" + MERGE
    }

    /** A sandbox the reviewer is handed but never starts a process with in these cases. */
    private class StubRunnerSandbox(
        override val loopHome: Path,
    ) : RunnerSandbox {
        override val userTemp: Path = loopHome.resolve("user-temp")

        override val sandbox: Sandbox =
            object : Sandbox {
                override val kind: String = "seatbelt"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand = error("no process starts in these cases")
            }

        override fun environment(
            ctx: AttemptContext,
            env: Map<String, String>,
            temp: Path,
        ): Map<String, String> = env

        override fun agent(
            ctx: AttemptContext,
            process: RunnerProcess,
        ): SandboxProfile = SandboxProfile()

        override fun reviewer(
            workspace: Path,
            process: RunnerProcess,
        ): SandboxProfile = SandboxProfile()

        override fun agentHome(needs: SandboxNeeds): SandboxProfile = SandboxProfile()
    }
}
