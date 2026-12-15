package loop.runner.codex

import loop.api.RunnerDoctorCheck
import loop.api.RunnerDoctorCheck.Status
import loop.api.RunnerSandbox
import loop.runner.codex.protocol.CodexCliVersion
import loop.runner.process.RunnerDoctor
import java.util.Locale

/**
 * The `loop doctor` checks of the codex-app-server runner (r1-10), read only, no model request:
 *
 * - the CLI, the first word of `runners.codex.command` on the `PATH` of the agent [env]. When it is a wrapper, a program
 *   not named `codex` such as `npx`, the version and the sign in of the codex it starts are not checked, two warnings,
 *   short of the agent home's login under a [sandbox];
 * - its version, `<codex> --version` against the major of the pinned `codex-cli`, the rule the `initialize` answer is
 *   held to at the start of each session, a failure also when no version can be read;
 * - its sign in: under a [sandbox], the login of Codex's agent home, `auth.json`, checked by its existence only, the
 *   check `loop run` refuses to start on; with no sandbox, `codex login status`, which reads the user's own login and
 *   makes no model request.
 */
class CodexDoctor(
    private val settings: CodexAppServerSettings,
    private val env: Map<String, String>,
    private val sandbox: RunnerSandbox?,
    private val probe: (List<String>, Map<String, String>) -> RunnerDoctor.Probe? = RunnerDoctor::probe,
) {
    fun checks(): List<RunnerDoctorCheck> {
        val program =
            runCatching { settings.argv.first() }
                .getOrElse {
                    return listOf(
                        RunnerDoctorCheck(Status.FAIL, RunnerDoctor.CLI, it.message.orEmpty(), "edit runners.codex.command"),
                    )
                }
        val (cli, path) = RunnerDoctor.cli(program, env, INSTALL)
        path ?: return listOf(cli)
        val name = program.substringAfterLast('/')
        if (name != CODEX) return listOf(cli) + wrapper(name)
        return listOf(cli, version(path.toString()), signIn(path.toString()))
    }

    /**
     * The lines of a [wrapper] that starts codex, such as `npx codex app-server`: its `--version` and `login status` are
     * not codex's, so neither runs. The version is not checked, a warning; nor the sign in with no sandbox, while under one
     * the agent home's login is checked as for codex itself, since it needs no CLI.
     */
    private fun wrapper(wrapper: String): List<RunnerDoctorCheck> {
        val about = { what: String -> "$wrapper is a wrapper, not codex, and doctor cannot check the $what of the codex it starts" }
        val version =
            RunnerDoctorCheck(
                Status.WARN,
                RunnerDoctor.VERSION,
                "version not checked: ${about("version")}",
                "run codex --version through $wrapper, codex-cli ${CodexCliVersion.PINNED} is the version Loop is built against",
            )
        sandbox?.let { return listOf(version, agentHomeSignIn(CodexAgentHome.of(it.loopHome))) }
        val signIn =
            RunnerDoctorCheck(
                Status.WARN,
                RunnerDoctor.SIGN_IN,
                "sign in not checked: ${about("sign in")}",
                "run codex login status through $wrapper and sign in if it says so",
            )
        return listOf(version, signIn)
    }

    private fun version(command: String): RunnerDoctorCheck {
        val pinned = CodexCliVersion.PINNED
        val major = pinned.substringBefore('.')
        val fix = "install codex-cli $pinned, the version Loop is built against, or another of major $major"
        val ran =
            probe(listOf(command, "--version"), env)?.takeIf { it.exitCode == 0 }
                ?: return RunnerDoctorCheck(Status.FAIL, RunnerDoctor.VERSION, "$command --version did not run, or failed", fix)
        val found =
            (CODEX_VERSION.find(ran.output) ?: SEMVER.find(ran.output))?.groupValues?.get(1)
                ?: return RunnerDoctorCheck(
                    Status.FAIL,
                    RunnerDoctor.VERSION,
                    "no version can be read in the output of $command --version",
                    fix,
                )
        if (found.substringBefore('.') != major) {
            return RunnerDoctorCheck(
                Status.FAIL,
                RunnerDoctor.VERSION,
                "codex $found is not of the pinned major version $major (codex-cli $pinned)",
                fix,
            )
        }
        return RunnerDoctorCheck(Status.OK, RunnerDoctor.VERSION, "codex $found, pinned major $major")
    }

    private fun signIn(command: String): RunnerDoctorCheck {
        sandbox?.let { return agentHomeSignIn(CodexAgentHome.of(it.loopHome)) }
        val ran =
            probe(listOf(command, "login", "status"), env)
                ?: return notChecked("codex login status did not run or did not end in time")
        if (ran.exitCode == 0) return RunnerDoctorCheck(Status.OK, RunnerDoctor.SIGN_IN, "signed in, says codex login status")
        if (NOT_LOGGED_IN in ran.output.lowercase(Locale.ROOT)) {
            return RunnerDoctorCheck(Status.FAIL, RunnerDoctor.SIGN_IN, "not signed in, says codex login status", "run codex login")
        }
        return notChecked("codex login status exited ${ran.exitCode}")
    }

    /**
     * The agent home's login as the start refusal checks it: no link among its entries, and `auth.json` there. An agent
     * home whose entries cannot be read fails, as it fails the start.
     */
    private fun agentHomeSignIn(home: CodexAgentHome): RunnerDoctorCheck {
        val fix = "run ${CodexAgentHome.SIGN_IN_COMMAND}"
        val links =
            runCatching { home.links() }.getOrElse {
                val why = (it.message ?: it::class.simpleName ?: "unknown error").trimEnd('.')
                return RunnerDoctorCheck(Status.FAIL, RunnerDoctor.SIGN_IN, "cannot read the Codex agent home ${home.root} ($why)", fix)
            }
        if (links.isNotEmpty()) {
            return RunnerDoctorCheck(
                Status.FAIL,
                RunnerDoctor.SIGN_IN,
                "the Codex agent home holds a link, which Loop never follows: ${links.joinToString(", ")}",
                "$fix, which removes it",
            )
        }
        if (!home.hasLogin()) return RunnerDoctorCheck(Status.FAIL, RunnerDoctor.SIGN_IN, "Codex has no agent login at ${home.login}", fix)
        return RunnerDoctorCheck(Status.OK, RunnerDoctor.SIGN_IN, "signed in in the agent home ${home.root}")
    }

    private fun notChecked(why: String): RunnerDoctorCheck =
        RunnerDoctorCheck(
            Status.WARN,
            RunnerDoctor.SIGN_IN,
            "sign in not checked: $why",
            "run codex login status and sign in if it says so",
        )

    private companion object {
        const val INSTALL = "install Codex so codex is on the PATH of the shell that starts loop run, or set runners.codex.command"
        const val NOT_LOGGED_IN = "not logged in"

        /** The file name of the program the runner starts when it is codex itself, not a wrapper. */
        const val CODEX = "codex"
        val CODEX_VERSION = Regex("""codex-cli\s+(\d{1,9}\.\d{1,9}\.\d{1,9}(?:[-+][0-9A-Za-z.-]{1,64})?)""")
        val SEMVER = Regex("""(?<![\d.])(\d{1,9}\.\d{1,9}\.\d{1,9})(?!\d)""")
    }
}
