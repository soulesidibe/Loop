package loop.runner.acp

import loop.api.RunnerDoctorCheck
import loop.api.RunnerDoctorCheck.Status
import loop.api.RunnerSandbox
import loop.runner.process.AgentHome
import loop.runner.process.RunnerDoctor
import loop.runner.process.SecurityCommand

/**
 * The `loop doctor` checks of the acp runner (r1-10), read only, no model request:
 *
 * - the CLI, the first word of `runners.acp.command` on the `PATH` of the agent [env];
 * - under `preset: agy`, its version, the step of [AgyPreflight] that runs at startup: `<agy> --version` of the pinned
 *   major, no older than the minimum. An ACP agent with no preset pins no version, so it gets no version line;
 * - under `preset: agy`, its sign in: under a [sandbox], the login item of agy's agent home keychain, the check `loop
 *   run` refuses to start on; with no sandbox, `agy models`, which the preset already runs at startup, lists the models
 *   of the signed in account and makes no model request. An ACP agent with no preset offers no such probe, so its sign
 *   in is not checked, a warning.
 */
class AcpDoctor(
    private val settings: AcpSettings,
    private val env: Map<String, String>,
    private val sandbox: RunnerSandbox?,
    private val hostEnv: Map<String, String>,
    private val preflight: AgyPreflight = AgyPreflight(settings.command, settings.model, env),
    private val security: ((AgentHome) -> SecurityCommand)? = null,
) {
    fun checks(): List<RunnerDoctorCheck> {
        val program =
            runCatching { CommandWords.of(settings.command, "runners.${AcpSettings.SECTION}.command").first() }
                .getOrElse {
                    return listOf(
                        RunnerDoctorCheck(Status.FAIL, RunnerDoctor.CLI, it.message.orEmpty(), "edit runners.acp.command"),
                    )
                }
        val install =
            if (settings.isAgyPreset) {
                "install the Antigravity CLI so $program is on the PATH of the shell that starts loop run, or set runners.acp.command"
            } else {
                "install the ACP agent so $program is on the PATH of the shell that starts loop run, or set runners.acp.command"
            }
        val (cli, path) = RunnerDoctor.cli(program, env, install)
        path ?: return listOf(cli)
        if (!settings.isAgyPreset) {
            val unchecked = "sign in not checked: an ACP agent with no preset offers Loop no sign in probe"
            return listOf(cli, RunnerDoctorCheck(Status.WARN, RunnerDoctor.SIGN_IN, unchecked, "check the agent's sign in by hand"))
        }
        return listOf(cli, version(program, path.toString()), signIn(program, path.toString()))
    }

    private fun version(
        program: String,
        resolved: String,
    ): RunnerDoctorCheck {
        val outcome = preflight.checkVersion(program, resolved)
        val fix = "install agy ${AcpSettings.PINNED_AGY_VERSION}, or run agy update"
        outcome.error?.let { return RunnerDoctorCheck(Status.FAIL, RunnerDoctor.VERSION, it, fix) }
        val major = AcpSettings.PINNED_AGY_VERSION.substringBefore('.')
        return RunnerDoctorCheck(Status.OK, RunnerDoctor.VERSION, "agy ${outcome.version}, pinned major $major")
    }

    private fun signIn(
        program: String,
        resolved: String,
    ): RunnerDoctorCheck {
        sandbox?.let { return RunnerDoctor.agentHomeSignIn(AgyAgentHome.of(it.loopHome), it, hostEnv, security) }
        val unchecked = "run $program models and sign in with agy --login if it says so"
        val ran =
            preflight.models(resolved)
                ?: return RunnerDoctorCheck(
                    Status.WARN,
                    RunnerDoctor.SIGN_IN,
                    "sign in not checked: $program models did not run in time",
                    unchecked,
                )
        val listed = "signed in, $program models lists the account's models"
        if (ran.exitCode == 0) return RunnerDoctorCheck(Status.OK, RunnerDoctor.SIGN_IN, listed)
        val detail = preflight.failureDetail(ran).let { if (it.isEmpty()) "" else " (${cut(it)})" }
        if (preflight.isLoginFailure(ran)) {
            return RunnerDoctorCheck(Status.FAIL, RunnerDoctor.SIGN_IN, "not signed in, says $program models$detail", "run agy --login")
        }
        return RunnerDoctorCheck(
            Status.WARN,
            RunnerDoctor.SIGN_IN,
            "sign in not checked: $program models exited ${ran.exitCode}$detail",
            unchecked,
        )
    }

    /** At most [DETAIL_LIMIT] characters of the line `agy models` printed, which may name the account, `...` when cut. */
    private fun cut(line: String): String = if (line.length <= DETAIL_LIMIT) line else line.take(DETAIL_LIMIT).trimEnd() + "..."

    private companion object {
        const val DETAIL_LIMIT = 160
    }
}
