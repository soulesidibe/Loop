package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import loop.api.IncompleteDenialsException
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.runner.acp.AgyAgentHome
import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.codex.CodexAgentHome
import loop.runner.codex.CodexSandbox
import loop.runner.process.AgentHome
import loop.runner.process.AgentHomeSecurity
import loop.runner.process.SafeTree
import loop.runner.process.SecurityCommand
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.io.path.createDirectories

/**
 * Makes a runtime's agent [home] under [loopHome] ready for a sign in (m5-19, agy's since m5-22b): its folders mode 0700 and its config
 * rewritten, the home excluded from Time Machine, then its keychain made with its empty password, the default and only
 * user keychain of that `HOME`, by `security` wrapped by [sandbox] inside the setup profile, which writes the agent home
 * whole, the search list in its preferences included, and nothing else: a mistake can never change the owner's search
 * list or default keychain ([paths] are this machine's, [hostEnv] gives `USER`). [excludeFromBackup] is
 * [AgentHome.excludeFromBackup], which writes the sticky Time Machine exclusion xattr and confirms it via
 * `tmutil isexcluded`, falling back to `tmutil addexclusion`: tests that do not check the exclusion pass their own.
 * Fails with a sentence naming the step.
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

/** What the sign in found of the login item once the runtime's login exited 0 (Loop-300). */
internal sealed interface SignInLogin {
    /** The login saved its item during this sign in. */
    data object Saved : SignInLogin

    /** The login saved nothing, and the item found before it is kept as the login, as [AgentHome.loginMayBeKept] allows. */
    data class Kept(
        val note: String,
    ) : SignInLogin

    /** The sign in failed, [message] says why. */
    data class Failed(
        val message: String,
    ) : SignInLogin
}

/**
 * Whether the sign in of [home] saved its login item, its [login] started at [startedAt] and exited 0 (Loop-300). Claude
 * Code 2.1.330 says "Login successful" and exits 0 when the save of its login fails. Through [security], which runs
 * inside the agent home's profile, the keychain is unlocked with its empty password first, as the start refusal does,
 * then the item's modification date read from its attributes, never its value ([AgentHome.loginSavedAt]); the date is
 * to the second, so [startedAt] is taken to its second.
 *
 * Saved when the date is from [startedAt] to [clock]'s now and [FUTURE_TOLERANCE] ahead. Failed when there is no item, or
 * only an older one, an earlier login or one an agent put there, or one dated later than that, since an agent that
 * writes the keychain folder can rewrite an item's date. Kept when the runtime may end well without saving a login
 * that still works ([AgentHome.loginMayBeKept], `agy`) and the older item is the one found before the login, [before],
 * unchanged. What remains: a process an agent left running that saves the item while the login runs passes this check,
 * since Loop cannot tell its save from the login's. A failure names the locks the runtime takes before it saves
 * ([AgentHome.loginLocks]) and whether each is there, since one an agent left would keep the save from happening.
 */
