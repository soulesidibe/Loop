package loop.core.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.FakeSandbox
import loop.api.FakeSandboxProvider
import loop.api.IncompleteDenialsException
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxException
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.api.SecretRedactor
import loop.core.audit.AttemptAudits
import loop.core.events.SandboxDenied
import loop.core.log.KeyValueLog
import loop.core.orchestrator.FakeParkedIssues
import loop.core.orchestrator.FakeRunner
import loop.core.orchestrator.FakeSink
import loop.core.orchestrator.FakeTracker
import loop.core.orchestrator.FixedClock
import loop.core.orchestrator.Orchestrator
import loop.core.orchestrator.issue
import loop.core.process.SessionProcess
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.workflow.AgentConfig
import loop.core.workflow.HooksConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The real shell hook runner, with real `sh` processes in temp folders (plan R12). */
class HookRunnerTest {
    private val root: Path = createTempDirectory("loop-hooks").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val workspace: Path = root.resolve("workspaces/m1-04").createDirectories()
    private val runner = ShellHookRunner()

    private val env =
        mapOf(
            "HOME" to home.toString(),
            "LOOP_ISSUE_ID" to "id-m1-04",
            "LOOP_ISSUE_IDENTIFIER" to "m1-04",
            "LOOP_WORKSPACE_KEY" to "m1-04",
        )

    private fun run(
        script: String,
        timeoutMs: Long = 10_000,
    ): HookResult = runBlocking { runner.run(HookName.AFTER_CREATE, script, workspace, env, timeoutMs) }

    /** The `KEY=value` lines a hook wrote with `env > file`. */
    private fun envFile(name: String): Map<String, String> =
        workspace
            .resolve(name)
            .readLines()
            .filter { "=" in it }
            .associate { it.substringBefore("=") to it.substringAfter("=") }

    @Test
    fun `hook receives the three loop variables`() {
        run("env > env.txt")

        val written = envFile("env.txt")
        assertEquals("id-m1-04", written["LOOP_ISSUE_ID"])
        assertEquals("m1-04", written["LOOP_ISSUE_IDENTIFIER"])
        assertEquals("m1-04", written["LOOP_WORKSPACE_KEY"])
    }

    @Test
    fun `hook inherits the host environment with the loop variables on top`() {
        // Since m5-12 the hook inherits only the allowed part of the host environment: the basic names and the names of
        // hooks.env_allow. The caller's variables still go on top, so its HOME wins over the host's.
        val hostKey = "HOOK_TEST_HOST_VAR"
        val hostValue = "x"
        // Set by spec-core/build.gradle.kts on the test task.
        assertEquals(hostValue, System.getenv(hostKey), "the test task sets $hostKey")

        runBlocking { ShellHookRunner(envAllow = setOf(hostKey)).run(HookName.AFTER_CREATE, "env > env.txt", workspace, env, 10_000) }

        val written = envFile("env.txt")
        assertEquals(hostValue, written[hostKey], "host variable $hostKey, listed in hooks.env_allow")
        assertEquals(home.toString(), written["HOME"])
        assertEquals("m1-04", written["LOOP_WORKSPACE_KEY"])
        assertTrue(written["PATH"].orEmpty().isNotEmpty())
    }

    @Test
    fun `m5-12 an unlisted host variable, a token among them, is absent from a hook's environment`() {
        // Set by spec-core/build.gradle.kts on the test task, so the real host environment holds it too.
        assertEquals("x", System.getenv("HOOK_TEST_HOST_VAR"), "the test task sets HOOK_TEST_HOST_VAR")
        val host = System.getenv() + mapOf("WIDGETS_TRACKER_TOKEN" to "ghp_hook_secret", "SSH_AUTH_SOCK" to "/tmp/agent.sock")

        runBlocking { ShellHookRunner(host = host).run(HookName.AFTER_CREATE, "env > env.txt", workspace, env, 10_000) }
        run("env > real.txt")

        val written = envFile("env.txt")
        assertNull(written["WIDGETS_TRACKER_TOKEN"], "the token reached the hook")
        assertNull(written["SSH_AUTH_SOCK"], "SSH_AUTH_SOCK reached the hook")
        assertNull(written["HOOK_TEST_HOST_VAR"], "an unlisted host variable reached the hook")
        assertFalse("ghp_hook_secret" in workspace.resolve("env.txt").readText())
        assertNull(envFile("real.txt")["HOOK_TEST_HOST_VAR"], "the default runner passed an unlisted host variable")
    }

    @Test
    fun `m5-12 the LOOP variables of hookEnv reach the hook`() {
        val loop = hookEnv(root.resolve("WORKFLOW.md"), "gh:454", "example-app-454", WorkspaceKey.of("example-app-454"), kind = "code")

        runBlocking { runner.run(HookName.BEFORE_RUN, "env > env.txt", workspace, loop + ("LOOP_BASE_REF" to "abc123"), 10_000) }

        val written = envFile("env.txt")
        loop.forEach { (name, value) -> assertEquals(value, written[name], name) }
        assertEquals("abc123", written["LOOP_BASE_REF"], "a variable the caller adds")
    }

    @Test
    fun `m5-12 a basic host name reaches the hook`() {
        val host = mapOf("PATH" to System.getenv("PATH").orEmpty(), "LC_HOOK_TEST" to "basic", "TERM" to "xterm-hook-test")

        runBlocking { ShellHookRunner(host = host).run(HookName.AFTER_CREATE, "env > env.txt", workspace, env, 10_000) }

        val written = envFile("env.txt")
        assertEquals("basic", written["LC_HOOK_TEST"], "a locale name")
        assertEquals("xterm-hook-test", written["TERM"])
        assertEquals(home.toString(), written["HOME"], "the caller's HOME")
        assertTrue(written["PATH"].orEmpty().isNotEmpty())
    }

