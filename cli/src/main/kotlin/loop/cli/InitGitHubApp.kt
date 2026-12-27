package loop.cli

import loop.api.TrackerError
import loop.core.secrets.KeychainReference
import loop.tracker.github.GitHubAppManifest
import loop.tracker.github.GitHubTransport
import loop.tracker.github.JdkGitHubTransport
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The wait for the user who installs the App on GitHub. */
private object WaitForInstallation : LiveStep {
    override val text = "Waiting for the installation"
    override val slow = "press Enter to go on without it"
}

/** What `loop init` reaches outside this process to set up a GitHub App; tests give fakes. */
class GitHubAppTools(
    internal val transport: GitHubTransport = JdkGitHubTransport(),
    internal val browse: (String) -> Boolean = ::openInBrowser,
    /** How long Loop waits for the user to create the App. */
    internal val timeout: Duration = GitHubAppCreateCommand.DEFAULT_TIMEOUT,
    /** How long Loop waits for the user to install the App, and how often it asks GitHub. */
    internal val installTimeout: Duration = 2.minutes,
    internal val installEvery: Duration = 3.seconds,
    /** Whether the user pressed Return since the last call, read without a wait. */
    internal val returnPressed: () -> Boolean = {
        (System.`in`.available() > 0).also { if (it) InitCommand.dropPending(System.`in`) }
    },
    /** The GitHub login that `gh` is signed in with, or null. */
    internal val login: (Host) -> String? = ::ghLogin,
)

/** Loop-641: the GitHub App that the starter `WORKFLOW.md` posts as. */
internal class StarterApp(
    val clientId: String,
    /** The value of `app_private_key`, a reference and never the key. */
    val privateKey: String,
    val approvers: List<String>,
    /** The file that holds the key, when the user must give it to Loop in a variable. */
    val keyFile: Path? = null,
    /** The page that installs the App, when it is not known to be installed on the repository. */
    val installUrl: String? = null,
)

/**
 * Loop-641: the question of `loop init` on GitHub notifications, asked last, for the `github` tracker at a terminal: Loop
 * posts as a GitHub App of the user, so that GitHub notifies the user, or with the user's token. A null [StarterApp] is
 * the token. No failure ends `loop init`: the user tries again or goes on with the token.
 */