internal fun checkSignInLogin(
    home: AgentHome,
    security: SecurityCommand,
    login: String,
    startedAt: Instant,
    before: Instant?,
    clock: () -> Instant = Instant::now,
): SignInLogin {
    val keychain = home.agentKeychain.keychain
    val locks =
        home.loginLocks.joinToString("; ") { lock ->
            "$lock ${if (Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) "is there now" else "is not there now"}"
        }
    val stuck =
        if (locks.isEmpty()) {
            ""
        } else {
            " A lock ${home.runtime} could not take is another cause: $locks. Loop removes what is not a lock a running " +
                "${home.runtime} may hold before the next sign in."
        }
    val again = "look at the sandbox's denials above and run `${home.signInCommand}` again.$stuck"
    home.unlock(security).exceptionOrNull()?.let {
        return SignInLogin.Failed("$login ended, but the agent keychain $keychain cannot be unlocked (${it.sentence()}): $again")
    }
    val since = startedAt.truncatedTo(ChronoUnit.SECONDS)
    val saved =
        home.loginSavedAt(security).getOrElse {
            return SignInLogin.Failed("$login ended, but the agent keychain $keychain cannot be read (${it.sentence()}): $again")
        }
    val now = clock()
    return when {
        saved == null ->
            SignInLogin.Failed(
                "$login ended, but the agent keychain $keychain holds no login item ${home.loginItem}, " +
                    "so ${home.runtime} is not signed in: $again",
            )
        saved.isAfter(now.plus(FUTURE_TOLERANCE)) ->
            SignInLogin.Failed(
                "$login ended, but the agent keychain $keychain holds a login item ${home.loginItem} dated $saved, later " +
                    "than now, $now, which no save gives, so this sign in cannot tell whether it saved: delete that item " +
                    "from $keychain and run `${home.signInCommand}` again.",
            )
        saved < since && home.loginMayBeKept && saved == before ->
            SignInLogin.Kept(
                "$login saved no login item, so the item ${home.loginItem} saved at $saved, before this sign in, is kept " +
                    "as the login, as ${home.runtime} may keep a login that still works. Loop cannot tell it from an item an " +
                    "agent put there: if ${home.runtime} fails to start, delete that item from $keychain and run " +
                    "`${home.signInCommand}` again.",
            )
        saved < since ->
            SignInLogin.Failed(
                "$login ended, but the agent keychain $keychain holds only an older login item ${home.loginItem}, " +
                    "saved at $saved, before this sign in started at $since, so this sign in saved nothing: $again",
            )
        else -> SignInLogin.Saved
    }
}

/** How far ahead of now a login item's date may be and still be a save of the sign in: the clock's own jitter. */
private val FUTURE_TOLERANCE = Duration.ofSeconds(2)

/**
 * What the sign in [prefix] says of the sandbox's denials [read] of the runtime's login: duplicate `(operation, target)`
 * pairs are collapsed with a count, runtime-specific denials come before known macOS framework noise, and when the read
 * was incomplete or failed a trailing line says so, since the list may then miss some.
 */
internal fun signInDenialLines(
    read: Result<List<SandboxDenial>>,
    prefix: String = CLAUDE_SIGN_IN_PREFIX,
): List<String> {
    val denials = read.getOrElse { (it as? IncompleteDenialsException)?.denials.orEmpty() }
    val counts = LinkedHashMap<SandboxDenial, Int>()
    denials.forEach { denial -> counts[denial] = (counts[denial] ?: 0) + 1 }
    val (osNoise, important) = counts.entries.partition { (denial, _) -> isExpectedOsNoise(denial) }
    val lines =
        (important + osNoise).map { (denial, count) ->
            val times = if (count > 1) " ($count times)" else ""
            "$prefix: the sandbox denied ${denial.operation} on ${denial.target}$times."
        }
    return lines +
        listOfNotNull(
            read.exceptionOrNull()?.let {
                "$prefix: the sandbox's denials could not all be read, so this list may miss some: ${it.sentence()}."
            },
        )
}

/** Whether [denial] is routine macOS framework or LaunchServices noise rather than a runtime-specific failure. */
private fun isExpectedOsNoise(denial: SandboxDenial): Boolean {
    if (denial.operation == "lsopen") return true
    if (denial.operation == "mach-lookup") {
        return denial.target in OS_MACH_NOISE || denial.target.startsWith("com.apple.lsd.")
    }
    if (denial.operation in FILE_READ_OPS) {
        return denial.target.endsWith("/.CFUserTextEncoding") ||
            OS_PREF_NOISE.any { it in denial.target }
    }
    return false
}

private val FILE_READ_OPS = setOf("file-read-data", "file-read-metadata")
private val OS_MACH_NOISE =
    setOf(
        "com.apple.analyticsd",
        "com.apple.CoreServices.coreservicesd",
        "com.apple.DiskArbitration.diskarbitrationd",
    )