    @Test
    fun `m5-12 a hooks env_allow name reaches the hook`() {
        val host = System.getenv() + ("HOOK_ALLOWED_TEST" to "allowed")

        runBlocking {
            ShellHookRunner(envAllow = setOf("HOOK_TEST_HOST_VAR", "HOOK_ALLOWED_TEST", "HOOK_UNSET_TEST"), host = host)
                .run(HookName.AFTER_CREATE, "env > env.txt", workspace, env, 10_000)
        }

        val written = envFile("env.txt")
        assertEquals("x", written["HOOK_TEST_HOST_VAR"])
        assertEquals("allowed", written["HOOK_ALLOWED_TEST"])
        assertNull(written["HOOK_UNSET_TEST"], "a listed name the host does not set stays absent")
    }

    @Test
    fun `m5-12 GIT_CONFIG_COUNT holds the hook and fsmonitor pins and lazy fetch is off`() {
        run("env > env.txt")

        val written = envFile("env.txt")
        assertEquals("2", written["GIT_CONFIG_COUNT"])
        assertEquals("core.hooksPath", written["GIT_CONFIG_KEY_0"])
        assertEquals("/dev/null", written["GIT_CONFIG_VALUE_0"])
        assertEquals("core.fsmonitor", written["GIT_CONFIG_KEY_1"])
        assertEquals("false", written["GIT_CONFIG_VALUE_1"])
        assertEquals("1", written["GIT_NO_LAZY_FETCH"])
    }

    @Test
    fun `m5-12 the pins win over a caller's and an allowed host value`() {
        val host = System.getenv() + mapOf("GIT_CONFIG_COUNT" to "0", "GIT_NO_LAZY_FETCH" to "0")
        val caller = env + mapOf("GIT_CONFIG_KEY_0" to "core.hooksPath", "GIT_CONFIG_VALUE_0" to ".githooks")

        runBlocking {
            ShellHookRunner(envAllow = setOf("GIT_CONFIG_COUNT", "GIT_NO_LAZY_FETCH"), host = host)
                .run(HookName.AFTER_CREATE, "env > env.txt", workspace, caller, 10_000)
        }

        val written = envFile("env.txt")
        assertEquals("2", written["GIT_CONFIG_COUNT"])
        assertEquals("/dev/null", written["GIT_CONFIG_VALUE_0"])
        assertEquals("1", written["GIT_NO_LAZY_FETCH"])
    }

    @Test
    fun `m5-12 git run by a hook sees the pins over the repository's own config`() {
        git(workspace, "init", "-q")
        git(workspace, "config", "core.fsmonitor", "true")
        git(workspace, "config", "core.hooksPath", ".githooks")

        run("git config --get core.fsmonitor > fsmonitor.txt; git config --get core.hooksPath > hooks-path.txt")

        assertEquals("false", workspace.resolve("fsmonitor.txt").readText().trim())
        assertEquals("/dev/null", workspace.resolve("hooks-path.txt").readText().trim())
    }

    @Test
    fun `m5-12 a hook script in the repository's own core hooksPath never runs from a hook's git`() {
        git(workspace, "init", "-q")
        git(workspace, "config", "core.hooksPath", ".githooks")
        val marker = root.resolve("git-hook-ran")
        val githooks = workspace.resolve(".githooks").createDirectories()
        githooks.resolve("pre-commit").writeText("#!/bin/sh\necho ran >> '$marker'\n")
        githooks.resolve("pre-commit").toFile().setExecutable(true)
        // Control: the same commit outside a hook runs the repository's hook.
        git(workspace, "-c", "user.name=Loop", "-c", "user.email=loop@example.invalid", "commit", "-q", "--allow-empty", "-m", "control")
        assertTrue(marker.exists(), "the control commit ran the repository's hook")
        marker.deleteExisting()

        val result = run("git -c user.name=Loop -c user.email=loop@example.invalid commit -q --allow-empty -m hook")

        assertEquals(0, result.exitCode, result.output)
        assertFalse(marker.exists(), "the repository's pre-commit hook ran from a hook's git")
    }

    @Test
    fun `m5-12 git run by a hook never fetches a missing object lazily`() {
        val source = root.resolve("source").createDirectories()
        git(source, "init", "-q")
        source.resolve("file.txt").writeText("lazy\n")
        git(source, "add", "file.txt")
        git(source, "-c", "user.name=Loop", "-c", "user.email=loop@example.invalid", "commit", "-q", "-m", "one")
        git(source, "config", "uploadpack.allowFilter", "true")
        val blob = git(source, "rev-parse", "HEAD:file.txt").trim()
        val partial = root.resolve("partial")
        git(root, "clone", "-q", "--filter=blob:none", "--no-checkout", source.toUri().toString(), partial.toString())
        val check = "git cat-file -e $blob && echo present || echo missing"

        val pinned = runBlocking { runner.run(HookName.BEFORE_RUN, check, partial, env, 30_000) }

        assertEquals("missing", pinned.output.lines().last { it.isNotBlank() }, pinned.output)
        // Control: the same git outside a hook fetches the object from the promisor.
        git(partial, "cat-file", "-e", blob)
    }

