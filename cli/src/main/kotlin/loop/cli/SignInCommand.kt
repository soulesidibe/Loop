package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import loop.api.IncompleteDenialsException
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxedCommand
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.runner.acp.AgyAgentHome
import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.process.AgentHome
import loop.runner.process.AgentHomeSecurity
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively

/**
 * Makes a runtime's agent [home] under [loopHome] ready for a sign in (m5-19, agy's since m5-22b): its folders mode 0700 and its config
 * rewritten, the home excluded from Time Machine, then its keychain made with its empty password, the default and only
 * user keychain of that `HOME`, by `security` wrapped by [sandbox] inside the setup profile, which writes the agent home
 * whole, the search list in its preferences included, and nothing else: a mistake can never change the owner's search
 * list or default keychain ([paths] are this machine's, [hostEnv] gives `USER`). [excludeFromBackup] is
 * [AgentHome.excludeFromBackup], `tmutil addexclusion`, which takes about 11 seconds on macOS 27 with no backup
 * destination: tests that do not check the exclusion pass their own. Fails with a sentence naming the step.
 */
fun setUpAgentHome(
    home: AgentHome,
    sandbox: Sandbox,
    paths: HostPaths,
    loopHome: Path,
    hostEnv: Map<String, String>,
    excludeFromBackup: (AgentHome) -> Result<Unit> = AgentHome::excludeFromBackup,
): Result<Unit> =
    runCatching {
        runCatching { home.writeConfig() }.onFailure {
            throw IllegalStateException("cannot write the config of the agent home ${home.root}: ${it.sentence()}", it)
        }
        excludeFromBackup(home).onFailure {
            throw IllegalStateException("cannot exclude the agent home ${home.root} from Time Machine: ${it.sentence()}", it)
        }
        val setup =
            Profiles
                .agentHome(SandboxConfig(SEATBELT), DenyList(), home.setupNeeds(), loopHome, null, paths)
                .getOrElse { throw IllegalStateException("cannot build the profile of the agent home's setup: ${it.sentence()}", it) }
        home.createKeychain(AgentHomeSecurity(home.root, hostEnv, sandbox, setup)).onFailure {
            throw IllegalStateException("cannot make the agent keychain ${home.agentKeychain.keychain}: ${it.sentence()}", it)
        }
    }

private const val SEATBELT = "seatbelt"

/**
 * What the sign in [prefix] says of the sandbox's denials [read] of the runtime's login: a line per denial, then, when
 * the read was incomplete or failed, a line saying so, since the list may then miss some.
 */
internal fun signInDenialLines(
    read: Result<List<SandboxDenial>>,
    prefix: String = ClaudeAgentHome.SIGN_IN_COMMAND,
): List<String> {
    val denials = read.getOrElse { (it as? IncompleteDenialsException)?.denials.orEmpty() }
    return denials.map { "$prefix: the sandbox denied ${it.operation} on ${it.target}." } +
        listOfNotNull(
            read.exceptionOrNull()?.let {
                "$prefix: the sandbox's denials could not all be read, so this list may miss some: ${it.sentence()}."
            },
        )
}

/** `loop sign-in <runtime>`: signs a runtime in in its agent home of Loop's (m5-19). */
class SignInCommand(
    host: Host,
) : CliktCommand(name = "sign-in") {
    init {
        subcommands(SignInClaudeCodeCommand(host), SignInAgyCommand(host))
    }

    override fun help(context: Context): String = "Sign a runtime in in its own agent home, for its runs in the sandbox"

    override fun run() = Unit
}