private val OS_PREF_NOISE =
    listOf(
        "/Library/Preferences/.GlobalPreferences",
        "/Library/Preferences/ByHost/.GlobalPreferences",
        "/Library/Preferences/com.apple.LaunchServices/",
    )

private const val CLAUDE_SIGN_IN_PREFIX = "loop sign-in claude-code"
private const val CODEX_SIGN_IN_PREFIX = "loop sign-in codex"

/** Runs [wrapped] in [cwd] on this terminal and gives its exit code. The caller releases [wrapped]. */
private fun runOnTerminal(
    wrapped: SandboxedCommand,
    cwd: Path,
): Int {
    val builder = ProcessBuilder(wrapped.argv).directory(cwd.toFile()).inheritIO()
    builder.environment().clear()
    builder.environment().putAll(wrapped.environment)
    return builder.start().waitFor()
}

/** Reads what the sandbox denied [wrapped] and [say]s each formatted line with [prefix]. */
private fun reportSignInDenials(
    wrapped: SandboxedCommand,
    prefix: String,
    say: (String) -> Unit,
) {
    signInDenialLines(runCatching { wrapped.denials() }, prefix).forEach(say)
}

/** `loop sign-in <runtime>`: signs a runtime in in its agent home of Loop's (m5-19). */
class SignInCommand(
    host: Host,
) : CliktCommand(name = "sign-in") {
    init {
        subcommands(SignInClaudeCodeCommand(host), SignInCodexCommand(host), SignInAgyCommand(host))
    }

    override fun help(context: Context): String = "Sign a runtime into its own agent home, for its runs in the sandbox"

    override fun run() = Unit
}

