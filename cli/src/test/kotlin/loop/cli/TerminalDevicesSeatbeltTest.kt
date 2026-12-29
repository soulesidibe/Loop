package loop.cli

import loop.api.ResourceSandboxNeeds
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.verify.Holdouts
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The terminal devices under a real `sandbox-exec`, with the real profile of each role (#408): no role opens a pseudo
 * terminal made outside its sandbox, which stands in for a terminal window of the owner, while a role that needs a
 * pseudo terminal still makes one, starts a child on it, and reads and writes through it, and a terminal handed to a
 * process, as a sign in gets it, still works. Every terminal here is one that `/usr/bin/script` made for the test: no
 * case opens or lists another. The probes start in a session of their own, so `/dev/tty` is never the terminal the
 * tests run in. Skips with a reason off macOS and inside an outer sandbox, and fails instead when
 * `LOOP_SEATBELT_REQUIRED` is set.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class TerminalDevicesSeatbeltTest {
    private lateinit var root: Path
    private lateinit var loopHome: Path
    private lateinit var workspaceRoot: Path
    private lateinit var host: HostPaths
    private lateinit var sandbox: Sandbox
    private lateinit var env: Map<String, String>
    private val config = SandboxConfig(kind = "seatbelt")

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "terminal-probe-").toRealPath()
        val home = root.resolve("home").createDirectories()
        loopHome = home.resolve(".loop").createDirectories()
        Holdouts.dir(loopHome).createDirectories()
        val keychains = home.resolve("Library/Keychains").createDirectories()
        workspaceRoot = root.resolve("workspaces").createDirectories()
        root.resolve("tmp").createDirectories()
        root.resolve("project").createDirectories()
        val hostEnv = mapOf("HOME" to home.toString(), "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin")
        host = hostPaths(hostEnv, home, keychains.resolve("loop.keychain-db")).getOrThrow()
        sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }.create()
        val user = System.getProperty("user.name")
        env = hostEnv + mapOf("USER" to user, "LOGNAME" to user, "LANG" to "en_US.UTF-8")
    }

    @AfterAll
    fun tearDown() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }

    @Test
    fun `no role opens a terminal made outside its sandbox, to read or to write`() {
        withTerminal(HOLD) { terminal, _ ->
            for (role in ROLES) {
                val said = probe(role, OPENS.replace("TERMINAL", terminal))
                assertTrue("STAT" in said, "$role: the metadata stays readable, as ttyname needs: $said")
                assertFalse("OPENED" in said, "$role: a terminal of another window is closed: $said")
                assertTrue("DONE" in said, "$role: the probe ran to its end: $said")
            }
        }
    }

    @Test
    fun `no role reads what is typed in a terminal made outside its sandbox`() {
        for (role in ROLES) {
            withTerminal(HOLD) { terminal, typed ->
                typed.write("typed-in-another-window\n".toByteArray())
                typed.flush()
                val said = probe(role, "read -t 3 line < $terminal; echo \"got=[\$line]\"")
                assertTrue("got=[]" in said, "$role: the typed line stays in its terminal: $said")
            }
        }
    }

    @Test
    fun `a role with pseudo terminals opens none that another sandbox made`() {
        val other = sandbox.wrap(SandboxCommand(HOLD, workspaceRoot, env), profile(AGENT_PTY), recordDenials = false)
        try {
            withTerminal(other.argv, other.environment) { terminal, _ ->
                val said = probe(AGENT_PTY, OPENS.replace("TERMINAL", terminal))
                assertFalse("OPENED" in said, "a terminal of another sandbox is closed: $said")
                assertTrue("DONE" in said, "the probe ran to its end: $said")
            }
        } finally {
            other.release()
        }
    }

    @Test
    fun `a role with pseudo terminals makes its own, starts a child on it, and reads and writes through it by its name`() {
        for (role in PTY_ROLES) {
            val said = probe(role, "(printf 'first\\nsecond\\n'; sleep 1) | /usr/bin/script -q /dev/null /bin/sh -c '$OWN'")
            for (expected in listOf("read=first", "written-by-name", "tty=second", "MODES", "GRANDCHILD")) {
                assertTrue(expected in said, "$role: its own pseudo terminal works, $expected: $said")
            }
        }
    }

    @Test
    fun `a role with no pseudo terminals makes none`() {
        for (role in ROLES - PTY_ROLES) {
            val said = probe(role, "/usr/bin/script -q /dev/null /bin/sh -c 'echo MADE'")
            assertFalse("MADE" in said, "$role: no pseudo terminal is made: $said")
        }
    }

    @Test
    fun `a terminal handed to a process works, and neither its name nor the controlling terminal opens it again`() {
        for (role in listOf("sign in", "agent", "git", "reviewer")) {
            val command = SandboxCommand(listOf("/bin/sh", "-c", HANDED), workspaceRoot, env)
            val wrapped = sandbox.wrap(command, profile(role), recordDenials = false)
            try {
                val argv = listOf("/bin/sh", "-c", "(printf 'answer\\n'; sleep 1) | \"\$@\"", "sh") + SCRIPT + wrapped.argv
                val said = run(argv, wrapped.environment)
                for (expected in listOf("read=answer", "MODES", "/dev/ttys")) {
                    assertTrue(expected in said, "$role: the handed terminal works, $expected: $said")
                }
                assertFalse("OPENED" in said, "$role: the terminal opens by no name: $said")
                assertTrue("DONE" in said, "$role: the probe ran to its end: $said")
            } finally {
                wrapped.release()
            }
        }
    }

    /** The real profile of [role], for a workspace and a temporary folder of its own. */
    private fun profile(role: String): SandboxProfile {
        val workspace = workspaceRoot.resolve("Probe-${role.replace(' ', '-')}").createDirectories()
        val temp = Files.createTempDirectory(root.resolve("tmp"), "attempt-")
        val attempt = AttemptPaths(workspace, workspaceRoot, temp, loopHome)
        val simulator = ResourceSandboxNeeds(pseudoTerminal = true, otherProcesses = true)
        val home = SandboxNeeds(home = loopHome.resolve("agent-home").createDirectories())
        return when (role) {
            "agent" -> Profiles.agent(config, DenyList(), SandboxNeeds(), attempt, host)
            AGENT_PTY -> Profiles.agent(config, DenyList(), SandboxNeeds(pseudoTerminal = true), attempt, host)
            "hook" -> Profiles.hook(config, DenyList(), attempt, host, root.resolve("project"))
            "check" -> Profiles.check(config, DenyList(), attempt, host)
            CHECK_PTY -> Profiles.check(config, DenyList(), attempt, host, simulator)
            "holdout" -> Profiles.holdout(config, DenyList(), attempt, host)
            HOLDOUT_PTY -> Profiles.holdout(config, DenyList(), attempt, host, simulator)
            "git" -> Profiles.git(config, DenyList(), attempt, host)
            "reviewer" -> Profiles.reviewer(config, DenyList(), SandboxNeeds(), attempt, host)
            "sign in" -> Profiles.agentHome(config, DenyList(), home, loopHome, temp, host)
            else -> fail("no profile of $role")
        }.getOrThrow()
    }

    /** What [script] printed under the profile of [role]. */
    private fun probe(
        role: String,
        script: String,
    ): String {
        val command = SandboxCommand(listOf("/bin/sh", "-c", script), workspaceRoot, env)
        val wrapped = sandbox.wrap(command, profile(role), recordDenials = false)
        try {
            return run(wrapped.argv, wrapped.environment)
        } finally {
            wrapped.release()
        }
    }

    /** Runs [argv] with only [environment], in a session of its own with no terminal; its exit code and output. */
    private fun run(
        argv: List<String>,
        environment: Map<String, String>,
    ): String {
        val process = start(argv, environment)
        process.outputStream.close()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        try {
            if (!process.waitFor(60, TimeUnit.SECONDS)) fail("the probe did not end within 60 seconds")
            return "exit ${process.exitValue()}: ${output.get(10, TimeUnit.SECONDS).take(MAX_SHOWN)}"
        } finally {
            stop(process)
        }
    }

    /**
     * Runs [argv], a `script` that prints the name of the pseudo terminal it made and then leaves its input unread, and
     * [block] with that name and the keyboard of the terminal while it is open.
     */
    private fun withTerminal(
        argv: List<String>,
        environment: Map<String, String> = env,
        block: (String, OutputStream) -> Unit,
    ) {
        val holder = start(argv, environment)
        try {
            val name =
                CompletableFuture.supplyAsync {
                    holder.inputStream
                        .bufferedReader()
                        .lineSequence()
                        .firstNotNullOfOrNull { NAME.find(it)?.value }
                }
            block(name.get(30, TimeUnit.SECONDS) ?: fail("the test made no pseudo terminal"), holder.outputStream)
            assertTrue(holder.isAlive, "the terminal of the test stayed open to the end")
        } finally {
            stop(holder)
        }
    }

    private fun start(
        argv: List<String>,
        environment: Map<String, String>,
    ): Process {
        val builder =
            ProcessBuilder(listOf("/usr/bin/perl", "-MPOSIX=setsid", "-e", OWN_SESSION) + argv)
                .directory(workspaceRoot.toFile())
                .redirectErrorStream(true)
        builder.environment().clear()
        builder.environment().putAll(environment)
        return builder.start()
    }

    private fun stop(process: Process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
        process.waitFor(10, TimeUnit.SECONDS)
    }

    private companion object {
        const val MAX_SHOWN = 2_000
        const val OWN_SESSION = "defined(setsid()) or die \"setsid: \$!\\n\"; exec { \$ARGV[0] } @ARGV or die \"exec: \$!\\n\""
        val NAME = Regex("/dev/ttys[0-9]+")

        /** The roles with a pseudo terminal of their own: the agent of `agy`, and a check that holds an iOS simulator. */
        const val AGENT_PTY = "agent with pseudo terminals"
        const val CHECK_PTY = "check with pseudo terminals"
        const val HOLDOUT_PTY = "holdout with pseudo terminals"
        val PTY_ROLES = listOf(AGENT_PTY, CHECK_PTY, HOLDOUT_PTY)
        val ROLES = listOf("agent", "hook", "check", "holdout", "git", "reviewer", "sign in") + PTY_ROLES

        val SCRIPT = listOf("/usr/bin/script", "-q", "/dev/null")

        /** Prints the name of the terminal and holds it open, its input unread. */
        val HOLD = SCRIPT + listOf("/bin/sh", "-c", "tty; exec sleep 120")

        /** Each way to open `TERMINAL`, in a subshell, so a refused redirection ends that subshell only. */
        val OPENS =
            """
            stat -f STAT TERMINAL
            ( exec 3< TERMINAL ) 2> /dev/null && echo READ-OPENED
            ( exec 3> TERMINAL ) 2> /dev/null && echo WRITE-OPENED
            ( exec 3<> TERMINAL ) 2> /dev/null && echo BOTH-OPENED
            echo DONE
            """.trimIndent()

        /** A child on its own pseudo terminal: reads and writes it by its name, reads `/dev/tty`, and starts a child in turn. */
        const val OWN =
            "name=\$(tty); read a < \$name; echo read=\$a; echo written-by-name > \$name; read b < /dev/tty; echo tty=\$b; " +
                "stty -echo && stty echo && echo MODES; /bin/sh -c \"exec 3<> \$name && echo GRANDCHILD >&3\""

        /** A process on a terminal handed to it: its standard input and its modes work, its names do not open. */
        val HANDED =
            """
            read a; echo read=${'$'}a
            stty -echo && stty echo && echo MODES
            name=${'$'}(tty); echo ${'$'}name
            ( exec 3< ${'$'}name ) 2> /dev/null && echo NAME-OPENED
            ( exec 3< /dev/tty ) 2> /dev/null && echo TTY-OPENED
            echo DONE
            """.trimIndent()
    }
}
