package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import loop.core.workflow.KeychainKeys
import loop.tracker.github.GitHubAppManifest
import loop.tracker.github.GitHubTrackerSettings
import loop.tracker.github.GitHubTransport
import loop.tracker.github.JdkGitHubTransport
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** `loop github-app <subcommand>` (op-07): the GitHub App Loop posts as. */
class GitHubAppCommand(
    host: Host,
) : CliktCommand(name = "github-app") {
    init {
        subcommands(GitHubAppCreateCommand(host))
    }

    override fun help(context: Context): String = "Make the GitHub App Loop posts its comments and pull requests as"

    override fun run() = Unit
}

/**
 * `loop github-app create` (op-07): makes the user's own GitHub App through GitHub's manifest flow, stores its private
 * key and says what to write in `WORKFLOW.md`. The browser opens a page on this machine ([ManifestCallback]), which
 * posts Loop's manifest to GitHub; the user checks the name and clicks Create; GitHub sends the browser back with a
 * code, which Loop trades for the App and its key, then sends the browser on to install the App.
 *
 * The App is made where its repository is, since a private App installs only on the account that owns it: in the
 * organization that owns `tracker.provider.repo`, or under the signed in account for a person's repository. The checks
 * and the storage of the key are in [GitHubAppSetup], shared with `loop init`.
 */