/**
 * `loop sign-in <runtime>` for a runtime with an agent home of Loop's (m5-19, agy's since m5-22b): makes the agent home
 * under `LOOP_HOME` and its keychain when missing, rewrites the home's config files first, then runs the runtime's own
 * login ([loginArgv]) at the real path of its command, with the agent home's `HOME`, inside the Seatbelt sandbox, never
 * with more reach than an agent: the home folder unreadable but the agent home and the command it runs, all of
 * `~/Library/Keychains` denied, `lsopen`, `appleevent-send` and `job-creation` refused, so the owner opens the printed
 * address by hand. The keychain is made inside a profile that writes only the agent home, so `security` never changes the
 * owner's search list or default keychain. The browser sign in is the owner's: Loop reads no value of the login. Once
 * the login exits 0, Loop unlocks the agent keychain, reads its item's modification date from its attributes and fails
 * when no item was saved since the login started ([checkSignInLogin], Loop-300). Denials are read and printed on a
 * non-zero exit, a failed or kept login check, a post-login keychain setup failure, or when `--show-denials` is passed;
 * a clean saved sign in skips reading them and prints a hint. `--status` checks whether a login item is present without
 * launching sign in (presence only, ignoring other options). It refuses to run without the Seatbelt sandbox, off macOS
 * for example, and exits with the code of the login.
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

    private val showDenials by option(
        "--show-denials",
        help = "Print sandbox denials even when sign in succeeds",
    ).flag()

    private val status by option(
        "--status",
        help = "Check whether a login item is present without starting sign in (presence only, without date checks; ignores other options)",
    ).flag()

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
        val paths =
            host.resolveHostPaths().getOrElse {
                fail("cannot read the paths of this machine: ${it.sentence()}")
            }
        val sandbox = provider.create()
        if (status) {
            reportStatus(home, sandbox, paths)
            return
        }
        val linked =
            resolveCommand(command, host.rawEnv)?.let { Path.of(it) }
                ?: fail("cannot find $command, install ${home.runtime} or pass --command")
        // A command that is a link, in the home folder for example, runs at its real path, which the profile reads.
        val real = runCatching { linked.toRealPath() }.getOrElse { fail("cannot resolve $linked: ${it.sentence()}") }
        echo("Preparing ${home.runtime} agent home...")
        setUpAgentHome(home, sandbox, paths, host.loopHome, host.rawEnv, host.excludeFromBackup).onFailure { fail(it.message.orEmpty()) }
        home.configNotes.forEach { echo("${home.signInCommand}: warning: $it", err = true) }
        runCatching { beforeLogin(home) }.onFailure { fail("cannot prepare the agent home ${home.root}: ${it.sentence()}") }
        val preLoginSecurity = keychainSecurity(home, sandbox, paths)
        home
            .unlock(preLoginSecurity)
            .onFailure { fail("cannot unlock the agent keychain ${home.agentKeychain.keychain}: ${it.sentence()}") }
        // Loop-300: the item found before the login, which a runtime that may keep a login that works does not save again.
        val before = home.loginSavedAt(preLoginSecurity).getOrNull()
        if (before != null) {
            echo("${home.runtime} is already signed in (saved $before); signing in again.")
        }
        val temp = Files.createTempDirectory(paths.userTemp, "${home.runtime.lowercase().replace(' ', '-')}-sign-in-")
        try {
            val files = listOf(linked, real).distinct()
            checkStateFolders(home, home.signInNeeds())
            val profile =
                Profiles
                    .agentHome(SandboxConfig(SEATBELT, readHome = files), DenyList(), home.signInNeeds(), host.loopHome, temp, paths)
                    .getOrElse { fail("cannot build the profile of the sign in: ${it.sentence()}") }
            checkStateFolders(home, home.signInNeeds())
            echo("Signing ${home.runtime} into its agent home ${home.root}. Open the address it prints in your browser by hand.")
            val argv = loginArgv(home, real)
            val startedAt = Instant.now()
            val wrapped = sandbox.wrap(SandboxCommand(argv, home.root, environment(home, temp)), profile)
            try {
                val code = runOnTerminal(wrapped, home.root)
                val login = (listOf(linked.fileName.toString()) + argv.drop(1)).joinToString(" ")
                if (code != 0) {
                    reportSignInDenials(wrapped, home.signInCommand) { echo(redact(it), err = true) }
                    echo(redact("${home.signInCommand}: $login exited with $code."), err = true)
                    throw ProgramResult(code)
                }
                // Loop-300: the login may end well and its save fail, so the item is looked up, as the start refusal does.
                val postLoginSecurity =
                    try {
                        keychainSecurity(home, sandbox, paths)
                    } catch (e: Throwable) {
                        reportSignInDenials(wrapped, home.signInCommand) { echo(redact(it), err = true) }
                        throw e
                    }
                val found = checkSignInLogin(home, postLoginSecurity, login, startedAt, before)
                if (showDenials || found !is SignInLogin.Saved) {
                    reportSignInDenials(wrapped, home.signInCommand) { echo(redact(it), err = true) }
                }
                when (found) {
                    is SignInLogin.Failed -> fail(found.message)
                    is SignInLogin.Kept -> echo(redact("${home.signInCommand}: ${found.note}"), err = true)
                    SignInLogin.Saved -> Unit
                }
                echo("${home.runtime} is signed in in ${home.agentKeychain.keychain}.")
                if (!showDenials && found is SignInLogin.Saved) {
                    echo("Sandbox denials were not read; run with --show-denials to list them.")
                }
            } finally {
                wrapped.release()
            }
        } finally {
            removeSignInTemp(temp)
        }
    }

    /** Checks whether [home] holds a login item without launching sign in, exiting 0 if signed in or 1 if not. */
    private fun reportStatus(
        home: AgentHome,
        sandbox: Sandbox,
        paths: HostPaths,
    ) {
        val keychain = home.agentKeychain.keychain
        if (!Files.exists(keychain, LinkOption.NOFOLLOW_LINKS)) {
            echo("${home.runtime} is not signed in. Run `${home.signInCommand}`.")
            throw ProgramResult(1)
        }
        val security = keychainSecurity(home, sandbox, paths)
        home
            .unlock(security)
            .onFailure { fail("cannot unlock the agent keychain $keychain: ${it.sentence()}") }
        val saved =
            home
                .loginSavedAt(security)
                .getOrElse { fail("cannot read the agent keychain $keychain: ${it.sentence()}") }
        if (saved == null) {
            echo("${home.runtime} is not signed in. Run `${home.signInCommand}`.")
            throw ProgramResult(1)
        }
        echo("${home.runtime} is signed in in $keychain (saved $saved).")
    }

    /** The sign in's environment: the agent home's `HOME`, its own [temp], the host's basic names and [loginEnvironment]. */
    private fun environment(
        home: AgentHome,
        temp: Path,
    ): Map<String, String> =
        BASIC_NAMES.mapNotNull { name -> host.rawEnv[name]?.let { name to it } }.toMap() +
            mapOf("HOME" to home.root.toString(), "TMPDIR" to temp.toString()) + loginEnvironment(home, temp)

    /**
     * The `security` that unlocks the agent keychain of [home] and looks its login item up, inside the agent home's
     * profile, since an agent can write the keychain folder, its folders checked before and after the build.
     */
    private fun keychainSecurity(
        home: AgentHome,
        sandbox: Sandbox,
        paths: HostPaths,
    ): AgentHomeSecurity {
        checkStateFolders(home, home.keychainNeeds())
        val profile =
            Profiles
                .agentHome(SandboxConfig(SEATBELT), DenyList(), home.keychainNeeds(), host.loopHome, null, paths)
                .getOrElse { fail("cannot build the profile that reads the agent keychain: ${it.sentence()}") }
        checkStateFolders(home, home.keychainNeeds())
        return AgentHomeSecurity(home.root, host.rawEnv, sandbox, profile)
    }

    /** Fails when a folder of the agent home [needs] makes writable is not its own, before and after a profile's build. */
    private fun checkStateFolders(
        home: AgentHome,
        needs: SandboxNeeds,
    ) = runCatching {
        home.checkStateFolders(needs)
    }.getOrElse { fail("${it.sentence()}, run `${home.signInCommand}` again once it is a folder") }

    private fun fail(message: String): Nothing = throw StartupFailure(message)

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
    override fun help(context: Context): String = "Sign Claude Code into its agent home, the login kept in its agent keychain"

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
    override fun help(context: Context): String = "Sign agy into its agent home, the login kept in its agent keychain"

    override fun home(loopHome: Path): AgentHome = AgyAgentHome.of(loopHome)

    override fun loginArgv(
        home: AgentHome,
        real: Path,
    ): List<String> = (home as AgyAgentHome).signInArgv(real)

    override fun beforeLogin(home: AgentHome) = (home as AgyAgentHome).writeSignInDir()
}

