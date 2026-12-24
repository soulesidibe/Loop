package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.versionOption
import loop.api.Redactor
import loop.core.secrets.KeychainSecrets
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.system.exitProcess

class LoopCommand(
    host: Host = Host.current(),
) : CliktCommand(name = "loop") {
    init {
        subcommands(
            RunCommand(host),
            StopCommand(host),
            DrainCommand(host),
            StatusCommand(host),
            TraceCommand(host),
            ShowCommand(host),
            LogCommand(host),
            ResumeCommand(host),
            ApproveCommand(host),
            DenyCommand(host),
            AnswerCommand(host),
            SendBackCommand(host),
            ReportCommand(host),
            QueryCommand(host),
            ReplayCommand(host),
            GuardCommand(host),
            ToolCommand(host),
            OperatorCommand(host),
            InstallCommand(host),
            SignInCommand(host),
            KeychainCommand(host),
            GitHubAppCommand(host),
            DoctorCommand(host),
            InitCommand(host),
        )
        versionOption(host.loopVersion, help = "Print the version of this build and exit", message = { "loop $it" })
    }

    override fun help(context: Context): String =
        "Loop runs coding agents on your issues, verifies the result, and delivers only what passes"

    override fun run() = Unit
}

/** `loop tool <subcommand>`: commands an agent calls from inside an attempt. */
class ToolCommand(
    host: Host,
) : CliktCommand(name = "tool") {
    init {
        subcommands(ToolMoveCommand(host), ToolCommentCommand(host), ToolMcpCommand(host), ToolRunUiTestsCommand(host))
    }

    override fun help(context: Context): String = "Commands for the agent process of an attempt"

    override fun run() = Unit
}

/** Usage errors exit 2 for every command (plan U2), instead of Clikt's default 1. */
const val EXIT_USAGE: Int = 2

fun main(args: Array<String>) {
    configureJnaTempDir(System.getenv())
    val keychain = Host.keychain()
    runMain(args, System.getenv(), ::exitProcess, System.err::println, keychain = keychain) { LoopCommand(Host.current(keychain)) }
}

/**
 * [main] with its machine seams: the [env], [exit] and [err]. The command is built inside the try, so a
 * failure of [Host] or of a command's construction is covered too. Anything a command did not handle
 * (m1-26) leaves as one redacted line and exit 1. [GuardedCommand] reports the failures of a running
 * leaf command with its own redactor; this fallback only knows the Anthropic keys, the token patterns
 * and the tracker secrets of a best effort read of `LOOP_WORKFLOW` or `./WORKFLOW.md`. Inside an attempt
 * (`LOOP_TOOL_CONFIG` set) it reads no workflow: the Anthropic keys and the token patterns only. m5-13: it also learns
 * every value [keychain], the host's reader, already read, and never runs `security` itself.
 */
internal fun runMain(
    args: Array<String>,
    env: Map<String, String>,
    exit: (Int) -> Unit,
    err: (String) -> Unit,
    workingDir: Path = Path("").toAbsolutePath().normalize(),
    keychain: KeychainSecrets = KeychainSecrets(env = env),
    build: () -> CliktCommand,
) {
    try {
        val command = build()
        try {
            command.parse(args)
        } catch (e: CliktError) {
            command.echoFormattedHelp(e)
            exit(if (e is UsageError) EXIT_USAGE else e.statusCode)
        }
    } catch (e: Exception) {
        // A malformed LOOP_WORKFLOW must not hide the original error: fall back to the redactor without the workflow token.
        // Inside an attempt (LOOP_TOOL_CONFIG set, m1-23) no credential is reachable and no workflow is read.
        val redactor =
            if (!env["LOOP_TOOL_CONFIG"].isNullOrBlank()) {
                fallbackRedactor(env, keychain)
            } else {
                workflowRedactor(env, workingDir, keychain)
            }
        err("${commandPathOf(args)}: internal error: ${redactor.redact(e.sentence())}")
        exit(EXIT_INTERNAL_ERROR)
    }
}

/**
 * The fallback redactor of a best effort read of `LOOP_WORKFLOW` or `./WORKFLOW.md`, else the plain fallback, with the
 * values [keychain] already read either way.
 */
private fun workflowRedactor(
    env: Map<String, String>,
    workingDir: Path,
    keychain: KeychainSecrets,
): Redactor =
    runCatching {
        val path = workingDir.resolve(env["LOOP_WORKFLOW"]?.takeIf { it.isNotBlank() } ?: DEFAULT_WORKFLOW)
        val home = Path(env["HOME"]?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"))
        startupRedactor(path, workflowLoader(env, home, deferSecrets = true, keychain = keychain), env)
            .apply { learn(keychainSecrets(keychain)) }
    }.getOrElse { fallbackRedactor(env, keychain) }

/** `loop` followed by the leading subcommand names of [args], for an error that happens before a command is known. */
internal fun commandPathOf(args: Array<String>): String {
    val first = args.firstOrNull()?.takeIf { it in SUBCOMMAND_NAMES } ?: return "loop"
    // Only `tool`, `operator`, `sign-in`, `keychain`, `github-app` and `guard` have subcommands: `loop trace run` is `loop trace`, `loop move` is `loop`.
    val second =
        args.getOrNull(1)?.takeIf {
            (first == "tool" && it in TOOL_SUBCOMMANDS) ||
                (first == "operator" && it in OPERATOR_SUBCOMMANDS) ||
                (first == "sign-in" && it in SIGN_IN_SUBCOMMANDS) ||
                (first == "keychain" && it in KEYCHAIN_SUBCOMMANDS) ||
                (first == "github-app" && it in GITHUB_APP_SUBCOMMANDS) ||
                (first == "guard" && it in GUARD_SUBCOMMANDS)
        }
    return listOfNotNull("loop", first, second).joinToString(" ")
}

internal val SUBCOMMAND_NAMES =
    setOf(
        "run",
        "stop",
        "drain",
        "status",
        "trace",
        "show",
        "log",
        "resume",
        "approve",
        "deny",
        "answer",
        "send-back",
        "report",
        "query",
        "replay",
        "guard",
        "tool",
        "operator",
        "install",
        "sign-in",
        "keychain",
        "github-app",
        "doctor",
        "init",
    )

internal val TOOL_SUBCOMMANDS = setOf("move", "comment", "mcp", "run-ui-tests")

internal val OPERATOR_SUBCOMMANDS = setOf("mcp")

internal val SIGN_IN_SUBCOMMANDS = setOf("claude-code", "codex", "agy")

internal val KEYCHAIN_SUBCOMMANDS = setOf("init", "set", "list", "remove")

internal val GITHUB_APP_SUBCOMMANDS = setOf("create")

internal val GUARD_SUBCOMMANDS = setOf("replay")

private const val DEFAULT_WORKFLOW = "WORKFLOW.md"
