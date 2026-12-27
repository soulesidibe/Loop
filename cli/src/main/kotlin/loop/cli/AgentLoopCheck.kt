package loop.cli

import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.SandboxCommand
import loop.core.workflow.WorkflowFile
import loop.runner.process.agentEnvironment
import loop.runner.process.resolveAddedEnv
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively

/**
 * Whether an agent of a workflow can start Loop's own launcher in its sandbox, which `loop tool mcp` and every `loop tool`
 * command need: `loop doctor` runs `loop --version` in the profile and with the environment `loop run` gives an agent, in
 * an empty workspace of its own, removed after. It starts no agent and reads no login.
 */
internal class AgentLoopCheck(
    private val host: Host,
    private val sandboxOf: (WorkflowFile) -> Result<RunnerSandbox?>,
    private val timeoutSeconds: Long = TIMEOUT_SECONDS,
) {
    /** What the launcher printed, [started] true when it exited 0. */
    class Found(
        val launcher: Path,
        val started: Boolean,
        val said: String,
    )

    /** Null when there is nothing to check: no sandbox, one that cannot be built, said on the runner's lines, or no launcher. */
    @OptIn(ExperimentalPathApi::class)
    fun run(
        workflow: WorkflowFile,
        agentHostEnv: Map<String, String>,
    ): Found? {
        val launcher = host.launcher().getOrNull() ?: return null
        val folder = Files.createTempDirectory("loop-doctor-").toRealPath()
        try {
            val sandbox = sandboxOf(probed(workflow, folder.resolve(WORKSPACES))).getOrNull() ?: return null
            return runCatching { start(workflow, sandbox, launcher, folder, agentHostEnv) }
                .getOrElse { Found(launcher, started = false, said = it.sentence()) }
        } finally {
            // By the path, which never follows a link.
            runCatching { folder.deleteRecursively() }
        }
    }

    /**
     * [workflow] with its workspaces in [root], and only the folders of `sandbox.writable` that exist, since building an
     * agent's profile makes the missing ones and the doctor changes nothing.
     */
    private fun probed(
        workflow: WorkflowFile,
        root: Path,
    ): WorkflowFile {
        val sandbox = workflow.config.sandbox?.let { block -> block.copy(writable = block.writable.filter { Files.exists(it) }) }
        return workflow.copy(workspaceRoot = root, config = workflow.config.copy(sandbox = sandbox))
    }

    private fun start(
        workflow: WorkflowFile,
        sandbox: RunnerSandbox,
        launcher: Path,
        folder: Path,
        agentHostEnv: Map<String, String>,
    ): Found {
        val workspace = folder.resolve(WORKSPACES).resolve(PROBE).createDirectories()
        val temp = folder.resolve("tmp").createDirectories()
        val loops = mapOf("PATH" to agentHostEnv["PATH"].orEmpty(), LOOP_JAVA_HOME to host.javaHome.toString())
        val added = resolveAddedEnv(workflow.config.agent.env, workspace)
        val env = agentEnvironment(loops, agentEnvAllowedNames(workflow), agentHostEnv, added)
        val ctx =
            AttemptContext(
                runId = RunId(PROBE),
                projectId = ProjectId(PROBE),
                issue = Issue(PROBE, PROBE, PROBE, "", null, emptyList(), emptyList(), null, null),
                attemptId = AttemptId(PROBE),
                workspace = workspace,
                env = loops,
            )
        val profile = sandbox.agent(ctx, RunnerProcess(temp))
        val command = SandboxCommand(listOf(launcher.toString(), "--version"), workspace, sandbox.environment(ctx, env, temp))
        val wrapped = sandbox.sandbox.wrap(command, profile, recordDenials = false)
        try {
            val process =
                ProcessBuilder(wrapped.argv)
                    .directory(workspace.toFile())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                    .apply {
                        environment().clear()
                        environment().putAll(wrapped.environment)
                    }.start()
            return ended(process, launcher)
        } finally {
            wrapped.release()
        }
    }

    /** What [process] printed first, read on a thread of its own, so a child that holds its output open is cut at the limit. */
    private fun ended(
        process: Process,
        launcher: Path,
    ): Found {
        val output = CompletableFuture<String>()
        thread(isDaemon = true, name = "loop-doctor-agent-loop") {
            output.complete(runCatching { process.inputStream.bufferedReader().readText() }.getOrDefault(""))
        }
        return try {
            val said = output.get(timeoutSeconds, TimeUnit.SECONDS)
            val exited = process.waitFor(EXIT_SECONDS, TimeUnit.SECONDS)
            val line = said.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            val code = if (exited) "exit ${process.exitValue()}" else "still running"
            Found(launcher, started = exited && process.exitValue() == 0, said = line?.take(MAX_SAID) ?: code)
        } catch (e: TimeoutException) {
            Found(launcher, started = false, said = "no answer within $timeoutSeconds seconds")
        } finally {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
    }

    private companion object {
        const val LOOP_JAVA_HOME = "LOOP_JAVA_HOME"
        const val WORKSPACES = "workspaces"
        const val PROBE = "doctor"
        const val TIMEOUT_SECONDS = 30L
        const val EXIT_SECONDS = 5L
        const val MAX_SAID = 300
    }
}