/**
 * Deletes the sign in's temporary folder [temp] and what it holds. The runtime's login wrote it in the sandbox, and may
 * have left a process running that still does, so it is first moved aside in one rename under a `loop` name of its
 * folder, which every profile denies, then deleted there, a link deleted and never followed (Loop-244, m5-22b,
 * [SafeTree.remove]). A failure is ignored, so it never hides the sign in's result.
 */
internal fun removeSignInTemp(temp: Path) {
    runCatching { SafeTree.remove(temp, temp.toAbsolutePath().parent, "could not remove $temp", SIGN_IN_GONE_PREFIX) }
}

/** The name of a sign in's temporary folder moved aside to be deleted, under the `loop` prefix every profile denies. */
private const val SIGN_IN_GONE_PREFIX = "loop-sign-in-gone-"

/**
 * The command and the profile of Codex's sign in (m5-21): [codex] `login`, with `--device-auth` when [deviceAuth], run by
 * its real path, so a link on `PATH` never decides what runs, in Codex's agent [home] with the agent home as its
 * `CODEX_HOME` and [temp] as its `TMPDIR`, the basic names of [hostEnv] beside them. The profile is the agent home's
 * ([Profiles.agentHome]) with the sign in's needs ([CodexAgentHome.signInNeeds]): never more reach than an agent, the
 * home folder closed but the agent home and the files of [codex], `lsopen`, `appleevent-send` and `job-creation` refused,
 * so the owner opens the printed address by hand, and of the agent home only the login, its locks and Codex's temporary
 * file writable. Throws when the profile cannot be built, or opens more than those because one of them is a link
 * ([CodexAgentHome.checkProfile]).
 */
