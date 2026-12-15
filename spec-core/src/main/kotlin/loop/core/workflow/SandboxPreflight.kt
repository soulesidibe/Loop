package loop.core.workflow

import loop.core.sandbox.SandboxConfig

/**
 * m5-20, story 155: the preflight's sandbox refusals, so a worker never runs unsandboxed in silence. A workflow with no
 * `sandbox:` block is refused (spec open question 9, decided 2026-11-28): `kind: none` is the explicit way out, and
 * `loop status` shows it with a warning. Under a sandbox it refuses what the sandbox cannot hold: `seatbelt` off macOS,
 * `workspace.git: hooks` for a git kind, whose workspaces keep their git folder in the project, and a runner whose
 * `sandbox` capability is false, named (decided 2026-11-30): `command` always, the others until their slices.
 *
 * Not built: the refusal of `seatbelt` while gh's own token or a github.com credential is in the login keychain. The
 * spec builds it only if the m5-38 probe finds that the Security framework reaches an item of a keychain file the
 * profile denies, and it found that it does not (`AgentProfileSeatbeltTest`), so the docs give that step as advice.
 */
class SandboxPreflight(
    /** The `os.name` of the machine `loop run` runs on; tests inject it. */
    private val osName: String = System.getProperty("os.name").orEmpty(),
    /**
     * Whether the workflow's runner can run in the sandbox (`RunnerCapabilities.sandbox`), null when the caller cannot
     * tell: the capabilities are known only to the host, which builds the runner.
     */
    private val runnerSandbox: (WorkflowFile) -> Boolean? = { null },
) {
    /** Why preflight refuses [workflow]'s sandbox settings, one sentence without a final period, or null when it does not. */
    fun refusal(workflow: WorkflowFile): String? {
        val sandbox =
            workflow.config.sandbox
                ?: return "WORKFLOW.md has no sandbox: block, add sandbox: { kind: $SEATBELT } to run the workers in the " +
                    "sandbox, or sandbox: { kind: ${SandboxConfig.NONE} } to run them unsandboxed"
        if (sandbox.none) {
            // op-01: an agent that holds the operator's credentials could post a comment as them.
            if (workflow.config.channel.comments) {
                return "channel.comments is on and sandbox.kind is ${SandboxConfig.NONE}: an agent outside a sandbox holds the " +
                    "operator's credentials and could post a comment as them, so the comment channel needs sandbox: { kind: $SEATBELT }"
            }
            return null
        }
        val kind = "sandbox.kind is ${sandbox.kind}"
        if (sandbox.kind == SEATBELT && !onMacOs(osName)) {
            return "$kind, which runs only on macOS, and this system is $osName; " +
                "sandbox: { kind: ${SandboxConfig.NONE} } runs the workers unsandboxed here"
        }
        if (workflow.workspaceGit == WorkspaceGitMode.Hooks && hasGitKind(workflow)) {
            return "$kind, and workspace.git is ${WorkspaceGitMode.Hooks.wire}, whose workspaces keep their git folder in " +
                "the project; a sandbox needs workspace.git: ${WorkspaceGitMode.Clone.wire}"
        }
        if (runnerSandbox(workflow) == false) {
            return "$kind, and the ${workflow.runner.kind} runner cannot run in the sandbox; " +
                "use a runner that can, or sandbox: { kind: ${SandboxConfig.NONE} }"
        }
        return null
    }

    /** True when a kind works in a git work tree: every kind but a `workspace: plain` one, and Symphony mode's one. */
    private fun hasGitKind(workflow: WorkflowFile): Boolean =
        workflow.config.kinds
            ?.named
            ?.values
            ?.any { it.workspace == KindWorkspace.Git } ?: true

    companion object {
        /** The kind of the macOS Seatbelt provider (m5-38). */
        const val SEATBELT = "seatbelt"

        /** True when [osName], an `os.name`, is macOS. */
        fun onMacOs(osName: String): Boolean = osName.startsWith("Mac")
    }
}
