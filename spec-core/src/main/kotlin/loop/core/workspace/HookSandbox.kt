package loop.core.workspace

import loop.api.Sandbox
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.workflow.WorkflowFile
import java.nio.file.Path

/**
 * The sandbox of a workflow's workspace hooks (m5-24, story 153): the [sandbox] its `sandbox.kind` selects, and what
 * builds the hook profile of each run ([Profiles.hook]) from the workflow's `sandbox:` block [config], its [deny] list,
 * the [project] (the folder of `WORKFLOW.md`), its [workspaceRoot], [loopHome] and the [host] paths, read once when first
 * needed. Each hook run gets a temporary folder of its own in [tempRoot], a Loop entry (`loop-hook-*`) every other
 * profile denies, given as `TMPDIR`. [ShellHookRunner] wraps only the hooks of [HOOKS] with it.
 */
class HookSandbox(
    val sandbox: Sandbox,
    private val config: SandboxConfig,
    private val deny: DenyList,
    private val project: Path,
    private val workspaceRoot: Path,
    private val loopHome: Path,
    private val host: () -> Result<HostPaths>,
    val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
) {
    /** The hook profile of a hook run in [workspace] with the temporary folder [temp], or why it cannot be built. */
    fun profile(
        workspace: Path,
        temp: Path,
    ): Result<SandboxProfile> =
        host().mapCatching { paths ->
            Profiles.hook(config, deny, AttemptPaths(workspace, workspaceRoot, temp, loopHome), paths, project).getOrThrow()
        }

    /** The environment of a hook run in [workspace], [env] with `TMPDIR` [temp] and the rest of [Profiles.environment]. */
    fun environment(
        env: Map<String, String>,
        workspace: Path,
        temp: Path,
    ): Map<String, String> = Profiles.environment(config, env, workspace, temp)

    companion object {
        /** The prefix of a hook run's temporary folder. */
        const val TEMP_PREFIX = "loop-hook-"

        /**
         * The hooks that run in the hook profile, the four workspace hooks of spec 9.4. The notice hooks,
         * `on_human_needed` (which runs `terminal-notifier`), `on_token_threshold` and `on_budget_warning`, stay host side.
         */
        val HOOKS: Set<HookName> = setOf(HookName.AFTER_CREATE, HookName.BEFORE_RUN, HookName.AFTER_RUN, HookName.BEFORE_REMOVE)

        /**
         * The hook sandbox of [workflow], null without a `sandbox:` block or with `kind: none`, so nothing changes then.
         * [provider] finds the provider of a kind, which preflight checked; a kind none serves fails with an
         * [IllegalStateException] naming it.
         */
        fun of(
            workflow: WorkflowFile,
            provider: (String) -> SandboxProvider?,
            loopHome: Path,
            host: () -> Result<HostPaths>,
        ): HookSandbox? {
            val config = workflow.config.sandbox?.takeIf { !it.none } ?: return null
            val sandbox =
                provider(config.kind)?.create()
                    ?: throw IllegalStateException("no sandbox plugin serves the sandbox kind ${config.kind} of the workspace hooks")
            return HookSandbox(
                sandbox = sandbox,
                config = config,
                deny = workflow.config.deny,
                project = workflow.path.toAbsolutePath().parent,
                workspaceRoot = workflow.workspaceRoot,
                loopHome = loopHome,
                host = host,
            )
        }
    }
}
