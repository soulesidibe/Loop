package loop.core.verify

import kotlinx.coroutines.runBlocking
import loop.api.FakeSandbox
import loop.core.process.SessionProcess
import loop.core.process.ShellRun
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.workflow.CheckConfig
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A sandboxed check finds its tools in the order of the `PATH` it is given, although its login shell reorders it: on
 * macOS `/etc/profile` puts `/usr/bin` first, on some Linux systems it sets another `PATH`. The fake sandbox runs the
 * command unwrapped, so this runs on both. The root's name never starts with `loop`, which every profile denies in the
 * temporary folders.
 */
class CheckPathTest {
    private val root: Path = createTempDirectory("check-path").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val workspaceRoot: Path = root.resolve("workspaces").createDirectories()
    private val workspace: Path = workspaceRoot.resolve("v-1").createDirectories()
    private val hostPaths =
        HostPaths(
            home = home,
            userTemp = root.resolve("T").createDirectories(),
            userCache = root.resolve("C").createDirectories(),
            keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
            agentPath = SYSTEM,
        )
    private val sandbox = FakeSandbox()
    private val runner =
        CoreCheckRunner(
            sandbox =
                Result.success(
                    CheckSandbox(
                        sandbox = sandbox,
                        config = SandboxConfig(kind = sandbox.kind),
                        deny = DenyList(),
                        loopHome = home.resolve(".loop").createDirectories(),
                        workspaceRoot = workspaceRoot,
                        host = hostPaths,
                        tempRoot = hostPaths.userTemp,
                    ),
                ),
        )

    /** A `uname`, which every system has in `/usr/bin` or `/bin` too, that prints [says], in [folder]. */
    private fun uname(
        folder: Path,
        says: String,
    ) {
        folder.createDirectories().resolve("uname").apply {
            writeText("#!/bin/sh\necho \"$says\"\n")
            setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    private fun check(
        script: String,
        path: String? = SYSTEM,
        process: CheckProcess = CheckProcess.CHECK,
    ): CheckResult {
        val env = mapOf("HOME" to home.toString()) + listOfNotNull(path?.let { "PATH" to it })
        return runBlocking { runner.run(CheckConfig.Command(script), workspace, env, process) }
    }

    @Test
    fun `a tool the user has before the system folders wins in a check and in a holdout check`() {
        val bin = root.resolve("my tools/bin")
        uname(bin, "the user's own")

        CheckProcess.entries.forEach {
            val result = check("uname", "$bin:$SYSTEM", it)

            assertTrue(result.passed, "$it: $result")
            assertEquals("the user's own\n", result.output, it.name)
        }
    }

    @Test
    fun `the PATH of the check comes first, whole and in order, and that of the login shell after it`() {
        val path = "/opt/z/bin:/opt/a/bin:$SYSTEM"

        val result = check(PRINT_PATH, path)

        assertTrue(result.output.startsWith(path), result.output)
    }

    @Test
    fun `only absolute folders are put first, so no program of the workspace takes the place of a system one`() {
        uname(workspace, "planted")
        uname(workspace.resolve("bin"), "planted")
        // The folders put first for each PATH. The login shell sets what follows: a PATH of its own, or the one it got.
        val fronts =
            mapOf(
                null to "",
                "" to "",
                "." to "",
                "bin" to "",
                ":" to "",
                ".:$SYSTEM" to "$SYSTEM:",
                "bin:$SYSTEM" to "$SYSTEM:",
                ":$SYSTEM" to "$SYSTEM:",
                "/usr/bin:.:/bin:" to "$SYSTEM:",
            )

        fronts.forEach { (path, front) ->
            val login = shell(listOf("-lc", PRINT_PATH), path)

            assertEquals(front + login, shell(sandboxedCheckCommand(PRINT_PATH, path).drop(1), path), "PATH $path")
            if (front.isNotEmpty()) {
                assertTrue("planted" !in shell(sandboxedCheckCommand("uname", path).drop(1), path), "PATH $path runs a planted uname")
            }
        }
    }

    /** What `/bin/sh` prints for [args] in the workspace, by its path: the command is tested here, not what finds its shell. */
    private fun shell(
        args: List<String>,
        path: String?,
    ): String {
        val builder =
            ProcessBuilder(listOf("/bin/sh") + args)
                .directory(workspace.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().clear()
        path?.let { builder.environment()["PATH"] = it }
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        return output
    }

    @Test
    fun `the command reaches its shell as it is written, and its exit code comes back`() {
        val quoted = check("printf '%s|' \"\$0\" \"\$#\" 'a  b' \"it's\" '\$1 \${2}'\nprintf end")
        assertEquals("sh|0|a  b|it's|\$1 \${2}|end", quoted.output)

        assertEquals(3, check("exit 3").exitCode)
        assertEquals(CheckResult.COMMAND_NOT_FOUND, check("no-such-command-of-loop").exitCode)
    }

    @Test
    fun `a check with no sandbox keeps its login shell alone`() {
        val started = mutableListOf<List<String>>()
        val shell =
            ShellRun(start = { command, cwd, env ->
                started += command
                SessionProcess.start(command, cwd, env, inheritEnv = false)
            })

        val result = runBlocking { CoreCheckRunner(shell).run(CheckConfig.Command("true"), workspace, mapOf("PATH" to SYSTEM)) }

        assertTrue(result.passed, result.toString())
        assertEquals(listOf(listOf("sh", "-lc", "true")), started)
    }

    private companion object {
        const val SYSTEM = "/usr/bin:/bin"
        const val PRINT_PATH = "printf %s \"\$PATH\""
    }
}