    /** Runs git with [args] in [dir] outside any hook, failing the test on a non zero exit; returns its stdout. */
    private fun git(
        dir: Path,
        vararg args: String,
    ): String {
        val process =
            ProcessBuilder(listOf("git", "-C", dir.toString()) + args)
                .redirectErrorStream(true)
                .apply { environment()["HOME"] = home.toString() }
                .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "git ${args.joinToString(" ")}: $output")
        return output
    }

    @Test
    fun `exit code and the tail of the merged output are returned`() {
        val result =
            run("echo first; i=0; while [ \$i -lt 2000 ]; do echo \"line \$i of the hook\"; i=\$((i+1)); done; echo last >&2; exit 3")

        assertEquals(3, result.exitCode)
        assertFalse(result.ok)
        assertFalse(result.timedOut)
        assertTrue(result.output.endsWith("last\n"), result.output.takeLast(100))
        assertFalse("first" in result.output)
        assertTrue(result.output.length <= ShellHookRunner.OUTPUT_MAX, "length ${result.output.length}")
    }

    @Test
    fun `a cut output is reported as truncated and starts at a whole line`() {
        val result = run("i=0; while [ \$i -lt 2000 ]; do echo \"line \$i of the hook\"; i=\$((i+1)); done")
        val short = run("echo only line")

        assertTrue(result.outputTruncated)
        assertTrue(result.output.startsWith("line "), result.output.take(40))
        assertFalse(short.outputTruncated)
    }

    @Test
    fun `timeout stops the hook and its children and keeps the output`() {
        val result = run("echo before the timeout; sleep 60 & echo \$! > child.pid; wait", timeoutMs = 1_000)

        assertTrue(result.timedOut)
        assertNull(result.exitCode)
        assertFalse(result.ok)
        assertTrue("before the timeout" in result.output, result.output)
        assertTrue(result.durationMs < 10_000, "took ${result.durationMs} ms")
        assertEquals("hook after_create timed out after 1000 ms", result.reason)
        val child =
            workspace
                .resolve("child.pid")
                .readText()
                .trim()
                .toLong()
        assertTrue(gone(child), "child $child still alive")
    }

    @Test
    fun `a background child holding the output pipe does not hang a successful hook`() {
        val result = run("sleep 30 & echo \$! > child.pid; echo done", timeoutMs = 20_000)

        assertEquals(0, result.exitCode)
        assertTrue(result.ok)
        assertTrue("done" in result.output, result.output)
        assertTrue(result.durationMs < 10_000, "took ${result.durationMs} ms")
        val child =
            workspace
                .resolve("child.pid")
                .readText()
                .trim()
                .toLong()
        assertTrue(gone(child), "background child $child still alive")
    }

    @Test
    fun `a cancel while the hook starts still stops the hook group`() {
        var session: SessionProcess? = null
        var thrown: Throwable? = null
        try {
            runBlocking {
                launch {
                    val self = coroutineContext.job
                    val cancelling =
                        ShellHookRunner(start = { command, cwd, env ->
                            SessionProcess.start(command, cwd, env).also {
                                session = it
                                self.cancel()
                            }
                        })
                    try {
                        cancelling.run(HookName.AFTER_CREATE, "sleep 30", workspace, env, 20_000)
                    } catch (e: CancellationException) {
                        thrown = e
                        throw e
                    }
                }
            }
            val started = assertNotNull(session, "the hook was started")
            assertTrue(thrown is CancellationException, "run threw $thrown")
            val pgid = started.process.pid()
            assertTrue(gone(pgid), "hook process $pgid still alive")
            assertTrue(groupGone(pgid), "process group $pgid still has members")
        } finally {
            session?.process?.pid()?.let { signalGroup(it, "KILL") }
        }
    }

    @Test
    fun `bl-04 a hook stopped by a cancel hands the output it wrote so far`() {
        var partial: HookResult? = null
        runBlocking {
            val job =
                launch {
                    runner.run(HookName.BEFORE_RUN, "echo fetching; touch ready; sleep 30", workspace, env, 20_000) { partial = it }
                }
            val ready = workspace.resolve("ready")
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!ready.toFile().exists() && System.nanoTime() < deadline) delay(20)
            assertTrue(ready.toFile().exists(), "the hook started")
            job.cancel()
            job.join()
        }

        val result = assertNotNull(partial, "the runner handed a partial result")
        assertEquals(HookName.BEFORE_RUN, result.hook)
        assertTrue(result.stopped)
        assertNull(result.exitCode)
        assertFalse(result.timedOut)
        assertEquals("fetching\n", result.output)
    }

    /** m5-24: the hook sandbox of a workflow with a sandbox, over [sandbox], its host paths under the test's root. */
    private fun hookSandbox(
        sandbox: Sandbox,
        tempRoot: Path? = root.resolve("tmp").createDirectories(),
        config: SandboxConfig = SandboxConfig(FakeSandboxProvider.KIND),
    ): HookSandbox {
        // Outside the project, which the hook profile reads, as Loop's keychain file must be.
        val hostHome = createTempDirectory("loop-hooks-home").toRealPath()
        val hostPaths =
            HostPaths(
                home = hostHome,
                userTemp = root.resolve("T").createDirectories(),
                userCache = root.resolve("C").createDirectories(),
                keychainFile = hostHome.resolve("Library/Keychains/loop.keychain-db"),
                agentPath = "/usr/bin:/bin",
                gitExecPath = listOf(Path.of("/usr/libexec/git-core")),
            )
        return HookSandbox(
            sandbox = sandbox,
            config = config,
            deny = DenyList(),
            project = root.resolve("project").createDirectories(),
            workspaceRoot = workspace.parent,
            loopHome = hostHome.resolve(".loop"),
            host = { Result.success(hostPaths) },
            tempRoot = tempRoot,
        )
    }

    @Test
    fun `m5-24 the four workspace hooks run through the sandbox seam under the hook profile`() {
        val sandbox = FakeSandbox()
        val runner = ShellHookRunner(sandbox = hookSandbox(sandbox))

        val results =
            listOf(HookName.AFTER_CREATE, HookName.BEFORE_RUN, HookName.AFTER_RUN, HookName.BEFORE_REMOVE).map { hook ->
                runBlocking { runner.run(hook, "echo ${hook.id} >> ran.txt; echo TMPDIR=${'$'}TMPDIR > tmp.txt", workspace, env, 10_000) }
            }

        assertTrue(results.all { it.ok }, results.toString())
        assertEquals(listOf("after_create", "before_run", "after_run", "before_remove"), workspace.resolve("ran.txt").readLines())
        assertEquals(4, sandbox.wrapped.size)
        val first = sandbox.wrapped.first()
        // No login shell: the hook profile denies ~/.profile, so sh -l would only print its denial (review of #220).
        assertEquals(listOf("sh", "-c"), first.command.argv.take(2))
        assertEquals(workspace, first.command.cwd)
        assertTrue(first.profile.writable.any { it.path == workspace.toString() }, "the workspace is writable")
        // Each hook gets a temporary folder of its own as TMPDIR, removed once it ended.
        val temp = first.command.environment.getValue("TMPDIR")
        assertTrue(
            Path
                .of(temp)
                .fileName
                .toString()
                .startsWith("loop-hook-"),
            temp,
        )
        assertFalse(Path.of(temp).exists(), "the hook's temporary folder is removed")
        assertEquals("1", first.command.environment["GIT_NO_LAZY_FETCH"], "the git pins still reach the hook")
    }

    @Test
    fun `m5-24 on_human_needed runs unsandboxed with the sandbox on, as the other notice hooks`() {
        val sandbox = FakeSandbox()
        val started = mutableListOf<List<String>>()
        val runner =
            ShellHookRunner(
                start = { command, cwd, env ->
                    started += command
                    SessionProcess.start(command, cwd, env, inheritEnv = false)
                },
                sandbox = hookSandbox(sandbox),
            )

        val results =
            listOf(HookName.ON_HUMAN_NEEDED, HookName.ON_TOKEN_THRESHOLD, HookName.ON_BUDGET_WARNING).map { hook ->
                runBlocking { runner.run(hook, "echo ${hook.id} >> notices.txt", workspace, env, 10_000) }
            }

        assertTrue(results.all { it.ok }, results.toString())
        assertEquals(listOf("on_human_needed", "on_token_threshold", "on_budget_warning"), workspace.resolve("notices.txt").readLines())
        assertEquals(emptyList(), sandbox.wrapped, "a notice hook never goes through the sandbox")
        assertTrue(started.all { it.take(2) == listOf("sh", "-lc") }, "a notice hook keeps its login shell: $started")
        assertTrue(results.all { it.denials.isEmpty() && it.denialsIncomplete == null })
    }

    @Test
    fun `m5-24 a scripted denial on an after_create hook ends as a sandbox_denied event of kind hook, its target redacted`() =
        // Real time: the wait for the denials is bounded by a timeout, which virtual time would end at once.
        runBlocking {
            val secret = "s3cr3tvalue0123456789"
            val sandbox = FakeSandbox(denials = listOf(SandboxDenial("file-write-create", "/Users/me/app/$secret.txt")))
            val projectRoot = createTempDirectory("loop-hook-denied").toRealPath()
            val workflow =
                WorkflowFile(
                    path = projectRoot.resolve("WORKFLOW.md"),
                    trackerKind = "files",
                    trackerDir = projectRoot.resolve(".loop/issues"),
                    activeStates = listOf("todo", "in_progress"),
                    terminalStates = listOf("done", "canceled"),
                    requiredLabels = listOf("ready-for-agent"),
                    workspaceRoot = projectRoot.resolve("workspaces"),
                    runner = commandRunner("./agent.sh"),
                    pollingIntervalMs = 1000,
                    promptTemplate = "Do {{ issue.identifier }}",
                    config =
                        WorkflowConfig(
                            agent = AgentConfig(maxTurns = 1),
                            hooks = HooksConfig(afterCreate = "echo created > made.txt"),
                        ),
                )
            val hostHome = createTempDirectory("loop-hook-denied-home").toRealPath()
            val hooks =
                ShellHookRunner(
                    sandbox =
                        HookSandbox(
                            sandbox = sandbox,
                            config = SandboxConfig(FakeSandboxProvider.KIND),
                            deny = DenyList(),
                            project = projectRoot,
                            workspaceRoot = workflow.workspaceRoot,
                            loopHome = hostHome.resolve(".loop"),
                            host = {
                                Result.success(
                                    HostPaths(
                                        home = hostHome,
                                        userTemp = projectRoot.resolve("T").createDirectories(),
                                        userCache = projectRoot.resolve("C").createDirectories(),
                                        keychainFile = hostHome.resolve("Library/Keychains/loop.keychain-db"),
                                        agentPath = "/usr/bin:/bin",
                                    ),
                                )
                            },
                            tempRoot = projectRoot.resolve("tmp").createDirectories(),
                        ),
                )
            val sink = FakeSink()
            val clock = FixedClock()
            var next = 0
            val orchestrator =
                Orchestrator(
                    workflow = workflow,
                    tracker = FakeTracker(listOf(issue("m5-24"))),
                    runner = FakeRunner(),
                    sink = sink,
                    log = KeyValueLog(out = { }, clock = clock, redactor = Redactor.NONE),
                    clock = clock,
                    workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), workflow.config.hooks, hooks),
                    newId = { "a${++next}" },
                    runId = RunId("r1"),
                    projectId = ProjectId("p1"),
                    launcher = projectRoot.resolve("install/bin/loop"),
                    loopHome = hostHome.resolve(".loop"),
                    hostPath = "/usr/bin",
                    parked = FakeParkedIssues(),
                    redactor = SecretRedactor(),
                    secretsOf = { mapOf("LOOP_TRACKER_TOKEN" to secret) },
                    audits = AttemptAudits.ofEmptyHome(),
                )

            orchestrator.tick()

            assertEquals(1, sandbox.wrapped.size, "after_create went through the sandbox")
            val kinds = sink.events.map { it.kind }
            val finished = assertNotNull(sink.events.singleOrNull { it.kind == "hook_finished" }, kinds.toString())
            assertEquals("after_create", finished.data["hook"])
            val denied = assertNotNull(sink.events.singleOrNull { it.kind == "sandbox_denied" }, kinds.toString())
            assertEquals(
                mapOf(
                    SandboxDenied.OPERATION to "file-write-create",
                    SandboxDenied.TARGET to "/Users/me/app/[redacted:LOOP_TRACKER_TOKEN].txt",
                    SandboxDenied.PROCESS to "hook",
                ),
                denied.data,
            )
            assertEquals(AttemptId("a1"), denied.attemptId)
            assertTrue(sink.events.indexOf(finished) < sink.events.indexOf(denied), "after its hook_finished")
            assertFalse(secret in sink.events.joinToString { it.data.values.joinToString() })
        }

    @Test
    fun `m5-24 denials the sandbox could not all hand back, or past the cap, come back as incomplete`() {
        val read = listOf(SandboxDenial("file-read-data", "/a"), SandboxDenial("file-read-data", "/b"))
        val failing =
            object : Sandbox {
                override val kind = "fake"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand =
                    object : SandboxedCommand {
                        override val argv = command.argv
                        override val environment = command.environment

                        override fun denials(): List<SandboxDenial> =
                            throw IncompleteDenialsException("the end marker is missing", read.take(1))
                    }
            }

        val incomplete =
            runBlocking { ShellHookRunner(sandbox = hookSandbox(failing)).run(HookName.BEFORE_RUN, "true", workspace, env, 10_000) }
        assertTrue(incomplete.ok)
        assertEquals(read.take(1), incomplete.denials)
        assertNull(incomplete.denialsIncomplete?.dropped)
        assertContains(incomplete.denialsIncomplete?.reason.orEmpty(), "the end marker is missing")

        val capped =
            runBlocking {
                ShellHookRunner(sandbox = hookSandbox(FakeSandbox(denials = read)), maxDenials = 1)
                    .run(HookName.AFTER_RUN, "true", workspace, env, 10_000)
            }
        assertEquals(read.take(1), capped.denials)
        assertEquals(1, capped.denialsIncomplete?.dropped)
    }

    @Test
    fun `m5-24 a hook the sandbox cannot wrap fails to start, naming the sandbox`() {
        val refusing =
            object : Sandbox {
                override val kind = "fake"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand = throw SandboxException("the fake sandbox cannot apply the profile")
            }

        val result =
            runBlocking { ShellHookRunner(sandbox = hookSandbox(refusing)).run(HookName.AFTER_CREATE, "touch ran", workspace, env, 10_000) }

        assertFalse(result.ok)
        assertNull(result.exitCode)
        assertFalse(workspace.resolve("ran").exists(), "the hook never ran")
        assertContains(result.reason.orEmpty(), "the fake sandbox cannot wrap the hook")
    }

    @Test
    fun `m5-24 a link the hook planted in its temporary folder is removed, never what it points to`() {
        val outside = workspace.resolveSibling("outside").createDirectories()
        outside.resolve("kept.txt").writeText("kept")
        val sandbox = FakeSandbox()
        val runner = ShellHookRunner(sandbox = hookSandbox(sandbox))

        val result =
            runBlocking {
                runner.run(
                    HookName.AFTER_CREATE,
                    "ln -s '$outside' \"${'$'}TMPDIR/link\" && mkdir \"${'$'}TMPDIR/sub\"",
                    workspace,
                    env,
                    10_000,
                )
            }

        assertTrue(result.ok, result.toString())
        val temp =
            Path.of(
                sandbox.wrapped
                    .single()
                    .command.environment
                    .getValue("TMPDIR"),
            )
        assertFalse(temp.exists(), "the hook's temporary folder is removed")
        assertEquals("kept", outside.resolve("kept.txt").readText(), "what the link points to is kept")
        val left = Files.list(temp.parent).use { list -> list.toList().filter { it.fileName.toString().startsWith("loop-hook-gone-") } }
        assertEquals(emptyList(), left, "the folder moved out of reach is removed too")
    }

    @Test
    fun `m5-24 a hook's temporary folder sits in the host's user temporary folder, named for the Loop that made it`() {
        // Review round 3 of #220: every profile denies Loop's entries there, whatever TMPDIR Loop itself was given.
        val sandbox = RecordingSandbox()
        val runner = ShellHookRunner(sandbox = hookSandbox(sandbox, tempRoot = null))

        val result = runBlocking { runner.run(HookName.AFTER_CREATE, "true", workspace, env, 10_000) }

        assertTrue(result.ok, result.toString())
        assertEquals(root.resolve("T"), sandbox.temp.parent, "the host's user temporary folder")
        val name = sandbox.temp.fileName.toString()
        assertTrue(name.startsWith("loop-hook-p${ProcessHandle.current().pid()}-"), name)
        assertFalse(sandbox.temp.exists())
    }

    @Test
    fun `m5-24 the first sandboxed hook sweeps the temporary folders a gone Loop left, never a live one's or a link's target`() {
        val tempRoot = root.resolve("tmp").createDirectories()
        val outside = root.resolve("outside").createDirectories()
        outside.resolve("kept.txt").writeText("kept")
        val dead = ProcessBuilder("true").start().apply { waitFor() }.pid()
        val live = ProcessHandle.current().pid()

        fun folder(name: String): Path =
            tempRoot.resolve(name).createDirectories().also {
                it.resolve("file").writeText("left")
                Files.createSymbolicLink(it.resolve("link"), outside)
            }
        val gone = folder("loop-hook-gone-0b7c")
        val crashed = folder("loop-hook-p$dead-123")
        val linked = Files.createSymbolicLink(tempRoot.resolve("loop-hook-p$dead-456"), outside)
        val running = folder("loop-hook-p$live-789")
        val unknown = folder("loop-hook-x")
        val sandbox = RecordingSandbox()
        val runner = ShellHookRunner(sandbox = hookSandbox(sandbox, tempRoot = tempRoot))

        val results = (1..2).map { runBlocking { runner.run(HookName.BEFORE_RUN, "true", workspace, env, 10_000) } }

        assertTrue(results.all { it.ok }, results.toString())
        listOf(gone, crashed, linked).forEach { assertFalse(Files.exists(it, LinkOption.NOFOLLOW_LINKS), "$it is swept") }
        assertTrue(running.exists(), "a folder of a Loop still running stays")
        assertTrue(unknown.exists(), "a folder whose name is not one of Loop's hook folders stays")
        assertEquals(listOf("kept.txt"), Files.list(outside).use { list -> list.toList().map { it.fileName.toString() } })
        assertEquals(
            setOf("loop-hook-p$live-789", "loop-hook-x"),
            Files.list(tempRoot).use { list -> list.toList().map { it.fileName.toString() }.toSet() },
        )
    }

    @Test
    fun `m5-24 a temporary folder Loop cannot remove is said on a loop line, the hook's result kept`() {
        val tempRoot = root.resolve("tmp").createDirectories()
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sandbox = RecordingSandbox()
        val runner = ShellHookRunner(sandbox = hookSandbox(sandbox, tempRoot = tempRoot), warn = { lines += it })

        try {
            // The hook takes the write right of the folder its temporary folder sits in, so Loop cannot move it away.
            val result = runBlocking { runner.run(HookName.AFTER_RUN, "chmod 500 '$tempRoot'", workspace, env, 10_000) }

            assertTrue(result.ok, result.toString())
            val line = lines.single()
            assertTrue(line.startsWith("loop: "), line)
            assertContains(line, sandbox.temp.toString())
        } finally {
            Files.setPosixFilePermissions(tempRoot, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `m5-24 what the sweep cannot delete is said on one loop line, the hook still runs`() {
        // Review round 4 of #220: a sweep that fails is said, never silent.
        val tempRoot = root.resolve("tmp").createDirectories()
        val dead = ProcessBuilder("true").start().apply { waitFor() }.pid()
        val stuck = tempRoot.resolve("loop-hook-p$dead-1").resolve("stuck").createDirectories()
        stuck.resolve("file").writeText("left")
        Files.setPosixFilePermissions(stuck, PosixFilePermissions.fromString("r-x------"))
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val runner = ShellHookRunner(sandbox = hookSandbox(RecordingSandbox(), tempRoot = tempRoot), warn = { lines += it })

        try {
            val results = (1..2).map { runBlocking { runner.run(HookName.BEFORE_RUN, "true", workspace, env, 10_000) } }

            assertTrue(results.all { it.ok }, results.toString())
            val line = lines.single()
            assertTrue(line.startsWith("loop: "), line)
            assertContains(line, tempRoot.toString())
        } finally {
            Files.walk(tempRoot).use { all ->
                all.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.forEach {
                    Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------"))
                }
            }
        }
    }

    /**
     * m5-24: a sandbox that records each command it wrapped, how often each was released and asked for its denials,
     * starts the command unwrapped and hands back [denials].
     */
    private class RecordingSandbox(
        private val denials: List<SandboxDenial> = emptyList(),
    ) : Sandbox {
        override val kind = "fake"
        val environments = java.util.concurrent.CopyOnWriteArrayList<Map<String, String>>()
        val released =
            java.util.concurrent.atomic
                .AtomicInteger()
        val asked =
            java.util.concurrent.atomic
                .AtomicInteger()

        /** The `TMPDIR` of the last command wrapped. */
        val temp: Path get() = Path.of(environments.last().getValue("TMPDIR"))

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand {
            environments += command.environment
            return object : SandboxedCommand {
                override val argv = command.argv
                override val environment = command.environment

                override fun denials(): List<SandboxDenial> = denials.also { asked.incrementAndGet() }

                override fun release() {
                    released.incrementAndGet()
                }
            }
        }
    }

    @Test
    fun `m5-39 a sandboxed hook gets the variables of sandbox env`() {
        val sandbox = RecordingSandbox()
        val config = SandboxConfig(FakeSandboxProvider.KIND, env = mapOf("GRADLE_USER_HOME" to "/opt/gradle-loop"))
        val runner = ShellHookRunner(sandbox = hookSandbox(sandbox, config = config))

        val result =
            runBlocking { runner.run(HookName.AFTER_CREATE, "echo \"${'$'}GRADLE_USER_HOME\" > gradle.txt", workspace, env, 10_000) }

        assertTrue(result.ok, result.toString())
        assertEquals("/opt/gradle-loop", sandbox.environments.single()["GRADLE_USER_HOME"])
        assertEquals(listOf("/opt/gradle-loop"), workspace.resolve("gradle.txt").readLines())
    }

    @Test
    fun `m5-24 a sandboxed hook that times out is stopped with its children, released, its temporary folder removed`() {
        val denial = SandboxDenial("file-write-create", "/elsewhere")
        val sandbox = RecordingSandbox(listOf(denial))
        val runner = ShellHookRunner(sandbox = hookSandbox(sandbox))

        val result =
            runBlocking {
                runner.run(HookName.AFTER_CREATE, "echo started; sleep 60 & echo \$! > child.pid; wait", workspace, env, 1_000)
            }

        assertTrue(result.timedOut, result.toString())
        assertFalse(result.ok)
        assertTrue("started" in result.output, result.output)
        val child =
            workspace
                .resolve("child.pid")
                .readText()
                .trim()
                .toLong()
        assertTrue(gone(child), "child $child still alive")
        assertEquals(listOf(denial), result.denials, "a timed out hook still hands back its denials")
        assertEquals(1, sandbox.asked.get())
        assertEquals(1, sandbox.released.get(), "the wrapped command is released once")
        assertFalse(sandbox.temp.exists(), "the hook's temporary folder is removed")
    }

    @Test
    fun `m5-24 a sandboxed hook stopped by a cancel asks for no denials, is released and its temporary folder removed`() {
        val sandbox = RecordingSandbox(listOf(SandboxDenial("file-read-data", "/secret")))
        val runner = ShellHookRunner(sandbox = hookSandbox(sandbox))
        var partial: HookResult? = null
        runBlocking {
            val job =
                launch {
                    runner.run(
                        HookName.BEFORE_RUN,
                        "echo fetching; sleep 60 & echo \$! > child.pid; touch ready; wait",
                        workspace,
                        env,
                        20_000,
                    ) {
                        partial = it
                    }
                }
            val ready = workspace.resolve("ready")
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!ready.exists() && System.nanoTime() < deadline) delay(20)
            assertTrue(ready.exists(), "the hook started")
            job.cancel()
            job.join()
        }

        val result = assertNotNull(partial, "the runner handed a partial result")
        assertTrue(result.stopped)
        assertEquals(emptyList(), result.denials)
        val child =
            workspace
                .resolve("child.pid")
                .readText()
                .trim()
                .toLong()
        assertTrue(gone(child), "child $child still alive")
        assertEquals(0, sandbox.asked.get(), "a stopped hook asks for no denials")
        assertEquals(1, sandbox.released.get(), "the wrapped command is released once")
        assertFalse(sandbox.temp.exists(), "the hook's temporary folder is removed")
    }

    @Test
    fun `m5-24 a cancel while a sandboxed hook starts still stops its group, releases it and removes its temporary folder`() {
        val sandbox = RecordingSandbox()
        var session: SessionProcess? = null
        var thrown: Throwable? = null
        try {
            runBlocking {
                launch {
                    val self = coroutineContext.job
                    val cancelling =
                        ShellHookRunner(
                            start = { command, cwd, env ->
                                SessionProcess.start(command, cwd, env).also {
                                    session = it
                                    self.cancel()
                                }
                            },
                            sandbox = hookSandbox(sandbox),
                        )
                    try {
                        cancelling.run(HookName.AFTER_CREATE, "sleep 30", workspace, env, 20_000)
                    } catch (e: CancellationException) {
                        thrown = e
                        throw e
                    }
                }
            }
            val started = assertNotNull(session, "the hook was started")
            assertTrue(thrown is CancellationException, "run threw $thrown")
            val pgid = started.process.pid()
            assertTrue(gone(pgid), "hook process $pgid still alive")
            assertTrue(groupGone(pgid), "process group $pgid still has members")
            assertEquals(0, sandbox.asked.get(), "a cancelled hook asks for no denials")
            assertEquals(1, sandbox.released.get(), "the wrapped command is released once")
            assertFalse(sandbox.temp.exists(), "the hook's temporary folder is removed")
        } finally {
            session?.process?.pid()?.let { signalGroup(it, "KILL") }
        }
    }

    @Test
    fun `HookSandbox environment inserts the real git bin directory just before usr bin without hiding earlier PATH entries`() {
        val fakeDev = root.resolve("dev-usr").createDirectories()
        val fakeBin = fakeDev.resolve("bin").createDirectories()
        val fakeExec = fakeDev.resolve("libexec/git-core").createDirectories()
        val fakeGit = fakeBin.resolve("git").also { it.writeText("#!/bin/sh\n") }
        Files.setPosixFilePermissions(
            fakeGit,
            java.nio.file.attribute.PosixFilePermissions
                .fromString("rwxr-xr-x"),
        )
        val brewBin = root.resolve("brew-bin").createDirectories()
        val hostHome = createTempDirectory("loop-hooks-git-home").toRealPath()
        val hostPaths =
            HostPaths(
                home = hostHome,
                userTemp = root.resolve("T").createDirectories(),
                userCache = root.resolve("C").createDirectories(),
                keychainFile = hostHome.resolve("Library/Keychains/loop.keychain-db"),
                agentPath = "$brewBin:/usr/bin:/bin",
                gitExecPath = listOf(fakeExec),
            )
        val sandbox =
            HookSandbox(
                sandbox = FakeSandbox(),
                config = SandboxConfig(FakeSandboxProvider.KIND),
                deny = DenyList(),
                project = root.resolve("project").createDirectories(),
                workspaceRoot = workspace.parent,
                loopHome = hostHome.resolve(".loop"),
                host = { Result.success(hostPaths) },
                tempRoot = root.resolve("tmp").createDirectories(),
            )
        val hookTemp = root.resolve("hook-tmp").createDirectories()

        val withBrew = sandbox.environment(mapOf("PATH" to "$brewBin:/usr/bin:/bin"), workspace, hookTemp)
        assertEquals("$brewBin:$fakeBin:/usr/bin:/bin", withBrew["PATH"])

        // When Homebrew already provides git ahead of /usr/bin, PATH stays untouched.
        val brewGit = brewBin.resolve("git").also { it.writeText("#!/bin/sh\n") }
        Files.setPosixFilePermissions(
            brewGit,
            java.nio.file.attribute.PosixFilePermissions
                .fromString("rwxr-xr-x"),
        )
        val withBrewGit = sandbox.environment(mapOf("PATH" to "$brewBin:/usr/bin:/bin"), workspace, hookTemp)
        assertEquals("$brewBin:/usr/bin:/bin", withBrewGit["PATH"])
    }

    @Test
    fun `HookSandbox environment leaves PATH unchanged when host fails or gitExecPath is empty`() {
        val hostHome = createTempDirectory("loop-hooks-empty-home").toRealPath()
        val hookTemp = root.resolve("hook-tmp-empty").createDirectories()
        val failing =
            HookSandbox(
                sandbox = FakeSandbox(),
                config = SandboxConfig(FakeSandboxProvider.KIND),
                deny = DenyList(),
                project = root.resolve("project").createDirectories(),
                workspaceRoot = workspace.parent,
                loopHome = hostHome.resolve(".loop"),
                host = { Result.failure(IllegalStateException("no host")) },
                tempRoot = root.resolve("tmp").createDirectories(),
            )
        val emptyExec =
            HookSandbox(
                sandbox = FakeSandbox(),
                config = SandboxConfig(FakeSandboxProvider.KIND),
                deny = DenyList(),
                project = root.resolve("project").createDirectories(),
                workspaceRoot = workspace.parent,
                loopHome = hostHome.resolve(".loop"),
                host = {
                    Result.success(
                        HostPaths(
                            home = hostHome,
                            userTemp = root.resolve("T").createDirectories(),
                            userCache = root.resolve("C").createDirectories(),
                            keychainFile = hostHome.resolve("Library/Keychains/loop.keychain-db"),
                            agentPath = "/usr/bin:/bin",
                            gitExecPath = emptyList(),
                        ),
                    )
                },
                tempRoot = root.resolve("tmp").createDirectories(),
            )

        val failWarnings = mutableListOf<String>()
        val emptyWarnings = mutableListOf<String>()
        assertEquals("/usr/bin:/bin", failing.environment(mapOf("PATH" to "/usr/bin:/bin"), workspace, hookTemp, failWarnings::add)["PATH"])
        assertEquals(
            "/usr/bin:/bin",
            emptyExec.environment(mapOf("PATH" to "/usr/bin:/bin"), workspace, hookTemp, emptyWarnings::add)["PATH"],
        )
        assertEquals(1, failWarnings.size, "$failWarnings")
        assertTrue("no host" in failWarnings.single(), failWarnings.single())
        assertEquals(1, emptyWarnings.size, "$emptyWarnings")
        assertTrue("git exec path is empty" in emptyWarnings.single(), emptyWarnings.single())
    }

    /** True once process group [pgid] has no member, polled up to 2 s. */
    private fun groupGone(pgid: Long): Boolean {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            if (!signalGroup(pgid, "0")) return true
            Thread.sleep(50)
        }
        return false
    }

    /** Sends [signal] to process group [pgid]; true when a member received it. */
    private fun signalGroup(
        pgid: Long,
        signal: String,
    ): Boolean =
        ProcessBuilder("sh", "-c", "kill -s \"\$1\" -- \"-\$2\" 2>/dev/null", "sh", signal, pgid.toString())
            .start()
            .waitFor() == 0

    /** True once [pid] is not alive, polled up to 2 s (plan R12). */
    private fun gone(pid: Long): Boolean {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            if (ProcessHandle.of(pid).map { it.isAlive }.orElse(false) == false) return true
            Thread.sleep(50)
        }
        return false
    }

    private companion object {
        /** Variables a login shell sets or changes itself. */
        val SHELL_SET = setOf("PATH", "HOME", "PWD", "OLDPWD", "SHLVL", "_", "SHELL", "LOGNAME", "USER")
    }
}
