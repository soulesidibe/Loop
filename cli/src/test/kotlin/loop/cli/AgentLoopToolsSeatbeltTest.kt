package loop.cli

import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerProcess
import loop.api.SandboxCommand
import loop.core.workflow.WorkflowFile
import loop.runner.claudecode.PreflightResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * An agent starts Loop's own launcher, which `loop tool mcp` and `loop tool move` run through, under a real
 * `sandbox-exec`, when the install or its Java sits in the home folder, which the agent's profile closes: a build
 * installed from source in `LOOP_HOME` with a Java in `~/Library/Java`, and a build elsewhere in the home. The installed
 * build and a JDK are copied into a temporary `HOME`, as APFS clones, and the profile is built the way `loop run` does.
 * The Seatbelt CI job skips `installDist`: a stand in of the same layout, with this test's classpath, runs there.
 * Neither folder is writable, and the rest of the home stays closed. No keychain is made, read or listed.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class AgentLoopToolsSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var workspace: Path
    private lateinit var java: Path

    /** Where `installLoop` puts a build. */
    private lateinit var loopHomeInstall: Path

    /** A build in the home folder and outside `LOOP_HOME`. */
    private lateinit var homeInstall: Path

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "agent-tools-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        workspace = root.resolve("project/workspaces/Probe-1").createDirectories()
        java = home.resolve("Library/Java/JavaVirtualMachines/probe/Contents/Home")
        loopHomeInstall = home.resolve(".loop/install")
        homeInstall = home.resolve("tools/loop-build")
        clone(Path.of(System.getProperty("java.home")).toRealPath(), java)
        val launcher = Path.of(System.getProperty("loop.launcher"))
        val build = if (launcher.exists()) launcher.toRealPath().parent.parent else standIn(root.resolve("stand-in"))
        clone(build, loopHomeInstall)
        clone(build, homeInstall)
        home.resolve("tools/private.txt").writeText("private\n")
        home.resolve("Library/Java/private.txt").writeText("private\n")
        root.resolve("project/WORKFLOW.md").writeText(
            """
            |---
            |tracker:
            |  kind: files
            |workspace:
            |  root: ./workspaces
            |  git: clone
            |runner:
            |  kind: command
            |runners:
            |  command:
            |    command: ./agent.sh
            |sandbox:
            |  kind: seatbelt
            |---
            |Work on {{ issue.identifier }}
            """.trimMargin(),
        )
    }

    @AfterAll
    fun tearDown() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }

    @Test
    fun `an agent starts a loop installed from source in LOOP_HOME, on a Java of the home folder`() {
        // The machine that runs the test may have another Java outside the home, so the JVM says which one it is.
        val run = agent(loopHomeInstall, "LOOP_OPTS=-XshowSettings:properties loop --version")

        assertEquals(0, run.code, run.output)
        assertTrue(run.output.lines().any { it.startsWith("loop ") }, run.output)
        assertTrue(run.output.lines().any { it.trim() == "java.home = $java" }, run.output)
    }

    @Test
    fun `an agent starts a loop installed in the home folder outside LOOP_HOME`() {
        val run = agent(homeInstall, "loop --version")

        assertEquals(0, run.code, run.output)
        assertTrue(run.output.trim().startsWith("loop "), run.output)
    }

    @Test
    fun `an agent writes neither the install nor the Java, and reads nothing beside them`() {
        for (folder in listOf(homeInstall.resolve("lib"), loopHomeInstall.resolve("lib"), java.resolve("bin"))) {
            val install = if (folder.startsWith(loopHomeInstall)) loopHomeInstall else homeInstall
            val planted = folder.resolve("planted.txt")
            val run = agent(install, "ls '$folder' > /dev/null && echo read; echo x > '$planted'")

            assertTrue(run.output.startsWith("read"), "$folder: ${run.output}")
            assertNotEquals(0, run.code, "$folder: ${run.output}")
            assertFalse(planted.exists(), "the agent wrote $planted")
        }
        for (file in listOf(home.resolve("tools/private.txt"), home.resolve("Library/Java/private.txt"))) {
            val run = agent(homeInstall, "cat '$file'")

            assertTrue("Operation not permitted" in run.output, run.output)
        }
    }

    @Test
    fun `an agent never writes the install in LOOP_HOME or the Java, when sandbox writable covers them`() {
        val open = host(loopHomeInstall).workflowLoader().load(root.resolve("project/WORKFLOW.md")).getOrThrow()
        val covering = listOf(home.resolve(".loop"), home.resolve("Library/Java"))
        val sandbox = checkNotNull(open.config.sandbox).copy(writable = covering)
        val workflow = open.copy(config = open.config.copy(sandbox = sandbox))

        for (folder in listOf(loopHomeInstall.resolve("lib"), java.resolve("bin"))) {
            val planted = folder.resolve("covered.txt")
            val run = agent(loopHomeInstall, "ls '$folder' > /dev/null && echo read; echo x > '$planted'", workflow)

            assertTrue(run.output.startsWith("read"), "$folder: ${run.output}")
            assertFalse(planted.exists(), "the agent wrote $planted")
        }
    }

    @Test
    fun `loop doctor starts loop as an agent does, and fails when the sandbox closes its install`() {
        val file = root.resolve("project/WORKFLOW.md")
        val open = host(homeInstall).workflowLoader().load(file).getOrThrow()
        val sandbox = checkNotNull(open.config.sandbox)
        val missing = home.resolve("not-made")
        val shut = open.copy(config = open.config.copy(sandbox = sandbox.copy(denyRead = listOf(homeInstall), writable = listOf(missing))))

        val (started, refused) =
            listOf(open, shut).map { workflow ->
                val host = host(homeInstall)
                val env = host.rawEnv + ("PATH" to "${homeInstall.resolve("bin")}:/usr/bin:/bin")
                checkNotNull(AgentLoopCheck(host, { runnerSandboxFor(it, host) }).run(workflow, env))
            }

        assertTrue(started.started, started.said)
        assertTrue(started.said.startsWith("loop "), started.said)
        assertFalse(refused.started, refused.said)
        assertTrue("Operation not permitted" in refused.said, refused.said)
        assertFalse(missing.exists(), "the doctor made a folder of sandbox.writable")
    }

    private data class Run(
        val code: Int,
        val output: String,
    )

    /** Runs [script] as an agent of a `loop run` started from [install] on [java], with the environment Loop gives it. */
    private fun agent(
        install: Path,
        script: String,
        workflow: WorkflowFile = host(install).workflowLoader().load(root.resolve("project/WORKFLOW.md")).getOrThrow(),
    ): Run {
        val launcher = install.resolve("bin/loop")
        val host = host(install)
        val env = host.rawEnv
        val sandbox = checkNotNull(runnerSandboxFor(workflow, host).getOrThrow())
        // No host JAVA_HOME: an agent gets only the basic names. What an attempt adds is the launcher's folder and the Java.
        val attempt = env + mapOf("PATH" to "${launcher.parent}:${env["PATH"]}", "LOOP_JAVA_HOME" to host.javaHome.toString())
        val ctx =
            AttemptContext(
                runId = RunId("run-1"),
                projectId = ProjectId("probe"),
                issue = Issue("Probe-1", "Probe-1", "Probe", "todo", null, emptyList(), emptyList(), null, null),
                attemptId = AttemptId("attempt-1"),
                workspace = workspace,
                env = attempt,
            )
        val temp = Files.createTempDirectory("loop-agy-tools-").toRealPath()
        try {
            val profile = sandbox.agent(ctx, RunnerProcess(temp))
            val command = SandboxCommand(listOf("/bin/sh", "-c", script), workspace, sandbox.environment(ctx, attempt, temp))
            val wrapped = sandbox.sandbox.wrap(command, profile, recordDenials = false)
            try {
                return start(wrapped.argv, wrapped.environment)
            } finally {
                wrapped.release()
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    private fun host(install: Path): Host {
        val user = System.getProperty("user.name")
        return Host(
            env =
                mapOf(
                    "HOME" to home.toString(),
                    "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin",
                    "LOOP_HOME" to home.resolve(".loop").toString(),
                    "USER" to user,
                    "LOGNAME" to user,
                    "LANG" to "en_US.UTF-8",
                ),
            launcherProperty = install.resolve("bin/loop").toString(),
            userHome = home.toString(),
            runnerPreflight = { PreflightResult() },
            javaHome = java,
        )
    }

    private fun start(
        argv: List<String>,
        env: Map<String, String>,
    ): Run {
        val process =
            ProcessBuilder(argv)
                .directory(workspace.toFile())
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .apply {
                    environment().clear()
                    environment().putAll(env)
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "$argv did not end" }
        return Run(process.exitValue(), output)
    }

    /**
     * An install at [folder] with the layout of a real one: the jars and classes of this test's classpath in `lib`, and a
     * launcher that starts them on `LOOP_JAVA_HOME`, as the start script does in an agent's environment.
     */
    private fun standIn(folder: Path): Path {
        val lib = folder.resolve("lib").createDirectories()
        val entries =
            System
                .getProperty("java.class.path")
                .split(File.pathSeparator)
                .map { Path.of(it) }
                .filter { it.exists() }
        val copies = entries.mapIndexed { index, entry -> lib.resolve("$index-${entry.name}").also { clone(entry, it) }.name }
        lib.resolve("cli.jar").writeText("")
        val launcher = folder.resolve("bin").createDirectories().resolve("loop")
        launcher.writeText(
            """
            |#!/bin/sh
            |lib="${'$'}(cd "${'$'}(dirname "${'$'}0")/../lib" && pwd -P)"
            |exec "${'$'}LOOP_JAVA_HOME/bin/java" ${'$'}LOOP_OPTS -cp "${copies.joinToString(
                ":",
            ) { "${'$'}lib/$it" }}" loop.cli.MainKt "${'$'}@"
            |
            """.trimMargin(),
        )
        launcher.toFile().setExecutable(true)
        return folder
    }

    /** Copies the file or folder [from] to [to], as APFS clones where the volume allows. */
    private fun clone(
        from: Path,
        to: Path,
    ) {
        to.parent.createDirectories()
        val copy = ProcessBuilder("/bin/cp", "-Rc", from.toString(), to.toString()).redirectErrorStream(true).start()
        val output = copy.inputStream.bufferedReader().readText()
        check(copy.waitFor() == 0) { "cannot copy $from: $output" }
    }
}