class GitHubAppCreateCommand(
    private val host: Host,
    private val transport: GitHubTransport = JdkGitHubTransport(),
    private val browse: (String) -> Boolean = ::openInBrowser,
    private val timeout: Duration = DEFAULT_TIMEOUT,
) : GuardedCommand("create", host) {
    private val org by option("--org", help = "The organization to make the App in, the owner of the workflow's repository by default")

    private val name by option("--name", help = "The name of the App, loop-<owner> by default, at most 34 characters")

    private val port by option("--port", help = "The port of the page on this machine, any free one by default").int().default(0)

    private val noBrowser by option("--no-browser", help = "Print the link instead of opening the browser").flag()

    private val force by option("--force", help = "Make another App when the workflow already names one").flag()

    private val workflow by argument(
        name = "path-to-WORKFLOW.md",
        help = "The workflow whose repository the App is for, ./WORKFLOW.md when present by default",
    ).optional()

    override fun help(context: Context): String = "Make your own GitHub App for Loop on GitHub, and store its private key"

    override fun body(scope: RedactorScope) {
        val read = readWorkflow()
        val scalars = read?.second.orEmpty()
        val path = read?.first
        val providers = WorkflowGitHubApps.providers(scalars)
        providers.forEach { provider ->
            scalars["$provider.$API_URL"]?.let { apiUrl ->
                val address = runCatching { URI(apiUrl.trim().trimEnd('/')) }.getOrNull()
                if (address != GitHubTrackerSettings.DEFAULT_API_URL) {
                    fail(
                        "$path sets $provider.$API_URL to $apiUrl, and this command makes Apps on github.com only. " +
                            "Register the App on your GitHub Enterprise server by hand",
                    )
                }
            }
            scalars["$provider.$CLIENT_ID"]?.let { id ->
                if (!force) fail("$path already names the GitHub App $id at $provider.$CLIENT_ID. Pass --force to make another one")
            }
        }
        val repos = providers.mapNotNull { provider -> scalars["$provider.$REPO"]?.trim()?.let { provider to it } }
        val owners =
            repos.map { (provider, repo) ->
                REPO_SHAPE.matchEntire(repo)?.groupValues?.get(1) ?: fail("$path sets $provider.$REPO to \"$repo\", not owner/name")
            }
        if (owners.distinctBy { it.lowercase() }.size > 1) {
            fail(
                "$path has GitHub trackers of ${owners.distinct().joinToString(" and ")}, and a private App installs only on its " +
                    "owner's account. Give this command a workflow whose trackers belong to one owner",
            )
        }
        val repo =
            repos
                .map { it.second }
                .distinct()
                .joinToString(" and ")
                .ifEmpty { null }
        val provider = repos.firstOrNull()?.first ?: providers.firstOrNull() ?: WorkflowGitHubApps.PROVIDER
        val page = Page(terminal, host.rawEnv, ::redact, prompt = { echo(it, trailingNewline = false) }) { echo(it) }
        page.header("loop github-app create", repo ?: host.workingDir.fileName?.toString())
        val setup = GitHubAppSetup(host, transport, browse, timeout, scope, page) { page.above { echo(it, err = true) } }
        val made =
            try {
                setup.create(GitHubAppRequest(owners.firstOrNull(), org, name, port, noBrowser))
            } catch (e: GitHubAppFailure) {
                fail(e.sentence)
            }
        report(page, made, path, scalars, repo, provider)
    }

    private fun report(
        page: Page,
        made: MadeGitHubApp,
        path: Path?,
        scalars: Map<String, String>,
        repo: String?,
        provider: String,
    ) {
        val app = made.app
        page.done("Made the GitHub App ${app.name}, owned by ${app.owner}: ${app.htmlUrl}")
        when (val stored = made.local.stored) {
            is StoredKey.InKeychain ->
                page.say(
                    "Stored its private key in Loop's keychain file ${host.keychain.file} as ${stored.service}.",
                )
            is StoredKey.InFile -> {
                page.say("Saved its private key to ${stored.file}, which only you can read. Give it to Loop with:")
                page.copy("  ${GitHubAppSetup.exportLine(stored.file)}")
            }
        }
        val install = GitHubAppManifest.installUrl(app.slug)
        page.say("Your browser went on to install it. If it did not, install it on ${repo ?: "your repository"} at $install")
        page.gap()
        page.title("What to write in WORKFLOW.md")
        page.say("Then write these lines in WORKFLOW.md, under $provider:")
        page.copy("  app_client_id: ${app.clientId}", "  app_private_key: ${made.local.stored.reference}")
        page.say("and list the GitHub logins whose comments count under channel, as Loop needs them to post as the App:")
        // Under a person's account the App's owner is the one who made it, the operator.
        page.copy("  approvers: [${if (made.local.inOrganization) "your-login" else app.owner}]")
        if (path != null) {
            if (scalars.containsKey("$provider.$TOKEN")) {
                page.warn("$path still sets $provider.$TOKEN. Remove it: a tracker posts with a token or as an App, not both.")
            }
            if (scalars.keys.none { it == APPROVERS || it.startsWith("$APPROVERS[") }) page.warn("$path has no $APPROVERS yet.")
        }
    }

    /** The workflow and its scalars by key, null when none was given and the working folder has none. */
    private fun readWorkflow(): Pair<Path, Map<String, String>>? {
        val path =
            workflow?.let { host.workingDir.resolve(it).normalize() }
                ?: host.workingDir.resolve("WORKFLOW.md").takeIf { Files.isRegularFile(it) }
                ?: return null
        val text =
            try {
                Files.readString(path)
            } catch (e: IOException) {
                fail("cannot read $path: ${e.sentence()}")
            }
        val scalars = KeychainKeys.scalars(text).getOrElse { fail("cannot read the keys of $path, ${it.sentence()}") }
        return path to scalars
    }

    private fun fail(sentence: String): Nothing {
        echo(redact("loop github-app create: $sentence."), err = true)
        throw ProgramResult(EXIT_STARTUP)
    }

    companion object {
        /** How long Loop waits for GitHub to send the browser back. GitHub's code works for an hour. */
        val DEFAULT_TIMEOUT: Duration = 10.minutes

        private const val REPO = "repo"
        private const val API_URL = "api_url"
        private const val CLIENT_ID = "app_client_id"
        private const val TOKEN = "token"
        private const val APPROVERS = "channel.approvers"
        private val REPO_SHAPE = Regex("""([A-Za-z0-9][A-Za-z0-9-]*)/[A-Za-z0-9._-]+""")
    }
}

/** Opens [link] with `open` on macOS or `xdg-open` elsewhere: true when it started and finished well in a few seconds. */
internal fun openInBrowser(link: String): Boolean {
    val opener = if (System.getProperty("os.name").orEmpty().startsWith("Mac")) "open" else "xdg-open"
    return try {
        val process =
            ProcessBuilder(opener, link)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
        process.waitFor(OPEN_WAIT_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0
    } catch (e: IOException) {
        false
    }
}

private const val OPEN_WAIT_SECONDS = 5L
