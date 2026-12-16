package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import kotlinx.coroutines.runBlocking
import loop.api.Redactor
import loop.api.SecretRedactor
import loop.api.TrackerError
import loop.core.secrets.KeychainReference
import loop.core.workflow.KeychainKeys
import loop.tracker.github.CreatedApp
import loop.tracker.github.GitHubAppManifest
import loop.tracker.github.GitHubTrackerSettings
import loop.tracker.github.GitHubTransport
import loop.tracker.github.JdkGitHubTransport
import java.io.IOException
import java.net.BindException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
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
 * Before the browser opens, everything that could lose the key is checked: GitHub gives it once. The App is made
 * where its repository is, since a private App installs only on the account that owns it: in the organization that
 * owns `tracker.provider.repo`, or under the signed in account for a person's repository. The App Loop keeps must have
 * that owner, when known, and the permissions Loop asked for; any other is refused, so a page that leads the browser to
 * the callback with the code of someone else's App gains nothing. The key goes to Loop's keychain file on macOS, or
 * to a file only its owner reads, under `LOOP_HOME/github-apps`, elsewhere or when the keychain cannot take it.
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
        scalars[API_URL]?.let { apiUrl ->
            if (URI(apiUrl.trim().trimEnd('/')) != GitHubTrackerSettings.DEFAULT_API_URL) {
                fail(
                    "$path sets $API_URL to $apiUrl, and this command makes Apps on github.com only. " +
                        "Register the App on your GitHub Enterprise server by hand",
                )
            }
        }
        scalars[CLIENT_ID]?.let { id ->
            if (!force) fail("$path already names the GitHub App $id at $CLIENT_ID. Pass --force to make another one")
        }
        val repo = scalars[REPO]?.trim()
        val owner = repo?.let { REPO_SHAPE.matchEntire(it)?.groupValues?.get(1) ?: fail("$path sets $REPO to \"$it\", not owner/name") }
        val madeIn = org(owner)
        val appName =
            name?.trim()?.also { written -> GitHubAppManifest.nameProblem(written)?.let { fail(it) } }
                ?: (madeIn ?: owner)?.let(GitHubAppManifest::defaultName)
        val keychain = keychainReady()
        val callback =
            try {
                ManifestCallback.open(port)
            } catch (e: BindException) {
                fail("port $port on ${ManifestCallback.HOST} is in use, pass another --port")
            }
        callback.use { page ->
            val form =
                ManifestCallback.formPage(
                    GitHubAppManifest.formUrl(madeIn, page.state),
                    GitHubAppManifest.manifest(appName, page.callbackUrl),
                )
            tellWhereToGo(page)
            var outcome: Outcome? = null
            val answer =
                page.await(timeout, form) { code ->
                    learn(scope, CODE_NAME, code)
                    val made = make(scope, code, madeIn ?: owner, keychain)
                    outcome = made
                    when (made) {
                        is Outcome.Made -> ManifestCallback.Answer.Redirect(GitHubAppManifest.installUrl(made.app.slug))
                        is Outcome.Refused -> ManifestCallback.Answer.Failed("Loop did not keep the App: ${made.sentence}.")
                    }
                }
            when (val done = outcome) {
                null ->
                    if (answer == null) {
                        fail(
                            "GitHub did not come back within ${timeout.inWholeMinutes} minutes. If you made the App, delete it at " +
                                "${GitHubAppManifest.settingsUrl(madeIn)}, then run this command again",
                        )
                    }
                is Outcome.Refused -> fail(done.sentence)
                is Outcome.Made -> report(done, path, scalars, repo, inOrg = madeIn != null)
            }
        }
    }

    /** The organization to make the App in, null for the signed in account. */
    private fun org(owner: String?): String? {
        val given = org?.trim()
        if (given != null) {
            if (owner != null && !given.equals(owner, ignoreCase = true)) {
                fail(
                    "--org is $given, but the repository of the workflow belongs to $owner. A private App installs only on its owner's account",
                )
            }
            return given
        }
        owner ?: return null
        val kind =
            try {
                runBlocking { GitHubAppManifest.ownerKind(owner, transport) }
            } catch (e: TrackerError) {
                fail("cannot tell whether $owner is an organization: ${e.sentence()}. Pass --org $owner when it is one")
            }
        if (kind != GitHubAppManifest.OwnerKind.Organization) return null
        echo("$owner is an organization, so the App is made in it. Its owners must let you make Apps there.")
        return owner
    }

    /** True when the key goes to Loop's keychain file, checked now, before GitHub gives the key. */
    private fun keychainReady(): Boolean {
        if (!InitCommand.isMac(host)) return false
        val worst = SERVICE_PREFIX + "x".repeat(GitHubAppManifest.MAX_NAME)
        if (!host.keychain.fits(worst, WORST_KEY_BYTES)) {
            echo("Loop's keychain file ${host.keychain.file} has too long a path for an App key, so the key goes to a file.")
            return false
        }
        host.keychain.create().getOrElse { fail("Loop's keychain file cannot take the App's key: ${it.sentence()}") }
        return true
    }

    private fun tellWhereToGo(page: ManifestCallback) {
        val overSsh = host.rawEnv["SSH_CONNECTION"] != null
        when {
            overSsh -> {
                echo("This is an SSH session, so open the page from your own computer. Forward its port first:")
                echo("  ssh -L ${page.port}:${ManifestCallback.HOST}:${page.port} <this machine>")
                echo("Then open ${page.link} in your browser.")
            }
            !noBrowser && browse(page.link) -> echo("Opened ${page.link} in your browser. Check the name and click Create GitHub App.")
            else -> echo("Open ${page.link} in your browser, check the name and click Create GitHub App.")
        }
        echo("Loop waits up to ${timeout.inWholeMinutes} minutes.")
    }

    /** Trades [code] for the App, checks it is the one Loop asked for, and stores its key. */
    private fun make(
        scope: RedactorScope,
        code: String,
        owner: String?,
        keychain: Boolean,
    ): Outcome {
        val app =
            try {
                runBlocking { GitHubAppManifest.convert(code, transport) }
            } catch (e: TrackerError) {
                return Outcome.Refused("GitHub did not give the App: ${e.sentence()}")
            }
        learn(scope, KEY_NAME, app.pem)
        val problems = GitHubAppManifest.problems(app, owner)
        if (problems.isNotEmpty()) {
            return Outcome.Refused(
                "the App ${app.name} at ${app.htmlUrl} is not the one Loop asked for: ${problems.joinToString("; ")}. " +
                    "Its key was not stored. If you made it, delete it there",
            )
        }
        return Outcome.Made(app, store(app, keychain))
    }

    /** Stores the key of [app]: in Loop's keychain file when [keychain], else, or when that fails, in a file. */
    private fun store(
        app: CreatedApp,
        keychain: Boolean,
    ): Stored {
        val service = SERVICE_PREFIX + app.slug
        if (keychain) {
            val stored = host.keychain.store(service, app.pem)
            if (stored.isSuccess) return Stored.InKeychain(service)
            echo("Loop's keychain file did not take the key, ${stored.exceptionOrNull()?.sentence()}, so it goes to a file.", err = true)
        }
        return Stored.InFile(writeKeyFile(app))
    }

    /** Writes the key of [app] on one line to a new file of `LOOP_HOME/github-apps`, mode 0600, in a folder of mode 0700. */
    private fun writeKeyFile(app: CreatedApp): Path {
        val folder = host.loopHome.resolve(KEY_FOLDER)
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FOLDER_MODE)))
        }
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(FOLDER_MODE))
        val bytes = (app.pem + "\n").toByteArray(Charsets.US_ASCII)
        for (n in 1..MAX_KEY_FILES) {
            val file = folder.resolve(if (n == 1) "${app.slug}.pem" else "${app.slug}-$n.pem")
            try {
                Files
                    .newByteChannel(
                        file,
                        setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FILE_MODE)),
                    ).use { it.write(ByteBuffer.wrap(bytes)) }
                return file
            } catch (e: FileAlreadyExistsException) {
                continue
            }
        }
        throw IOException("$folder holds $MAX_KEY_FILES key files of ${app.slug} already")
    }

    private fun report(
        made: Outcome.Made,
        path: Path?,
        scalars: Map<String, String>,
        repo: String?,
        inOrg: Boolean,
    ) {
        val app = made.app
        echo("Made the GitHub App ${app.name}, owned by ${app.owner}: ${app.htmlUrl}")
        val value =
            when (val stored = made.stored) {
                is Stored.InKeychain -> {
                    echo("Stored its private key in Loop's keychain file ${host.keychain.file} as ${stored.service}.")
                    KeychainReference.PREFIX + stored.service
                }
                is Stored.InFile -> {
                    echo("Saved its private key to ${stored.file}, which only you can read. Give it to Loop with:")
                    echo("  export $KEY_VARIABLE=\"$(cat ${stored.file})\"")
                    "$$KEY_VARIABLE"
                }
            }
        val install = GitHubAppManifest.installUrl(app.slug)
        echo("Your browser went on to install it. If it did not, install it on ${repo ?: "your repository"} at $install")
        echo("")
        echo("Then write these lines in WORKFLOW.md, under tracker.provider:")
        echo("  app_client_id: ${app.clientId}")
        echo("  app_private_key: $value")
        echo("and list the GitHub logins whose comments count under channel, as Loop needs them to post as the App:")
        // Under a person's account the App's owner is the one who made it, the operator.
        echo("  approvers: [${if (inOrg) "your-login" else app.owner}]")
        if (path != null) {
            if (scalars.containsKey(TOKEN)) echo("$path still sets $TOKEN. Remove it: a tracker posts with a token or as an App, not both.")
            if (scalars.keys.none { it == APPROVERS || it.startsWith("$APPROVERS[") }) echo("$path has no $APPROVERS yet.")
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

    private fun learn(
        scope: RedactorScope,
        name: String,
        value: String,
    ) {
        val learned = SecretRedactor().apply { learn(mapOf(name to value)) }
        val before = scope.redactor
        scope.redactor = Redactor { text -> before.redact(learned.redact(text)) }
    }

    private fun fail(sentence: String): Nothing {
        echo(redact("loop github-app create: $sentence."), err = true)
        throw ProgramResult(EXIT_STARTUP)
    }

    private sealed interface Outcome {
        class Made(
            val app: CreatedApp,
            val stored: Stored,
        ) : Outcome

        class Refused(
            val sentence: String,
        ) : Outcome
    }

    private sealed interface Stored {
        class InKeychain(
            val service: String,
        ) : Stored

        class InFile(
            val file: Path,
        ) : Stored
    }

    companion object {
        /** How long Loop waits for GitHub to send the browser back. GitHub's code works for an hour. */
        val DEFAULT_TIMEOUT: Duration = 10.minutes

        /** The keychain service of an App's key is this and its slug. */
        const val SERVICE_PREFIX: String = "github-app-"

        /** The variable the file key is given to Loop with, where there is no keychain. */
        const val KEY_VARIABLE: String = "LOOP_GITHUB_APP_KEY"

        /** The folder of `LOOP_HOME` the key files go to. */
        const val KEY_FOLDER: String = "github-apps"

        /** The longest key on one line Loop plans for: GitHub's 2048 bit keys take about 1,600 bytes. */
        private const val WORST_KEY_BYTES = 1700

        private const val MAX_KEY_FILES = 100
        private const val FOLDER_MODE = "rwx------"
        private const val FILE_MODE = "rw-------"
        private const val CODE_NAME = "GITHUB_APP_CODE"
        private const val KEY_NAME = "GITHUB_APP_KEY"

        private const val REPO = "tracker.provider.repo"
        private const val API_URL = "tracker.provider.api_url"
        private const val CLIENT_ID = "tracker.provider.app_client_id"
        private const val TOKEN = "tracker.provider.token"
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