/**
 * `loop sign-in <runtime>` for a runtime with an agent home of Loop's (m5-19, agy's since m5-22b): makes the agent home
 * under `LOOP_HOME` and its keychain when missing, rewrites the home's config files first, then runs the runtime's own
 * login ([loginArgv]) at the real path of its command, with the agent home's `HOME`, inside the Seatbelt sandbox, never
 * with more reach than an agent: the home folder unreadable but the agent home and the command it runs, all of
 * `~/Library/Keychains` denied, `lsopen`, `appleevent-send` and `job-creation` refused, so the owner opens the printed
 * address by hand. The keychain is made inside a profile that writes only the agent home, so `security` never changes the
 * owner's search list or default keychain. The browser sign in is the owner's: Loop reads nothing of the login. It
 * refuses to run without the Seatbelt sandbox, off macOS for example, and exits with the code of the login.
 */
abstract class AgentSignInCommand(
    name: String,
    protected val host: Host,
    defaultCommand: String,
) : GuardedCommand(name, host) {
    private val command by option(
        "--command",
        help = "The command to sign in with, default $defaultCommand, looked up on PATH",
    ).default(defaultCommand)

    /** The agent home of `LOOP_HOME` [loopHome]. */
    protected abstract fun home(loopHome: Path): AgentHome

    /** The runtime's own login at the [real] path of its command, run in [home]. */
    protected abstract fun loginArgv(
        home: AgentHome,
        real: Path,
    ): List<String>

    /** What the runtime's login needs in its environment besides `HOME`, its own [temp] as `TMPDIR` and the basic names. */
    protected open fun loginEnvironment(
        home: AgentHome,
        temp: Path,
    ): Map<String, String> = emptyMap()

    /** What the sign in does in [home] once its config is rewritten, before the login. */
    protected open fun beforeLogin(home: AgentHome) = Unit

    override fun body(scope: RedactorScope) {
        val home = home(host.loopHome)
        val provider =
            host.sandboxPlugins.getOrElse { fail("cannot find the sandbox plugins: ${it.sentence()}") }.provider(SEATBELT)
                ?: fail("the sign in runs only inside the $SEATBELT sandbox, which no sandbox plugin of this host serves")
        val linked =
            resolveCommand(command, host.rawEnv)?.let { Path.of(it) }
                ?: fail("cannot find $command, install ${home.runtime} or pass --command")
        // A command that is a link, in the home folder for example, runs at its real path, which the profile reads.
        val real = runCatching { linked.toRealPath() }.getOrElse { fail("cannot resolve $linked: ${it.sentence()}") }
        val paths =
            hostPaths(host.rawEnv, host.home, host.keychain.file).getOrElse {
                fail("cannot read the paths of this machine: ${it.sentence()}")
            }
        val sandbox = provider.create()
        setUpAgentHome(home, sandbox, paths, host.loopHome, host.rawEnv, host.excludeFromBackup).onFailure { fail(it.message.orEmpty()) }
        runCatching { beforeLogin(home) }.onFailure { fail("cannot prepare the agent home ${home.root}: ${it.sentence()}") }
        // An agent can write the keychain folder, so security unlocks it inside the agent home's profile.
        val keychainProfile =
            Profiles
                .agentHome(SandboxConfig(SEATBELT), DenyList(), home.keychainNeeds(), host.loopHome, null, paths)
                .getOrElse { fail("cannot build the profile that unlocks the agent keychain: ${it.sentence()}") }
        home
            .unlock(AgentHomeSecurity(home.root, host.rawEnv, sandbox, keychainProfile))
            .onFailure { fail("cannot unlock the agent keychain ${home.agentKeychain.keychain}: ${it.sentence()}") }
        val temp = Files.createTempDirectory(paths.userTemp, "${home.runtime.lowercase().replace(' ', '-')}-sign-in-")
        try {
            val files = listOf(linked, real).distinct()
            val profile =
                Profiles
                    .agentHome(SandboxConfig(SEATBELT, readHome = files), DenyList(), home.signInNeeds(), host.loopHome, temp, paths)
                    .getOrElse { fail("cannot build the profile of the sign in: ${it.sentence()}") }
            echo("Signing ${home.runtime} in in its agent home ${home.root}. Open the address it prints in your browser by hand.")
            val argv = loginArgv(home, real)
            val code = run(sandbox.wrap(SandboxCommand(argv, home.root, environment(home, temp)), profile), home)
            if (code != 0) {
                val login = (listOf(linked.fileName.toString()) + argv.drop(1)).joinToString(" ")
                echo(redact("${home.signInCommand}: $login exited with $code."), err = true)
                throw ProgramResult(code)
            }
            echo("${home.runtime} is signed in in ${home.agentKeychain.keychain}.")
        } finally {
            deleteTemp(temp)
        }
    }

    /** Runs [wrapped] in [home] on this terminal and gives its exit code, then says what the sandbox denied it. */
    private fun run(
        wrapped: SandboxedCommand,
        home: AgentHome,
    ): Int {
        try {
            val builder = ProcessBuilder(wrapped.argv).directory(home.root.toFile()).inheritIO()
            builder.environment().clear()
            builder.environment().putAll(wrapped.environment)
            val code = builder.start().waitFor()
            signInDenialLines(runCatching { wrapped.denials() }, home.signInCommand).forEach { echo(redact(it), err = true) }
            return code
        } finally {
            wrapped.release()
        }
    }

    /** The sign in's environment: the agent home's `HOME`, its own [temp], the host's basic names and [loginEnvironment]. */
    private fun environment(
        home: AgentHome,
        temp: Path,
    ): Map<String, String> =
        BASIC_NAMES.mapNotNull { name -> host.rawEnv[name]?.let { name to it } }.toMap() +
            mapOf("HOME" to home.root.toString(), "TMPDIR" to temp.toString()) + loginEnvironment(home, temp)

    private fun fail(message: String): Nothing = throw StartupFailure(message)

    /**
     * Deletes the sign in's temporary folder [temp] and what it holds. The sign in could write it, so a link in it is
     * deleted, never followed (Loop-244). A failure is ignored, so it never hides the sign in's result.
     */
    @OptIn(ExperimentalPathApi::class)
    private fun deleteTemp(temp: Path) {
        runCatching { if (Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) temp.deleteRecursively() }
    }

    private companion object {
        val BASIC_NAMES = listOf("PATH", "USER", "LOGNAME", "LANG", "LC_ALL", "TERM", "SHELL")
    }
}

