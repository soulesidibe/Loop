package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.SandboxDenial
import loop.api.SandboxProvider
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CheckProcess
import loop.core.verify.CheckResult
import loop.core.verify.CoreCheckRunner
import loop.core.verify.Holdouts
import loop.core.workflow.CheckConfig
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * m5-23, story 153: a check and a holdout check started by the core check runner under a real `sandbox-exec`, on a
 * temporary project with a temporary `HOME`. The profiles are the ones `Profiles.check` and `Profiles.holdout` build,
 * through [CheckSandbox] and the Seatbelt provider found through `ServiceLoader`, the path `loop run` takes. A visible
 * check that reads the holdout folder, or a keychain file the profile denies (through `security` and by reading it),
 * fails with a denial through the seam; a holdout check reads the holdout folder; a check writing in its workspace
 * passes. Skips with a reason off macOS and inside an outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is
 * set, as in the macOS CI job. The keychain of the cases is the test home's own, made with `security` under that `HOME`,
 * and the owner's search list and default keychain are checked before and after.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class CheckProfileSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var loopHome: Path
    private lateinit var workspace: Path
    private lateinit var holdoutFile: Path
    private lateinit var keychain: Path
    private lateinit var userKeychains: List<String>
    private lateinit var runner: CoreCheckRunner
    private lateinit var env: Map<String, String>
    private lateinit var logHold: RealSeatbelt.LogHold
    private var madeKeychain = false
    private val secret = "check-secret-" + UUID.randomUUID()

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(CheckProfileSeatbeltTest::class.java)
        userKeychains = userKeychainDomain()
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "check-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        loopHome = home.resolve(".loop").createDirectories()
        home.resolve("Library/Preferences").createDirectories()
        val keychains = home.resolve("Library/Keychains").createDirectories()
        holdoutFile =
            Holdouts
                .dir(loopHome)
                .resolve("Probe-1")
                .createDirectories()
                .resolve("acceptance.sh")
                .also { it.writeText("#!/bin/sh\n# $secret\nexit 0\n") }
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        workspace = workspaceRoot.resolve("Probe-1").createDirectories()

        // A keychain of the test home, never in the owner's search list: `security` keeps its list under this HOME.
        keychain = keychains.resolve("probe.keychain-db")
        security("create-keychain", "-p", KEYCHAIN_PASSWORD, keychain.toString())
        madeKeychain = true
        security("set-keychain-settings", keychain.toString())
        security("add-generic-password", "-A", "-a", "probe", "-s", ITEM, "-w", secret, keychain.toString())
        // Outside the profile, `security` reads the item with no prompt: under the profile only the sandbox can stop it.
        assertEquals(secret, security("find-generic-password", "-s", ITEM, "-w", keychain.toString()).trim())

        val path = "/usr/bin:/bin:/usr/sbin:/sbin"
        val hostEnv = mapOf("HOME" to home.toString(), "PATH" to path)
        val host = hostPaths(hostEnv, home, keychains.resolve("loop.keychain-db")).getOrThrow()
        val sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }.create()
        val checks =
            CheckSandbox(
                sandbox = sandbox,
                config = SandboxConfig(kind = "seatbelt"),
                deny = DenyList(),
                loopHome = loopHome,
                workspaceRoot = workspaceRoot,
                host = host,
                tempRoot = root.resolve("tmp"),
            )
        runner = CoreCheckRunner(sandbox = Result.success(checks))
        val user = System.getProperty("user.name")
        env = hostEnv + mapOf("USER" to user, "LOGNAME" to user, "LANG" to "en_US.UTF-8")
    }

    @AfterAll
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        if (madeKeychain) runCatching { security("delete-keychain", keychain.toString()) }.onFailure { failures.add(it) }
        runCatching { if (::root.isInitialized) root.toFile().deleteRecursively() }.onFailure { failures.add(it) }
        runCatching { if (::userKeychains.isInitialized) assertUserKeychainsKept() }.onFailure { failures.add(it) }
        runCatching { if (::logHold.isInitialized) logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    fun `a visible check that reads the holdout folder fails`() {
        val run = check("cat '$holdoutFile'")

        run.assertDenied("the visible check's holdout read") {
            it.operation.startsWith("file-read") && it.target.startsWith(Holdouts.dir(loopHome).toString())
        }
        assertFalse(secret in run.result.output, run.describe())
    }

    @Test
    fun `a visible check that reads an item of a denied keychain through security fails`() {
        val run = check("security find-generic-password -s $ITEM -w '$keychain'")

        run.assertDenied("security on the keychain") {
            (it.operation.startsWith("file-read") && it.target == keychain.toString()) ||
                (it.operation == "mach-lookup" && it.target.startsWith("com.apple.SecurityServer"))
        }
        assertFalse(secret in run.result.output, run.describe())
    }

    @Test
    fun `a visible check that reads a denied keychain file fails`() {
        val run = check("cat '$keychain' > /dev/null")

        run.assertDenied("the keychain file read") { it.operation == "file-read-data" && it.target == keychain.toString() }
    }

    @Test
    fun `a holdout check reads the holdout folder`() {
        val run = check("test \"${'$'}LOOP_HOLDOUT\" = '${Holdouts.dir(loopHome)}' && cat '$holdoutFile'", CheckProcess.HOLDOUT)

        run.assertPassed()
        assertTrue(secret in run.result.output, run.describe())
    }

    @Test
    fun `a check writing in the workspace and its TMPDIR passes`() {
        val run = check("echo built > built.txt && echo tmp > \"${'$'}TMPDIR/tmp.txt\" && cat \"${'$'}TMPDIR/tmp.txt\"")

        run.assertPassed()
        assertEquals("built\n", workspace.resolve("built.txt").readText())
        assertTrue("tmp" in run.result.output, run.describe())
    }

    /** What one check run did, and how long the runner took past the check's own process, the wait for its denials. */
    private data class Run(
        val result: CheckResult,
        val overheadMs: Long,
        val again: (() -> Run)?,
    ) {
        val denials: List<SandboxDenial> get() = result.sandbox?.denials.orEmpty()

        fun describe(): String =
            "exit ${result.exitCode}, could not run: ${result.couldNotRun}, output: ${result.output.take(MAX_SHOWN)}, " +
                "denials: ${denials.distinct().take(MAX_DENIALS_SHOWN).joinToString("; ") { "${it.operation} ${it.target}" }}, " +
                "gap: ${result.sandbox?.gap}"

        /**
         * The check failed and Seatbelt denied it at least one operation that [expected] accepts. The denials are best
         * effort (m5-38): a check that failed without its expected denial runs again, at most [DENIAL_RETRIES] more times.
         */
        fun assertDenied(
            what: String,
            expected: (SandboxDenial) -> Boolean,
        ) {
            var run = this
            repeat(DENIAL_RETRIES) {
                val rerun = run.again
                if (run.result.passed || run.denials.any(expected) || rerun == null) return@repeat
                println("check: the expected denial is missing, the check runs again\n  ${run.describe()}")
                run = rerun()
            }
            assertTrue(run.result.couldNotRun == null, "$what could not run: ${run.describe()}")
            assertFalse(run.result.passed, "$what passed: ${run.describe()}")
            assertTrue(run.denials.any(expected), "$what failed without the expected denial: ${run.describe()}")
        }

        fun assertPassed() = assertTrue(result.passed, describe())
    }

    /** Runs [script] as a command check of the kind [process] in the workspace, through the core check runner. */
    private fun check(
        script: String,
        process: CheckProcess = CheckProcess.CHECK,
    ): Run {
        val holdoutEnv = if (process == CheckProcess.HOLDOUT) mapOf(Holdouts.ENV to Holdouts.dir(loopHome).toString()) else emptyMap()
        val started = System.nanoTime()
        val result = runBlocking { runner.run(CheckConfig.Command(script, timeoutMs = TIMEOUT_MS), workspace, env + holdoutEnv, process) }
        val overheadMs = (System.nanoTime() - started) / 1_000_000 - result.durationMs
        val run = Run(result, overheadMs) { check(script, process) }
        // The report keeps what each check did and what the runner added past its process, for the docs and a CI run's record.
        println("check: $script\n  ${process.kind}, ran ${result.durationMs} ms, then $overheadMs ms more\n  ${run.describe()}")
        return run
    }

    /** Fails when the class changed the owner's keychain search list or default keychain. */
    private fun assertUserKeychainsKept() = assertEquals(userKeychains, userKeychainDomain(), "the owner's keychains changed")

    /** The owner's keychain search list and default keychain, as `security` reports them with the test JVM's `HOME`. */
    private fun userKeychainDomain(): List<String> =
        host("security", "list-keychains", "-d", "user").lines().map { it.trim() }.filter { it.isNotEmpty() } +
            host("security", "default-keychain", "-d", "user").trim()

    /** Runs `security` with the test's own `HOME`, so what it keeps goes to that home, never to the owner's user domain. */
    private fun security(vararg args: String): String = host("/usr/bin/security", *args, env = mapOf("HOME" to home.toString()))

    /** Runs [command] on the host, outside any profile, with [env] over the test JVM's; fails the test when it fails. */
    private fun host(
        vararg command: String,
        env: Map<String, String> = emptyMap(),
    ): String {
        val builder = ProcessBuilder(*command).redirectErrorStream(true)
        builder.environment().putAll(env)
        val process = builder.start()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("${command.joinToString(" ")} did not end within 60 seconds")
        }
        val said = output.get(10, TimeUnit.SECONDS)
        if (process.exitValue() != 0) fail("${command.joinToString(" ")} failed, exit ${process.exitValue()}: $said")
        return said
    }

    private companion object {
        const val ITEM = "loop-check-probe"
        const val KEYCHAIN_PASSWORD = "probe"
        const val TIMEOUT_MS = 60_000L
        const val MAX_SHOWN = 2_000
        const val MAX_DENIALS_SHOWN = 40

        /** How many more times a check whose expected denial is missing runs again, see `Run.assertDenied`. */
        const val DENIAL_RETRIES = 2
    }
}