fun codexSignIn(
    home: CodexAgentHome,
    codex: Path,
    deviceAuth: Boolean,
    paths: HostPaths,
    loopHome: Path,
    temp: Path,
    hostEnv: Map<String, String>,
): Pair<SandboxCommand, SandboxProfile> {
    val real = runCatching { codex.toRealPath() }.getOrDefault(codex)
    // Codex installed with npm is a script whose package holds the native binary it runs: the package is readable too.
    val files = listOfNotNull(codex, real, npmPackage(real)).distinct()
    val profile =
        Profiles
            .agentHome(SandboxConfig(SEATBELT, readHome = files), DenyList(), home.signInNeeds(), loopHome, temp, paths)
            .getOrElse { throw IllegalStateException("cannot build the profile of the sign in: ${it.sentence()}", it) }
    // The core resolves each state file to its real path: a link an agent put at the login would open its target.
    home.checkProfile(profile, home.signInNeeds())
    val env =
        CODEX_SIGN_IN_NAMES.mapNotNull { name -> hostEnv[name]?.let { name to it } }.toMap() +
            mapOf(CodexSandbox.CODEX_HOME to home.root.toString(), "TMPDIR" to temp.toString())
    val argv = listOf(real.toString(), "login") + listOfNotNull(DEVICE_AUTH.takeIf { deviceAuth })
    return SandboxCommand(argv, home.root, env) to profile
}

/** The npm package [file] is in, `node_modules/<name>` or `node_modules/@<scope>/<name>`; null when it is in none. */
private fun npmPackage(file: Path): Path? =
    generateSequence(file.parent) { it.parent }.firstOrNull { folder ->
        val parent = folder.parent ?: return@firstOrNull false
        parent.fileName?.toString() == NODE_MODULES ||
            (parent.fileName?.toString()?.startsWith("@") == true && parent.parent?.fileName?.toString() == NODE_MODULES)
    }

private const val NODE_MODULES = "node_modules"
private const val DEVICE_AUTH = "--device-auth"
private val CODEX_SIGN_IN_NAMES = listOf("PATH", "HOME", "USER", "LOGNAME", "LANG", "LC_ALL", "TERM", "SHELL")

/**
 * `loop sign-in codex` (m5-21, the owner's decision of 2026-12-04): makes Codex's agent home under `LOOP_HOME` when
 * missing, mode 0700, rewrites its `config.toml` first, the login kept in its file, removes the links a process put at
 * the login or beside it ([CodexAgentHome.removeLinks]), excludes it from Time Machine, then
 * runs `codex login` there inside the Seatbelt sandbox ([codexSignIn]), never with more reach than an agent. The browser
 * sign in is the owner's: Codex listens on `localhost:1455` for the browser's answer, which the profile's loopback rule
 * allows; `--device-auth` signs in with a code instead. Loop reads nothing of the login, and requires it a regular file
 * after the sign in, never a link. It refuses to run without the
 * Seatbelt sandbox, off macOS for example, and exits with the code of `codex login`.
 */
