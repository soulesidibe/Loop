package loop.cli

import kotlinx.coroutines.runBlocking
import loop.core.machine.MachineConfig
import loop.core.template.TemplateEngine
import loop.core.verify.Holdouts
import loop.core.workflow.Preflight
import loop.core.workflow.PreflightResult
import loop.core.workflow.SandboxPreflight
import loop.core.workflow.WorkflowFile
import loop.core.workflow.WorkflowLoader
import loop.core.workspace.WorkspaceClones
import java.nio.file.Path

/**
 * The startup checks `loop run` makes before it dispatches (plan D5), the one copy `loop run` and `loop doctor` (r1-06)
 * both call, so the two never disagree: the preflight with the host's tracker, token, holdout, delivery, exporter and
 * project checks, then the machine config. [load] is the load [Host.openProject] takes. Once it ran, [preflight] is the
 * preflight the orchestrator reruns every tick, and [warnings] what it warned about.
 */
internal class StartupChecks(
    private val host: Host,
    private val templates: TemplateEngine,
) {
    lateinit var preflight: Preflight
        private set

    /** bl-221: what the startup preflight warned about, printed once the redactor knows the workflow's secrets. */
    var warnings: List<String> = emptyList()
        private set

    fun load(
        loader: WorkflowLoader,
        path: Path,
    ): Result<WorkflowFile> {
        // m2-14: the holdout folder must stay out of every workspace and the repository, checked on every tick too.
        val holdoutDir = Holdouts.dir(host.loopHome)
        // m3-05: a failed discovery fails the load first, with its reason, so the classpath's plugins are only a stand in.
        val trackers = host.trackerPlugins.getOrElse { TrackerPlugins.classpath }
        preflight =
            Preflight(
                loader,
                path,
                templates,
                promptModel = ::promptModel,
                sandbox = sandboxPreflight(holdoutDir),
            ) {
                // m5-14: the token check reads the tokens as resolved, before the remote check runs git.
                // m5-17: and, in clone mode, a project folder that is no usable repository.
                trackerProblem(it, trackers) ?: tokenProblem(it, host.rawEnv) ?: approversProblem(it)
                    ?: Holdouts.problem(it, holdoutDir)
                    ?: deliveryProblem(it, host.rawEnv) ?: exporterProblem(it, host)
                    ?: WorkspaceClones.projectProblem(it, host.rawEnv)
            }
        val checked = runBlocking { preflight.check() }
        if (checked is PreflightResult.Ok) warnings = checked.warnings
        return when (checked) {
            // m3-16: a malformed machine config fails the startup preflight too, naming the key.
            is PreflightResult.Ok ->
                MachineConfig.read(host.loopHome).fold(
                    onSuccess = { Result.success(checked.workflow) },
                    onFailure = { Result.failure(StartupFailure(it.message ?: "the machine config cannot be read")) },
                )
            is PreflightResult.Failed -> Result.failure(StartupFailure(checked.message))
        }
    }

    /**
     * m5-20: the sandbox refusals of the preflight, with this machine's platform and the `sandbox` capability of the
     * workflow's runner, which only the cli knows: it builds the runner as an attempt would, only under a sandbox kind.
     * Unknown, so never refused here, when the runner plugins could not be found or the runner cannot be built: the
     * startup then fails on that, naming it, rather than on a preflight error that hides it.
     */
    private fun sandboxPreflight(holdoutDir: Path): SandboxPreflight =
        SandboxPreflight(osName = host.osName) { wf ->
            host.runnerPlugins.getOrNull()?.let { plugins ->
                runCatching {
                    runnerFor(wf, plugins, hostEnv = host.rawEnv, allowedEnvNames = agentEnvAllowedNames(wf), holdoutDir = holdoutDir)
                        .capabilities
                        .sandbox
                }.getOrNull()
            }
        }

    /**
     * m3-13: the model of the runner [workflow] would build, whose window the preflight's prompt limit is a fraction of;
     * null when the plugins were not found or the runner cannot be built, so the smallest window applies.
     */
    private fun promptModel(workflow: WorkflowFile): String? {
        val plugins = host.runnerPlugins.getOrNull() ?: return null
        return runCatching { runnerFor(workflow, plugins, hostEnv = emptyMap(), allowedEnvNames = emptySet()).model }.getOrNull()
    }
}

/**
 * m4-42: the preflight problem of [workflow]'s `exporters:` sections, null when it has none or they are valid. A
 * failed discovery of the exporter plugins of [host] matters only to a workflow that turns one on.
 */
internal fun exporterProblem(
    workflow: WorkflowFile,
    host: Host,
): String? {
    if (workflow.exporters.isEmpty()) return null
    return host.exporterPlugins.fold({ it.problem(workflow.exporters, host.rawEnv) }, { it.sentence() })
}
