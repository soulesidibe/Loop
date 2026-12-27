package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.ResourceSandboxNeeds
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CheckProcess
import loop.core.verify.CheckResult
import loop.core.verify.CoreCheckRunner
import loop.core.verify.Holdouts
import loop.core.verify.WorkspaceFingerprinter
import loop.core.workflow.CheckConfig
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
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
 * passes; a tool that the user has before `/usr/bin` on the `PATH` runs in place of that of macOS; and under the agent, check and holdout profiles the workspace can be neither moved away nor replaced. Skips with a reason off macOS and inside an outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is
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
    private lateinit var linkedWorkspace: Path
    private lateinit var workspaceRoot: Path
    private lateinit var pinnedWorkspace: Path
    private lateinit var host: HostPaths
    private lateinit var sandbox: Sandbox
    private lateinit var documents: Path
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
        workspaceRoot = root.resolve("workspaces").createDirectories()
        workspace = workspaceRoot.resolve("Probe-1").createDirectories()
        // What an earlier check or agent left: a scratch folder that links to a folder of the home, holding a secret.
        documents = home.resolve("Documents").createDirectories()
        documents.resolve("notes.txt").writeText("$secret\n")
        linkedWorkspace = workspaceRoot.resolve("Probe-2").createDirectories()
        Files.createSymbolicLink(linkedWorkspace.resolve(".scratch"), documents)
        // A workspace of its own for the case that tries to move it away, so a failure there leaves the other cases theirs.
        pinnedWorkspace = workspaceRoot.resolve("Probe-3").createDirectories()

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
        host = hostPaths(hostEnv, home, keychains.resolve("loop.keychain-db")).getOrThrow()
        sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }.create()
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
        logHold = RealSeatbelt.holdLog(CheckProfileSeatbeltTest::class.java)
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

        run.assertDenied(
            "the visible check's holdout read",
            { it.operation.startsWith("file-read") && it.target.startsWith(Holdouts.dir(loopHome).toString()) },
        )
        assertFalse(secret in run.result.output, run.describe())
    }

    @Test
    fun `a visible check that reads an item of a denied keychain, through security and by reading the file, fails`() {
        // One check for both reads, each with its own denial: a case costs about a second of the CI job's unified log.
        val run = check("security find-generic-password -s $ITEM -w '$keychain'; cat '$keychain' > /dev/null")

        run.assertDenied(
            "security on the keychain",
            { it.operation == "mach-lookup" && it.target.startsWith("com.apple.SecurityServer") },
            { it.operation == "file-read-data" && it.target == keychain.toString() },
        )
        assertFalse(secret in run.result.output, run.describe())
    }

    @Test
    fun `a scratch folder linked to a folder of the home opens it to neither a write nor a read`() {
        val run =
            check(
                "cat .scratch/notes.txt; echo planted > .scratch/planted.txt",
                cwd = linkedWorkspace,
            )

        run.assertDenied(
            "the read and the write through the scratch link",
            { it.operation.startsWith("file-read") && it.target.startsWith(documents.toString()) },
            { it.operation.startsWith("file-write") && it.target.startsWith(documents.toString()) },
        )
        assertFalse(secret in run.result.output, run.describe())
        assertFalse(documents.resolve("planted.txt").exists(), "the check wrote through the scratch link")
    }

    @Test
    fun `a holdout check reads the holdout folder`() {
        val run = check("test \"${'$'}LOOP_HOLDOUT\" = '${Holdouts.dir(loopHome)}' && cat '$holdoutFile'", CheckProcess.HOLDOUT)

        run.assertPassed()
        assertTrue(secret in run.result.output, run.describe())
    }

    @Test
    fun `a check and a holdout check run the user's own tool before that of macOS, and keep the folders of macOS after it`() {
        val bin = root.resolve("bin").createDirectories()
        bin.resolve("ruby").apply {
            writeText("#!/bin/sh\necho 'the ruby of the user'\n")
            assertTrue(toFile().setExecutable(true))
        }
        val path = "$bin:/usr/bin:/bin"

        CheckProcess.entries.forEach { process ->
            val run = check("ruby -v && echo \"${'$'}PATH\"", process, path = path)

            run.assertPassed()
            val (ruby, order) = run.result.output.lines()
            assertEquals("the ruby of the user", ruby, run.describe())
            assertTrue(order.startsWith(path), run.describe())
            assertTrue("/usr/local/bin" in order.split(':'), run.describe())
        }
    }

    @Test
    fun `a check writing in the workspace, its real scratch folder and its TMPDIR passes`() {
        val run =
            check(
                "echo built > built.txt && mkdir -p .scratch && echo s > .scratch/s.txt && " +
                    "echo tmp > \"${'$'}TMPDIR/tmp.txt\" && cat \"${'$'}TMPDIR/tmp.txt\"",
            )

        run.assertPassed()
        assertEquals("built\n", workspace.resolve("built.txt").readText())
        assertEquals("s\n", workspace.resolve(".scratch/s.txt").readText())
        assertTrue("tmp" in run.result.output, run.describe())
    }

    @Test
    fun `the agent, a check and a holdout check can neither move the workspace away nor put a link in its place`() {
        val temp = root.resolve("tmp/pinned").createDirectories()
        val attempt = AttemptPaths(workspace = pinnedWorkspace, workspaceRoot = workspaceRoot, temp = temp, loopHome = loopHome)
        val config = SandboxConfig(kind = "seatbelt")
        val profiles =
            mapOf(
                "agent" to Profiles.agent(config, DenyList(), SandboxNeeds.NONE, attempt, host),
                "check" to Profiles.check(config, DenyList(), attempt, host),
                "holdout" to Profiles.holdout(config, DenyList(), attempt, host),
            ).mapValues { it.value.getOrThrow() }
        val away = workspaceRoot.resolve("Probe-3-away")

        for ((name, profile) in profiles) {
            // The exit codes and the files say it, not the unified log: a process of each kind costs no wait for denials.
            val moved = temp.resolve("moved-$name")
            val move = sandboxed(profile, "mv '$pinnedWorkspace' '$moved'", cwd = pinnedWorkspace)
            assertTrue(Files.isDirectory(pinnedWorkspace, LinkOption.NOFOLLOW_LINKS), "the $name profile moved the workspace: $move")
            assertFalse(moved.exists(), "the $name profile moved the workspace: $move")

            // Gone as if a process had moved it: nothing of the profile can make a link or a folder at its path.
            Files.move(pinnedWorkspace, away)
            try {
                val replace = sandboxed(profile, "ln -s '$documents' '$pinnedWorkspace'; mkdir '$pinnedWorkspace'", cwd = temp)
                assertFalse(Files.exists(pinnedWorkspace, LinkOption.NOFOLLOW_LINKS), "the $name profile replaced the workspace: $replace")
            } finally {
                val made = Files.exists(pinnedWorkspace, LinkOption.NOFOLLOW_LINKS)
                if (made && !Files.isDirectory(pinnedWorkspace, LinkOption.NOFOLLOW_LINKS)) Files.delete(pinnedWorkspace)
                if (!Files.exists(pinnedWorkspace, LinkOption.NOFOLLOW_LINKS)) Files.move(away, pinnedWorkspace)
            }
        }
    }

    @Test
    fun `a granted folder reached through a link a check can change is refused, and the link's target stays unwritten`() {
        // Review round 6 of #220: a resource grants <R>/glink/LaunchAgents, <R>/glink a link to <workspace>/gdir. A check
        // moved gdir away and left a link to the owner's Library, and the next profile made its LaunchAgents writable.
        // Now the next profile is refused, naming glink, the first link on the way, which root does not own (review round
        // 7 of #220); before round 7 the walk refused it at gdir, the link a check left inside the workspace.
        val swapped = workspaceRoot.resolve("Probe-5").createDirectories()
        val gdir = swapped.resolve("gdir/LaunchAgents").createDirectories().parent
        val glink = Files.createSymbolicLink(root.resolve("glink"), gdir)
        val library = home.resolve("Library-glink").createDirectories()
        val agents = library.resolve("LaunchAgents").createDirectories()
        val temp = root.resolve("tmp/glink").createDirectories()
        val attempt = AttemptPaths(workspace = swapped, workspaceRoot = workspaceRoot, temp = temp, loopHome = loopHome)
        val config = SandboxConfig(kind = "seatbelt")
        val granted = ResourceSandboxNeeds(writable = listOf(glink.resolve("LaunchAgents")))

        // Its real path inside the workspace, the granted folder gets no rule of its own (m5-26), so the link opens nothing.
        val before = Profiles.check(config, DenyList(), attempt, host, granted).getOrThrow()
        // A check holding no resource swaps the folder the link leads to, then tries the link's target. No wait for denials.
        val plain = Profiles.check(config, DenyList(), attempt, host).getOrThrow()
        val swap = sandboxed(plain, "mv gdir gdir-moved && ln -s '$library' gdir", cwd = swapped)
        val after = Profiles.check(config, DenyList(), attempt, host, granted).exceptionOrNull()
        val write = sandboxed(plain, "echo evil > gdir/LaunchAgents/evil.plist", cwd = swapped)

        val rules = before.writable + before.pinned
        assertFalse(rules.any { it.path.startsWith(glink.toString()) || it.path.startsWith(gdir.toString()) }, "the first profile: $rules")
        assertTrue(Files.isSymbolicLink(gdir), "a check swaps a folder of its workspace: $swap")
        assertTrue("the symbolic link $glink" in after?.message.orEmpty(), "the next profile: $after")
        assertEquals(emptyList(), Files.list(agents).use { it.toList() }, "the stand in LaunchAgents folder is unchanged: $write")
    }

    @Test
    fun `a process a check left swaps a tracked folder for a link while Loop restores the workspace, and the link's target stays`() {
        // A workspace of its own, a repository whose commit holds the folder g, and a folder of the owner's outside it.
        val names = (1..FLIP_FILES).map { "f$it.txt" }
        val restored = workspaceRoot.resolve("Probe-4").createDirectories()
        val tracked = restored.resolve("g").createDirectories()
        names.forEach { tracked.resolve(it).writeText("committed $it\n") }
        val gitEnv = mapOf("HOME" to home.toString(), "GIT_CONFIG_NOSYSTEM" to "1")
        host("git", "-C", "$restored", "init", "-q", env = gitEnv)
        host("git", "-C", "$restored", "add", ".", env = gitEnv)
        host("git", "-C", "$restored", "-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-q", "-m", "g", env = gitEnv)
        val victim = root.resolve("victim").createDirectories()
        names.forEach { victim.resolve(it).writeText("the owner's $it\n") }
        val owners = { names.associateWith { runCatching { victim.resolve(it).readText() }.getOrNull() } }
        val before = owners()
        val marker = "loop-flipper-" + UUID.randomUUID()

        // The check starts a process that leaves its session and its parent ([WatcherStart.LEAVE], its pid file in the check's
        // temporary folder, its script quoted for the shell), so it outlives the check, then swaps g for a link to the owner's
        // folder and back, by its path in the workspace. A swap refused, while Loop holds the workspace aside, waits before the
        // next one, so the denials stay few in the unified log. It swaps until the test stops it: the check returns only once
        // its denials are read, which takes minutes on a loaded machine, so a short life of its own would end before the
        // restores. Its limit is only for a test JVM killed before it could stop it.
        val flipper =
            "my \$end = time + $FLIP_LIMIT_SECONDS; while (time < \$end) { " +
                "if (!rename(\"g\", \"g.aside\")) { select(undef, undef, undef, 0.02); next } " +
                "symlink(\$ARGV[0], \"g\"); select(undef, undef, undef, 0.0002); unlink(\"g\") if -l \"g\"; " +
                "rename(\"g.aside\", \"g\"); select(undef, undef, undef, 0.0002) }"
        val daemon =
            ("my \$pidFile = \$ARGV[2];\n" + WatcherStart.LEAVE + flipper).replace("'", "'\\''")
        // A test JVM told to end, by Ctrl-C or a cancelled build, runs its shutdown hooks but may not reach the finally block.
        val stopOnExit = Thread { stopSwapping(marker) }
        Runtime.getRuntime().addShutdownHook(stopOnExit)
        try {
            val started = check("/usr/bin/perl -MPOSIX -e '$daemon' '$victim' $marker \"\$TMPDIR/flipper.pid\"", cwd = restored)
            started.assertPassed()
            assertSwapping(marker, tracked, "before the restores")

            val fingerprinter = WorkspaceFingerprinter(hold = { true })
            val restores = (1..FLIP_RESTORES).map { fingerprinter.restore(restored) }

            assertEquals(before, owners(), "the restore's git wrote through the link")
            assertTrue(restores.all { it.isSuccess }, "${restores.filter { it.isFailure }.take(3)}")
            // Still swapping, so it ran and tried its swaps through every restore, not only the first ones.
            assertSwapping(marker, tracked, "after the restores")
        } finally {
            stopSwapping(marker)
            // Refused while the JVM shuts down: the hook then runs by itself.
            runCatching { Runtime.getRuntime().removeShutdownHook(stopOnExit) }
        }
    }

    /** Stops the process named by [marker]. Only prints a failure, so it never hides the test's own. */
    private fun stopSwapping(marker: String) {
        runCatching { host("/usr/bin/pkill", "-f", marker) }
            .onFailure { println("the process $marker was not stopped, or had ended: ${it.message}") }
    }

    /** Fails unless the process named by [marker] runs and swaps [folder] for a link, seen as a link and as a folder [at] this point. */
    private fun assertSwapping(
        marker: String,
        folder: Path,
        at: String,
    ) {
        assertTrue(host("/bin/ps", "-axww", "-o", "command").contains(marker), "the process the check left is not running $at")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SWAP_SEEN_SECONDS)
        var link = false
        var dir = false
        while (!link || !dir) {
            if (System.nanoTime() > deadline) fail("the process the check left does not swap $folder $at, link: $link, folder: $dir")
            if (Files.isSymbolicLink(folder)) link = true
            if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) dir = true
            // Leaves the core to others. A pause that lasts longer only looks less often, at a link that comes back each swap.
            LockSupport.parkNanos(SWAP_POLL_NANOS)
        }
    }

    /** Runs [script] under [profile] in [cwd], straight through the sandbox; its exit code and output. */
    private fun sandboxed(
        profile: SandboxProfile,
        script: String,
        cwd: Path,
    ): String {
        val wrapped = sandbox.wrap(SandboxCommand(listOf("/bin/sh", "-c", script), cwd, env), profile)
        try {
            val builder =
                ProcessBuilder(wrapped.argv)
                    .directory(cwd.toFile())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            builder.environment().clear()
            builder.environment().putAll(wrapped.environment)
            val process = builder.start()
            val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("`$script` did not end within 60 seconds")
            }
            return "exit ${process.exitValue()}: ${output.get(10, TimeUnit.SECONDS).take(MAX_SHOWN)}"
        } finally {
            wrapped.release()
        }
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
         * The check failed and Seatbelt denied it, for each of [expected], at least one operation it accepts. The denials
         * are best effort (m5-38): a check that failed without an expected denial runs again, at most [DENIAL_RETRIES]
         * more times.
         */
        fun assertDenied(
            what: String,
            vararg expected: (SandboxDenial) -> Boolean,
        ) {
            var run = this
            repeat(DENIAL_RETRIES) {
                val rerun = run.again
                if (run.result.passed || run.deniedAll(*expected) || rerun == null) return@repeat
                println("check: an expected denial is missing, the check runs again\n  ${run.describe()}")
                run = rerun()
            }
            assertTrue(run.result.couldNotRun == null, "$what could not run: ${run.describe()}")
            assertFalse(run.result.passed, "$what passed: ${run.describe()}")
            assertTrue(run.deniedAll(*expected), "$what failed without an expected denial: ${run.describe()}")
        }

        private fun deniedAll(vararg expected: (SandboxDenial) -> Boolean) = expected.all { denials.any(it) }

        fun assertPassed() = assertTrue(result.passed, describe())
    }

    /** Runs [script] as a command check of the kind [process] in [cwd], through the core check runner. */
    private fun check(
        script: String,
        process: CheckProcess = CheckProcess.CHECK,
        cwd: Path = workspace,
        path: String = env.getValue("PATH"),
    ): Run {
        val holdoutEnv = if (process == CheckProcess.HOLDOUT) mapOf(Holdouts.ENV to Holdouts.dir(loopHome).toString()) else emptyMap()
        val started = System.nanoTime()
        val result =
            runBlocking {
                runner.run(
                    CheckConfig.Command(script, timeoutMs = TIMEOUT_MS),
                    cwd,
                    env + holdoutEnv + ("PATH" to path),
                    process,
                )
            }
        val overheadMs = (System.nanoTime() - started) / 1_000_000 - result.durationMs
        val run = Run(result, overheadMs) { check(script, process, cwd, path) }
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

        /** Restores while the process a check left swaps the folder, and files in it: without the hold git wrote through it. */
        const val FLIP_RESTORES = 20
        const val FLIP_FILES = 30

        /** The longest the process that swaps the folder lives when nothing stops it, far past the slowest check and restores. */
        const val FLIP_LIMIT_SECONDS = 600

        /** How long the test looks for a swap of the folder, which a running process makes many times a second. */
        const val SWAP_SEEN_SECONDS = 60L

        /** The pause between two looks for a swap, shorter than the time the link or the folder stays. */
        const val SWAP_POLL_NANOS = 50_000L

        /** How many more times a check whose expected denial is missing runs again, see `Run.assertDenied`. */
        const val DENIAL_RETRIES = 2
    }
}
