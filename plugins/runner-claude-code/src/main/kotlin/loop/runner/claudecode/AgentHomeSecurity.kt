package loop.runner.claudecode

import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxProfile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Runs `/usr/bin/security` for Claude Code's agent [home] (m5-19): `HOME` set to the agent home, of the host's names only
 * `USER`, `LOGNAME` and a system `PATH`, in the agent home, and wrapped by [sandbox] under [profile] when both are given.
 * The setup of the keychain runs it inside a profile that writes only the agent home, so a mistake never changes the
 * owner's search list or default keychain. A run past [TIMEOUT_SECONDS] is killed and fails.
 */
class AgentHomeSecurity(
    private val home: ClaudeAgentHome,
    private val hostEnv: Map<String, String> = System.getenv(),
    private val sandbox: Sandbox? = null,
    private val profile: SandboxProfile? = null,
) : ClaudeAgentHome.SecurityCommand {
    override fun run(args: List<String>): ClaudeAgentHome.Outcome {
        val env =
            mapOf(ClaudeAgentHome.HOME to home.root.toString(), "PATH" to SYSTEM_PATH) +
                listOf("USER", "LOGNAME").mapNotNull { name -> hostEnv[name]?.let { name to it } }
        val command = SandboxCommand(listOf(SECURITY) + args, home.root, env)
        val wrapped = if (sandbox != null && profile != null) sandbox.wrap(command, profile) else null
        try {
            val builder = ProcessBuilder(wrapped?.argv ?: command.argv).directory(home.root.toFile()).redirectErrorStream(true)
            builder.environment().clear()
            builder.environment().putAll(wrapped?.environment ?: command.environment)
            val process = builder.redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
            val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IllegalStateException("security ${args.first()} did not end within $TIMEOUT_SECONDS seconds")
            }
            return ClaudeAgentHome.Outcome(process.exitValue(), output.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        } finally {
            wrapped?.release()
        }
    }

    companion object {
        /**
         * The `security` of [home] that unlocks its keychain and looks its login item up, wrapped by the sandbox of
         * [runnerSandbox] inside the agent home's profile ([ClaudeAgentHome.keychainNeeds]): an agent can write the
         * keychain folder, so `security` must never read that file with more reach than an agent. Throws when the profile
         * cannot be built.
         */
        fun sandboxed(
            home: ClaudeAgentHome,
            hostEnv: Map<String, String>,
            runnerSandbox: RunnerSandbox,
        ): AgentHomeSecurity = AgentHomeSecurity(home, hostEnv, runnerSandbox.sandbox, runnerSandbox.agentHome(home.keychainNeeds()))

        private const val SECURITY = "/usr/bin/security"
        private const val SYSTEM_PATH = "/usr/bin:/bin:/usr/sbin:/sbin"
        private const val TIMEOUT_SECONDS = 30L
    }
}