internal class InitGitHubApp(
    private val host: Host,
    private val tools: GitHubAppTools,
    private val setup: GitHubAppSetup,
    private val noBrowser: Boolean,
    /** `owner/name` of the repository. */
    private val repo: String,
    /** The App of the file that `--force` replaces, when it is of the same owner. */
    private val old: WorkflowGitHubApp?,
    private val terminal: Terminal,
) {
    /** The terminal of `loop init`. */
    interface Terminal {
        val page: Page

        /** Prints [question] with its [default] and gives the typed line, trimmed, null at the end of the input. */
        fun ask(
            question: String,
            default: String? = null,
        ): String?

        /** Forgets what was typed before now. */
        fun dropTypedAhead()
    }

    private val page = terminal.page
    private val owner = repo.substringBefore('/')

    /** The App of [old] when the new file can name it as it is. A `keychain:` reference means nothing off macOS. */
    private val kept: WorkflowGitHubApp? =
        old?.takeIf { it.reference != null && (InitCommand.isMac(host) || KeychainReference.serviceOf(it.reference) == null) }

    /** With `--no-github-app`. */
    fun refused(): StarterApp? {
        page.say("Loop posts with your token, because of --no-github-app, so GitHub does not notify you of what Loop writes.")
        if (old?.literalKey == true) page.warn("${notKept()}.")
        if (old != null) page.say("The GitHub App ${old.clientId} stays on GitHub.")
        return null
    }

    /** With `--yes` or with no terminal: the App of the file before, else the token. */
    fun unasked(): StarterApp? {
        val app = kept?.let { keep(it, it.approvers.ifEmpty { listOfNotNull(personOf(it)) }) }
        if (app != null) return app
        when {
            old == null ->
                page.say(
                    "GitHub does not notify you of what Loop writes with your token. To change this, run loop init --force at a " +
                        "terminal and take the GitHub App at the last question.",
                )
            kept != null -> tokenInstead("Loop cannot tell which GitHub login to notify")
            else -> tokenInstead(notKept())
        }
        return null
    }

    fun ask(): StarterApp? {
        page.text(text(), titled = true)
        terminal.dropTypedAhead()
        while (true) {
            when (terminal.ask(QUESTION, "yes")?.lowercase()) {
                null -> {
                    page.warn("No answer.")
                    return unasked()
                }
                "", "yes", "y" -> return if (kept != null) keepAsked(kept) else make()
                "no", "n" -> {
                    page.say("Loop posts with your token, so GitHub does not notify you of what Loop writes.")
                    return null
                }
                "existing" -> return existing()
                else -> page.again("Answer yes, no or existing.")
            }
        }
    }

    private fun text(): List<String> {
        val commands =
            if (InitCommand.isMac(host)) ", and runs the command of each acceptance criterion that they write" else ""
        val yes =
            when {
                kept != null -> "yes keeps the GitHub App ${kept.clientId} of the ${InitCommand.WORKFLOW} before."
                else -> "yes makes the App now. Loop shows you the steps first, and opens GitHub only when you press Enter."
            }
        return listOfNotNull(
            "Notifications: GitHub does not notify you of your own comments, and with your token Loop writes in your name.",
            "With a GitHub App of your own, Loop writes as a bot, and GitHub notifies you when an issue needs you.",
            "Loop then trusts the issues and the comments of each person it notifies$commands.",
            old?.takeIf { kept == null }?.let { "${notKept()}." },
            old?.takeIf { kept != null && !setup.hasKey(it.clientId, it.reference.orEmpty()) }?.let {
                "Loop cannot find the key of the GitHub App ${it.clientId} here. Answer existing to give it."
            },
            yes,
            "existing takes an App that you already have. no keeps your token.",
        )
    }

    private fun notKept(): String {
        val app = "the GitHub App ${old?.clientId}"
        return if (old?.literalKey == true) {
            "The ${InitCommand.WORKFLOW} before holds the private key of $app itself, and loop init does not copy it. " +
                "If you have no other copy, make a new key on the page of the App"
        } else {
            "The ${InitCommand.WORKFLOW} before names $app, but no key that Loop can read here"
        }
    }

    private fun tokenInstead(reason: String) {
        page.warn("$reason. So Loop posts with your token, and GitHub does not notify you of what Loop writes.")
    }

    // The App of the file before.

    private fun keepAsked(app: WorkflowGitHubApp): StarterApp? {
        val kept = keep(app, app.approvers.ifEmpty { login(personOf(app)) })
        if (kept == null) tokenInstead("Loop has no GitHub login to notify")
        return kept
    }

    private fun keep(
        app: WorkflowGitHubApp,
        approvers: List<String>,
    ): StarterApp? {
        if (approvers.isEmpty()) return null
        page.say("Loop keeps posting as the GitHub App ${app.clientId}, and notifies ${approvers.shown()}.")
        val reference = app.reference.orEmpty()
        val file = setup.savedFile(app.clientId).takeIf { reference == "$" + GitHubAppSetup.KEY_VARIABLE }
        val installUrl = setup.missingInstallation(app.clientId, reference, repo)
        if (installUrl != null) page.warn("The App is not installed on $repo yet.")
        return StarterApp(app.clientId, reference, approvers, file, installUrl)
    }

    /** The person that owns [app], null for an organization or when GitHub does not say. */
    private fun personOf(app: WorkflowGitHubApp): String? =
        setup.describe(app.clientId, app.reference.orEmpty())?.takeIf { !it.inOrganization }?.owner

    // A new App, or one the user has.

    private fun make(): StarterApp? {
        val saved = setup.savedOf(owner)
        if (saved != null) {
            when (yes("Use the GitHub App ${saved.slug} that you already made, yes or no")) {
                true -> return ready(saved, openPage = true)
                null -> {
                    tokenInstead("No answer")
                    return null
                }
                false -> Unit
            }
        }
        // Once is enough: after a failure, the user asks to try again.
        var explained = false
        val beforePage = { name: String? ->
            if (!explained) explainPages(name)
            explained = true
        }
        return try {
            untilDone {
                val request = GitHubAppRequest(owner, noBrowser = noBrowser, fromInit = true, beforePage = beforePage)
                ready(setup.create(request).local, openPage = false)
            }
        } catch (e: TokenChosen) {
            tokenInstead(e.reason)
            null
        }
    }

    /** What the user does on GitHub to make the App [name], then the wait for Enter, so that no page opens before it is read. */
    private fun explainPages(name: String?) {
        val named = name?.let { "Loop has filled in the name, $it" } ?: "Type a name for the App"
        val byLevel = GitHubAppManifest.PERMISSIONS.entries.groupBy({ it.value }, { it.key.replace('_', ' ') })
        val permissions =
            byLevel.entries.joinToString("; ") { (level, names) ->
                "${if (level == "write") "read and write" else level} for ${names.joinToString(", ")}"
            }
        page.title("What you do on GitHub")
        page.steps(
            listOf(
                Step(
                    "Create the App. $named.",
                    listOf(
                        "You set no permission: Loop asks for the ones that it needs.",
                        "They are $permissions.",
                        "Click Create GitHub App.",
                    ),
                    named = true,
                ),
                Step("Install the App. GitHub opens this page next.", listOf(selectRepository()), named = true),
                Step("Come back here. Loop sees the installation, then writes the settings in ${InitCommand.WORKFLOW}.", named = true),
            ),
        )
        terminal.dropTypedAhead()
        val action = if (setup.opensBrowser(noBrowser)) "open GitHub" else "get the link"
        while (true) {
            when (terminal.ask("Press Enter to $action, or type token to go on with your token")?.lowercase()) {
                "" -> return
                null -> throw TokenChosen("No answer")
                "token", "no", "n" -> throw TokenChosen("No App was made")
                else -> page.again("Press Enter, or type token.")
            }
        }
    }

    private fun selectRepository(): String = "Choose Only select repositories, select ${repo.substringAfter('/')}, and click Install."

    /** The user goes on with the token before a page opens. */
    private class TokenChosen(
        val reason: String,
    ) : Exception()

    private fun existing(): StarterApp? =
        untilDone {
            val default = old?.clientId
            val typed = terminal.ask("Client ID of the App, from its page in the developer settings of GitHub", default)
            val clientId = typed?.ifEmpty { default } ?: throw GitHubAppFailure("no client ID was given")
            ready(setup.existing(clientId, owner, ::askKeyFile), openPage = true)
        }

    /** The file that the user names, as typed or as a terminal writes a dropped file. */
    private fun askKeyFile(): Path? {
        val typed = terminal.ask("Path of a private key of the App, the .pem file that its page makes")?.ifEmpty { null } ?: return null
        val quoted = typed.length > 1 && typed.first() == typed.last() && typed.first() in "'\""
        val path = if (quoted) typed.drop(1).dropLast(1) else ESCAPED.replace(typed, "$1")
        return try {
            if (path.startsWith("~/")) host.home.resolve(path.drop(2)) else host.workingDir.resolve(path).normalize()
        } catch (e: InvalidPathException) {
            throw GitHubAppFailure("that is not a path")
        }
    }

    /** What [attempt] gives, tried again after each failure for as long as the user wants to, null for the token. */
    private fun untilDone(attempt: () -> StarterApp?): StarterApp? {
        while (true) {
            try {
                return attempt()
            } catch (e: GitHubAppFailure) {
                page.failed("The GitHub App is not set up: ${e.sentence}.")
            }
            terminal.dropTypedAhead()
            if (!again()) {
                page.say("Loop posts with your token, so GitHub does not notify you of what Loop writes.")
                return null
            }
        }
    }

    private fun again(): Boolean {
        while (true) {
            when (terminal.ask("Try again, or go on with your token, again or token", "again")?.lowercase()) {
                null, "token" -> return false
                "", "again" -> return true
                else -> page.again("Answer again or token.")
            }
        }
    }

    /** Null at the end of the input. */
    private fun yes(question: String): Boolean? {
        while (true) {
            when (terminal.ask(question, "yes")?.lowercase()) {
                "", "yes", "y" -> return true
                "no", "n" -> return false
                null -> return null
                else -> page.again("Answer yes or no.")
            }
        }
    }

    /** [app] once the user installed it, or did not wait, with the logins to notify; null with none, and then the token. */
    private fun ready(
        app: LocalGitHubApp,
        openPage: Boolean,
    ): StarterApp? {
        val installed = installed(app, openPage)
        val approvers = if (app.inOrganization) login(null) else listOf(app.owner)
        if (approvers.isEmpty()) {
            tokenInstead("Loop has no GitHub login to notify. The App ${app.slug} stays, and loop init --force offers it again")
            return null
        }
        page.say("Loop posts as ${app.slug}[bot], and notifies ${approvers.shown()}.")
        return StarterApp(
            clientId = app.clientId,
            privateKey = app.stored.reference,
            approvers = approvers,
            keyFile = (app.stored as? StoredKey.InFile)?.file,
            installUrl = GitHubAppManifest.installUrl(app.slug).takeIf { !installed },
        )
    }

    /** Whether [app] is installed on [repo], asked until it is, the user presses Return or the time is over. */
    private fun installed(
        app: LocalGitHubApp,
        openPage: Boolean,
    ): Boolean {
        val url = GitHubAppManifest.installUrl(app.slug)
        try {
            if (!setup.isInstalled(app, repo)) {
                val opens = openPage && setup.opensBrowser(noBrowser)
                page.say("Now install the App ${app.slug} on $repo at $url")
                page.say(selectRepository())
                // GitHub shows the settings of an installation in place of the install page.
                if (openPage) {
                    page.say("If $owner has the App already, add ${repo.substringAfter('/')} to its repositories, and click Save.")
                }
                if (opens) {
                    if (!opened(app)) {
                        page.warn("The App is not installed on $repo yet.")
                        return false
                    }
                }
                page.quiet("Loop waits up to ${tools.installTimeout.inWholeMinutes} minutes. Press Enter to go on without the wait.")
                terminal.dropTypedAhead()
                if (!page.during(WaitForInstallation) { waited(app) }) {
                    page.warn("The App is not installed on $repo yet.")
                    return false
                }
            }
        } catch (e: TrackerError) {
            page.warn("Loop cannot tell whether the App is installed on $repo: ${e.sentence()}.")
            return false
        }
        page.done("The App ${app.slug} is installed on $repo.")
        return true
    }

    /** Opens the page that installs [app] once the user pressed Enter, false when the user installs it later. */
    private fun opened(app: LocalGitHubApp): Boolean {
        terminal.dropTypedAhead()
        while (true) {
            when (terminal.ask("Press Enter to open this page, or type later to install the App later")?.lowercase()) {
                "" -> {
                    setup.openInstallPage(app.slug)
                    return true
                }
                null, "later" -> return false
                else -> page.again("Press Enter, or type later.")
            }
        }
    }

    private fun waited(app: LocalGitHubApp): Boolean {
        val end = TimeSource.Monotonic.markNow() + tools.installTimeout
        while (end.hasNotPassedNow()) {
            val next = TimeSource.Monotonic.markNow() + tools.installEvery
            while (next.hasNotPassedNow()) {
                if (tools.returnPressed()) {
                    page.entered()
                    return setup.isInstalled(app, repo)
                }
                Thread.sleep(minOf(TICK, tools.installEvery).inWholeMilliseconds.coerceAtLeast(1))
            }
            if (setup.isInstalled(app, repo)) return true
        }
        return false
    }

    /** The logins to notify, asked with [person] or the login of `gh` as the default, empty at the end of the input. */
    private fun login(person: String?): List<String> {
        val default = person ?: tools.login(host)?.let { WorkflowGitHubApps.logins(listOf(it)).firstOrNull() }
        while (true) {
            val typed = terminal.ask("Your GitHub login, which Loop notifies", default) ?: return emptyList()
            if (typed.isEmpty() && default != null) return listOf(default)
            val logins = WorkflowGitHubApps.logins(typed.split(',').map { it.trim().removePrefix("@") })
            if (logins.isNotEmpty()) return logins
            page.again("Answer with a GitHub login, such as octocat.")
        }
    }

    private fun List<String>.shown(): String = joinToString(", ") { "@$it" }

    private companion object {
        const val QUESTION = "Let GitHub notify you when Loop needs you, yes, no or existing"

        /** A space that a terminal escapes in the path of a dropped file. */
        val ESCAPED = Regex("""\\(.)""")
        val TICK = 100.milliseconds
    }
}

/** The login of the user that `gh` is signed in as on github.com, null without `gh`, signed out or after [GH_TIMEOUT]. */
internal fun ghLogin(host: Host): String? {
    val gh = DoctorMachine.of(host).tool("gh") ?: return null
    val command = listOf(gh.toString(), "api", "user", "--hostname", "github.com", "--jq", ".login")
    return outputOf(command, host.workingDir, host.rawEnv, GH_TIMEOUT)?.takeIf { it.isNotEmpty() }
}

private val GH_TIMEOUT = 5.seconds