class SignInCodexCommand(
    private val host: Host,
) : GuardedCommand("codex", host) {
    private val command by option(
        "--command",
        help = "The Codex command to sign in with, default codex, looked up on PATH",
    ).default(CODEX_COMMAND)

    private val deviceAuth by option(
        DEVICE_AUTH,
        help = "Sign in with a device code instead of the browser's answer on localhost:1455",
    ).flag()

    private val showDenials by option(
        "--show-denials",
        help = "Print sandbox denials even when sign in succeeds",
    ).flag()

    private val status by option(
        "--status",
        help = "Check whether a login file is present without starting sign in (presence only; ignores other options)",
    ).flag()

    override fun help(context: Context): String = "Sign Codex into its agent home, a login of its own for its runs in the sandbox"

    override fun body(scope: RedactorScope) {
        val home = CodexAgentHome.of(host.loopHome)
        if (status) {
            if (!home.hasLoginFile()) {
                echo("Codex is not signed in. Run `${CodexAgentHome.SIGN_IN_COMMAND}`.")
                throw ProgramResult(1)
            }
            val saved = runCatching { Files.getLastModifiedTime(home.login, LinkOption.NOFOLLOW_LINKS).toInstant() }.getOrNull()
            echo("Codex is signed in in ${home.login}${saved?.let { " (saved $it)" }.orEmpty()}.")
            return
        }
        val provider =
            host.sandboxPlugins.getOrElse { fail("cannot find the sandbox plugins: ${it.sentence()}") }.provider(SEATBELT)
                ?: fail("the sign in runs only inside the $SEATBELT sandbox, which no sandbox plugin of this host serves")
        val codex =
            resolveCommand(command, host.rawEnv)?.let { Path.of(it) } ?: fail("cannot find $command, install Codex or pass --command")
        val paths =
            host.resolveHostPaths().getOrElse {
                fail("cannot read the paths of this machine: ${it.sentence()}")
            }
        echo("Preparing Codex agent home...")
        runCatching { home.writeConfig() }.onFailure { fail("cannot write the config of the agent home ${home.root}: ${it.sentence()}") }
        // A process of an agent or a reviewer can put a link at the login or the files beside it: removed, never followed.
        runCatching { home.removeLinks() }
            .onSuccess { removed -> removed.forEach { echo("Removed the link $it in the agent home, which Loop never follows.") } }
            .onFailure { fail("cannot remove the links of the agent home ${home.root}: ${it.sentence()}") }
        host.excludeCodexHomeFromBackup(home).onFailure {
            fail("cannot exclude the agent home ${home.root} from Time Machine: ${it.sentence()}")
        }
        if (home.hasLoginFile()) {
            echo("Codex is already signed in; signing in again.")
        }
        val temp = Files.createTempDirectory(paths.userTemp, CODEX_TEMP_PREFIX)
        try {
            val (signIn, profile) =
                runCatching { codexSignIn(home, codex, deviceAuth, paths, host.loopHome, temp, host.rawEnv) }
                    .getOrElse { fail(it.message.orEmpty()) }
            echo("Signing Codex into its agent home ${home.root}. Open the address it prints in your browser by hand.")
            val wrapped = provider.create().wrap(signIn, profile)
            try {
                val code = runOnTerminal(wrapped, home.root)
                if (code != 0) {
                    reportSignInDenials(wrapped, CODEX_SIGN_IN_PREFIX) { echo(redact(it), err = true) }
                    echo(redact("$CODEX_SIGN_IN_PREFIX: codex login exited with $code."), err = true)
                    throw ProgramResult(code)
                }
                val hasLogin = home.hasLoginFile()
                if (showDenials || !hasLogin) {
                    reportSignInDenials(wrapped, CODEX_SIGN_IN_PREFIX) { echo(redact(it), err = true) }
                }
                if (!hasLogin) fail("codex login ended, but the agent home ${home.root} holds no login file at ${home.login}")
                echo("Codex is signed in in ${home.login}.")
                if (!showDenials) {
                    echo("Sandbox denials were not read; run with --show-denials to list them.")
                }
            } finally {
                wrapped.release()
            }
        } finally {
            // Never through a link: the sign in wrote the folder.
            removeSignInTemp(temp)
        }
    }

    private fun fail(message: String): Nothing = throw StartupFailure(message)

    private companion object {
        const val CODEX_COMMAND = "codex"
        const val CODEX_TEMP_PREFIX = "codex-sign-in-"
    }
}
