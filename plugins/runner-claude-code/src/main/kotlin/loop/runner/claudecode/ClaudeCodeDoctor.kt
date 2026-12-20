package loop.runner.claudecode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import loop.api.RunnerDoctorCheck
import loop.api.RunnerDoctorCheck.Status
import loop.api.RunnerSandbox
import loop.runner.process.AgentHome
import loop.runner.process.RunnerDoctor
import loop.runner.process.SecurityCommand
import java.nio.file.Path

/**
 * The `loop doctor` checks of the claude-code runner (r1-10), read only, no model request:
 *
 * - the CLI, `runners.claude-code.command` on the `PATH` of the agent [env];
 * - its version, `<claude> --version` against the pinned major, the check of [ClaudeCodePreflight] at startup, a failure
 *   also when no version can be read;
 * - its sign in: under a [sandbox], the login item of Claude Code's agent home keychain, the check `loop run` refuses to
 *   start on, never through `claude auth status`, which would load the agent home's config; with no sandbox,
 *   `claude auth status`, which reads the user's own login and makes no model request. Of its JSON only `loggedIn` is
 *   read, never the account it names.
 *
 * Both probes run with the agent [env] and [ClaudeCodeSettings.LOOP_ENV], as every Claude Code process of Loop does.
 */
class ClaudeCodeDoctor(
    private val settings: ClaudeCodeSettings,
    env: Map<String, String>,
    private val sandbox: RunnerSandbox?,
    private val hostEnv: Map<String, String>,
    private val probe: (List<String>, Map<String, String>) -> RunnerDoctor.Probe? = RunnerDoctor::probe,
    private val versionProbe: (List<String>, Map<String, String>) -> VersionProbe = ClaudeCodePreflight::runVersion,
    private val security: ((AgentHome) -> SecurityCommand)? = null,
    /** The owner's git name and email, as the agent's git config gets them (Loop-534). */
    private val ownerGit: () -> AgentGitConfig = { AgentGitConfig.owner(hostEnv) },
) {
    /** The agent [env] with [ClaudeCodeSettings.LOOP_ENV] over it, as every Claude Code process of Loop gets it. */
    private val env: Map<String, String> = env + ClaudeCodeSettings.LOOP_ENV

    fun checks(): List<RunnerDoctorCheck> {
        val (cli, path) = RunnerDoctor.cli(settings.command, env, INSTALL)
        val git = listOfNotNull(gitIdentity())
        path ?: return listOf(cli) + git
        return listOf(cli, version(path.toString()), signIn(path.toString())) + git
    }

    /**
     * Loop-534: under a [sandbox], the agent's git config holds only the owner's `user.name` and `user.email`, so a
     * missing one is a warning, since agent commits need both. Null when the agent's git reads a config of the workflow's
     * choice: no sandbox, `GIT_CONFIG_GLOBAL` in the agent env, or `~/.gitconfig` in `sandbox.read_home`.
     */
    private fun gitIdentity(): RunnerDoctorCheck? {
        val sandbox = sandbox ?: return null
        if (env.containsKey(ClaudeSandbox.GIT_CONFIG_GLOBAL)) return null
        val owner = hostEnv[HOME]?.let { Path.of(it).resolve(GIT_CONFIG) }
        if (owner != null && sandbox.readsHome(owner)) return null
        val missing = ownerGit().missing
        if (missing.isEmpty()) {
            return RunnerDoctorCheck(
                Status.OK,
                GIT_IDENTITY,
                "the agent's git config gets user.name and user.email from your global git config",
            )
        }
        val keys = missing.joinToString(" and ")
        return RunnerDoctorCheck(
            Status.WARN,
            GIT_IDENTITY,
            "your global git config has no $keys, which agent commits need: " +
                "under the sandbox the agent's git config holds only your name and email",
            missing.joinToString(", then ") { "run git config --global $it <value>" },
        )
    }

    private fun version(command: String): RunnerDoctorCheck {
        val pinned = ClaudeCodeSettings.PINNED_VERSION
        val major = pinned.substringBefore('.')
        val fix = "install Claude Code $major.x, version $pinned is the one Loop is tested with"
        val result =
            ClaudeCodePreflight(command = command, hostEnv = env, versionProbe = versionProbe).checkVersion()
                ?: return RunnerDoctorCheck(Status.FAIL, RunnerDoctor.VERSION, "no command to check", fix)
        result.error?.let { return RunnerDoctorCheck(Status.FAIL, RunnerDoctor.VERSION, it, fix) }
        result.warnings.firstOrNull()?.let { return RunnerDoctorCheck(Status.FAIL, RunnerDoctor.VERSION, it, fix) }
        val found = result.fields["runner_version"] ?: "an unknown version"
        return RunnerDoctorCheck(Status.OK, RunnerDoctor.VERSION, "Claude Code $found, pinned major $major")
    }

    private fun signIn(command: String): RunnerDoctorCheck {
        sandbox?.let { return RunnerDoctor.agentHomeSignIn(ClaudeAgentHome.of(it.loopHome), it, hostEnv, security) }
        val ran =
            probe(listOf(command, "auth", "status"), env)
                ?: return notChecked("claude auth status did not run or did not end in time")
        val loggedIn =
            runCatching { Json.parseToJsonElement(ran.stdout) as? JsonObject }
                .getOrNull()
                ?.get("loggedIn")
                ?.let { (it as? JsonPrimitive)?.booleanOrNull }
                ?: return notChecked("claude auth status exited ${ran.exitCode} with no loggedIn field")
        return if (loggedIn) {
            RunnerDoctorCheck(Status.OK, RunnerDoctor.SIGN_IN, "signed in, says claude auth status")
        } else {
            RunnerDoctorCheck(Status.FAIL, RunnerDoctor.SIGN_IN, "not signed in, says claude auth status", "run claude auth login")
        }
    }

    private fun notChecked(why: String): RunnerDoctorCheck =
        RunnerDoctorCheck(
            Status.WARN,
            RunnerDoctor.SIGN_IN,
            "sign in not checked: $why",
            "run claude auth status and sign in if it says so",
        )

    companion object {
        /** The name of the line of the agent's git identity (Loop-534). */
        const val GIT_IDENTITY = "git identity"

        private const val HOME = "HOME"
        private const val GIT_CONFIG = ".gitconfig"
        private const val INSTALL =
            "install Claude Code so claude is on the PATH of the shell that starts loop run, or set runners.claude-code.command"
    }
}
