package loop.cli

import loop.core.sandbox.CheckSandbox
import loop.core.verify.CloneRoots
import loop.core.verify.CloneScope
import loop.core.verify.CoreCheckRunner
import loop.core.verify.GitSandboxes
import loop.core.verify.IosUiTestRunner
import loop.core.workflow.WorkflowFile

/**
 * bl-254: the core check runner of `loop run` and `loop replay` under [workflow]. With `workspace.git: clone`, the git
 * of `diff_policy` and `changed_line_coverage` in a clone workspace checks the clone's `.git` layout first and is pinned
 * to the clone, the same rule as `WorkspaceGit`. In `hooks` mode it is today's runner.
 *
 * m5-23: [sandbox] is the sandbox of the checks of [workflow] ([checkSandboxFor]), null with no `sandbox:` block or
 * `kind: none`, where every check runs as before. Loop-302: [gitSandboxes] is the sandbox of the git of `diff_policy`
 * and `changed_line_coverage`, which runs in the git profile under a sandbox kind other than `none`.
 */
internal fun coreCheckRunnerOf(
    workflow: WorkflowFile,
    sandbox: Result<CheckSandbox>? = null,
    gitSandboxes: GitSandboxes = GitSandboxes.NONE,
    iosUiTestRunner: IosUiTestRunner? = null,
): CoreCheckRunner =
    CoreCheckRunner(
        clones = CloneRoots.of(CloneScope.of(workflow)),
        sandbox = sandbox,
        gitSandboxes = gitSandboxes,
        iosUiTestRunner = iosUiTestRunner,
    )
