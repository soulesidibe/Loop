package loop.core.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import loop.core.process.SessionProcess
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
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