/**
 * `loop sign-in claude-code` (m5-19): `claude auth login` in Claude Code's agent home, with `CLAUDE_CONFIG_DIR` the
 * agent home's config folder, see [AgentSignInCommand].
 */
class SignInClaudeCodeCommand(
    host: Host,
) : AgentSignInCommand("claude-code", host, "claude") {
    override fun help(context: Context): String = "Sign Claude Code in in its agent home, the login kept in its agent keychain"

    override fun home(loopHome: Path): AgentHome = ClaudeAgentHome.of(loopHome)

    override fun loginArgv(
        home: AgentHome,
        real: Path,
    ): List<String> = listOf(real.toString(), "auth", "login")

    override fun loginEnvironment(
        home: AgentHome,
        temp: Path,
    ): Map<String, String> {
        val claude = home as ClaudeAgentHome
        return claude.environment(claude.configDir) + mapOf("CLAUDE_CODE_TMPDIR" to temp.createDirectories().toString())
    }
}

/**
 * `loop sign-in agy` (m5-22b): `agy acp --login` in agy's agent home, with its own gemini dir, emptied first, so the
 * login lands in the agent keychain as the item of [AgyAgentHome.SERVICE], see [AgentSignInCommand].
 */
class SignInAgyCommand(
    host: Host,
) : AgentSignInCommand("agy", host, "agy") {
    override fun help(context: Context): String = "Sign agy in in its agent home, the login kept in its agent keychain"

    override fun home(loopHome: Path): AgentHome = AgyAgentHome.of(loopHome)

    override fun loginArgv(
        home: AgentHome,
        real: Path,
    ): List<String> = (home as AgyAgentHome).signInArgv(real)

    override fun beforeLogin(home: AgentHome) = (home as AgyAgentHome).writeSignInDir()
}
