package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.Redactor
import loop.api.SecretRedactor
import loop.api.TrackerError
import loop.core.secrets.KeychainReference
import loop.tracker.github.CreatedApp
import loop.tracker.github.GitHubAppAuth
import loop.tracker.github.GitHubAppInfo
import loop.tracker.github.GitHubAppKey
import loop.tracker.github.GitHubAppManifest
import loop.tracker.github.GitHubTrackerSettings
import loop.tracker.github.GitHubTransport
import java.io.IOException
import java.net.BindException
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Duration

/** Why a GitHub App could not be set up: a [sentence] with no final period and no secret. */
internal class GitHubAppFailure(
    val sentence: String,
) : Exception(sentence)

/** Where the private key of an App is on this machine. */
internal sealed interface StoredKey {
    /** What `app_private_key` says for it. */
    val reference: String

    class InKeychain(
        val service: String,
    ) : StoredKey {
        override val reference = KeychainReference.PREFIX + service
    }

    /** A file only its owner reads, given to Loop in the variable [GitHubAppSetup.KEY_VARIABLE]. */
    class InFile(
        val file: Path,
    ) : StoredKey {
        override val reference = "$" + GitHubAppSetup.KEY_VARIABLE
    }
}

/** A GitHub App whose key is on this machine. */
internal class LocalGitHubApp(
    val slug: String,
    val clientId: String,
    val owner: String,
    val inOrganization: Boolean,
    val key: GitHubAppKey,
    val stored: StoredKey,
)

/** The wait for the click of the user on GitHub. */
private object WaitForApp : LiveStep {
    override val text = "Waiting for the App"
    override val slow = "click Create GitHub App in your browser"
}

/** What `loop github-app create` and `loop init` ask of [GitHubAppSetup.create]. */
internal class GitHubAppRequest(
    /** The account that owns the workflow's repository, null when no workflow names one. */
    val owner: String?,
    /** `--org`, null when not given. */
    val org: String? = null,
    val name: String? = null,
    val port: Int = 0,
    val noBrowser: Boolean = false,
    /** Whether `loop init` asks, which has no `--org` and offers to try again by itself. */
    val fromInit: Boolean = false,
    /** Called with the App's name, null when GitHub asks for one, right before the page opens; a throw opens nothing. */
    val beforePage: (String?) -> Unit = {},
)

/** The App [create][GitHubAppSetup.create] made, with GitHub's own words about it. */
internal class MadeGitHubApp(
    val app: CreatedApp,
    val local: LocalGitHubApp,
)

/**
 * The setup of a user's own GitHub App, shared by `loop github-app create` (op-07) and `loop init` (Loop-641): makes the
 * App through GitHub's manifest flow, or takes one the user has, checks it, and stores its key.
 *
 * Before the browser opens, everything that could lose the key is checked: GitHub gives it once. The App Loop keeps must
 * have the owner it asked for, when known, and the permissions Loop asked for; any other is refused, so a page that leads
 * the browser to the callback with the code of someone else's App gains nothing. The key goes to Loop's keychain file on
 * macOS, or to a file only its owner reads, under `LOOP_HOME/github-apps`, elsewhere or when the keychain cannot take it.
 * Every refusal is a [GitHubAppFailure]. [scope] learns the code and the key, so no line shows them.
 */
internal class GitHubAppSetup(
    private val host: Host,
    private val transport: GitHubTransport,
    private val browse: (String) -> Boolean,
    private val timeout: Duration,
    private val scope: RedactorScope,
    private val page: Page,
    /** Where a line goes that is not on what the command made. */
    private val warn: (String) -> Unit,
) {
    private val saved = SavedGitHubApps(host.loopHome.resolve(KEY_FOLDER))

    /** Makes an App where [request] says, with a click of the user in the browser. */
    fun create(request: GitHubAppRequest): MadeGitHubApp {
        val owner = request.owner
        val madeIn = org(request)
        val appName =
            request.name?.trim()?.also { written -> GitHubAppManifest.nameProblem(written)?.let { fail(it) } }
                ?: (madeIn ?: owner)?.let(GitHubAppManifest::defaultName)
        val keychain = keychainReady()
        // op-14: on macOS too, since a key the keychain file does not take after all goes to a file.
        keyFolderReady()
        request.beforePage(appName)
        val callback =
            try {
                ManifestCallback.open(request.port)
            } catch (e: BindException) {
                fail("port ${request.port} on ${ManifestCallback.HOST} is in use, pass another --port")
            }
        val again = if (request.fromInit) "try again" else "run this command again"
        return callback.use { local ->
            val form =
                ManifestCallback.formPage(
                    GitHubAppManifest.formUrl(madeIn, local.state),
                    GitHubAppManifest.manifest(appName, local.callbackUrl),
                )
            tellWhereToGo(local, request.noBrowser)
            var outcome: Result<MadeGitHubApp>? = null
            val answer =
                page.during(WaitForApp) {
                    local.await(timeout, form) { code ->
                        learn(CODE_NAME, code)
                        val made =
                            try {
                                Result.success(make(code, madeIn ?: owner, madeIn != null, keychain, again))
                            } catch (e: GitHubAppFailure) {
                                Result.failure(e)
                            }
                        outcome = made
                        made.fold(
                            { ManifestCallback.Answer.Redirect(GitHubAppManifest.installUrl(it.app.slug)) },
                            { ManifestCallback.Answer.Failed("Loop did not keep the App: ${(it as GitHubAppFailure).sentence}.") },
                        )
                    }
                }
            val done = outcome
            if (done == null && answer == null) {
                fail(
                    "GitHub did not come back within ${timeout.inWholeMinutes} minutes. If you made the App, delete it at " +
                        "${GitHubAppManifest.settingsUrl(madeIn)}, then $again",
                )
            }
            done?.getOrThrow() ?: fail("the page of this command closed before GitHub gave the App")
        }
    }

    /** The organization to make the App in, null for the signed in account. */
    private fun org(request: GitHubAppRequest): String? {
        val owner = request.owner
        val given = request.org?.trim()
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
                val hint = if (request.fromInit) "" else ". Pass --org $owner when it is one"
                fail("cannot tell whether $owner is an organization: ${e.sentence()}$hint")
            }
        if (kind != GitHubAppManifest.OwnerKind.Organization) return null
        page.say("$owner is an organization, so the App is made in it. Its owners must let you make Apps there.")
        return owner
    }

    /** True when the key goes to Loop's keychain file, checked now, before GitHub gives the key. */
    private fun keychainReady(): Boolean {
        if (!InitCommand.isMac(host)) return false
        val worst = SERVICE_PREFIX + "x".repeat(GitHubAppManifest.MAX_NAME)
        if (!host.keychain.fits(worst, WORST_KEY_BYTES)) {
            page.say("Loop's keychain file ${host.keychain.file} has too long a path for an App key, so the key goes to a file.")
            return false
        }
        host.keychain.create().getOrElse { fail("Loop's keychain file cannot take the App's key: ${it.sentence()}") }
        return true
    }

    private fun tellWhereToGo(
        callback: ManifestCallback,
        noBrowser: Boolean,
    ) {
        when {
            overSsh() -> {
                page.say("This is an SSH session, so open the page from your own computer. Forward its port first:")
                page.copy("  ssh -L ${callback.port}:${ManifestCallback.HOST}:${callback.port} <this machine>")
                page.say("Then open ${callback.link} in your browser.")
            }
            !noBrowser &&
                browse(
                    callback.link,
                ) -> page.say("Opened ${callback.link} in your browser. Check the name and click Create GitHub App.")
            else -> page.say("Open ${callback.link} in your browser, check the name and click Create GitHub App.")
        }
        page.quiet("Loop waits up to ${timeout.inWholeMinutes} minutes.")
    }

    /** Whether Loop opens pages in the browser itself: not with [noBrowser], nor over SSH, where the browser is elsewhere. */
    fun opensBrowser(noBrowser: Boolean): Boolean = !noBrowser && !overSsh()

    private fun overSsh(): Boolean = host.rawEnv["SSH_CONNECTION"] != null

    /** Opens the page that installs the App [slug], where Loop [opensBrowser]. */
    fun openInstallPage(slug: String) {
        browse(GitHubAppManifest.installUrl(slug))
    }

    /** Trades [code] for the App, checks it is the one Loop asked for, and stores its key. */
    private fun make(
        code: String,
        owner: String?,
        inOrganization: Boolean,
        keychain: Boolean,
        again: String,
    ): MadeGitHubApp {
        val app =
            try {
                runBlocking { GitHubAppManifest.convert(code, transport) }
            } catch (e: TrackerError) {
                fail("GitHub did not give the App: ${e.sentence()}")
            }
        learn(KEY_NAME, app.pem)
        val problems = GitHubAppManifest.problems(app, owner)
        if (problems.isNotEmpty()) {
            fail(
                "the App ${app.name} at ${app.htmlUrl} is not the one Loop asked for: ${problems.joinToString("; ")}. " +
                    "Its key was not stored. If you made it, delete it there",
            )
        }
        val stored =
            try {
                store(app.slug, app.pem, keychain)
            } catch (e: IOException) {
                fail(
                    "GitHub made the App ${app.name} at ${app.htmlUrl}, but Loop could not save its key: ${e.sentence()}. " +
                        "Generate a new private key on that page, or delete the App there and $again",
                )
            }
        val local = LocalGitHubApp(app.slug, app.clientId, app.owner, inOrganization, app.key, stored)
        remember(local)
        return MadeGitHubApp(app, local)
    }

    /** Loop-641: the first App of [owner] that Loop saved on this machine, whose key is still here and which GitHub still takes. */
    fun savedOf(owner: String): LocalGitHubApp? =
        saved
            .all()
            .filter { it.owner.equals(owner, ignoreCase = true) }
            .firstNotNullOfOrNull { app ->
                val key = keyAt(app.key) ?: return@firstNotNullOfOrNull null
                try {
                    described(app.clientId, key).takeIf { info -> refusal(info, owner) == null }?.let { local(it, key, app.key) }
                } catch (e: TrackerError) {
                    null
                }
            }

    /**
     * Loop-641: the App [clientId] of [owner] that the user already has. Its key is one Loop keeps on this machine, else
     * the one in the file that [askFile] names. The key, the owner and the permissions are checked with GitHub before the
     * key is stored.
     */
    fun existing(
        clientId: String,
        owner: String,
        askFile: () -> Path?,
    ): LocalGitHubApp {
        if (!GitHubTrackerSettings.CLIENT_ID.matches(clientId)) fail("a client ID holds only letters and digits")
        for (place in keysHere()) {
            val key = keyAt(place) ?: continue
            val info = accepted(clientId, key) ?: continue
            refusal(info, owner)?.let { fail(it) }
            page.say("Loop has the key of the App ${info.slug} on this machine already.")
            warnExtra(info)
            return local(info, key, place).also(::remember)
        }
        val file = askFile() ?: fail("no key of the App was given")
        val pem = readKey(file)
        learn(KEY_NAME, pem)
        val key = GitHubAppKey.parse(pem) ?: fail("$file holds no RSA private key")
        val info = accepted(clientId, key) ?: fail("GitHub does not take the key of $file for the App $clientId")
        refusal(info, owner)?.let { fail("$it. Its key was not stored") }
        warnExtra(info)
        val keychain = keychainReady()
        keyFolderReady()
        val stored =
            try {
                store(info.slug, pem, keychain)
            } catch (e: IOException) {
                fail("Loop could not save the App's key: ${e.sentence()}")
            }
        val where = if (stored is StoredKey.InKeychain) "in Loop's keychain file" else "in a file that only you can read"
        page.say("Stored the key of the App ${info.slug} $where. Delete $file now.")
        return local(info, key, stored).also(::remember)
    }

    /** The App behind [reference], an `app_private_key` of a workflow, as GitHub describes it, or null when Loop cannot tell. */
    fun describe(
        clientId: String,
        reference: String,
    ): GitHubAppInfo? {
        val key = keyOf(clientId, reference)?.let(GitHubAppKey::parse) ?: return null
        return try {
            described(clientId, key)
        } catch (e: TrackerError) {
            null
        }
    }

    /**
     * The page that installs the App [clientId] on [repo], when GitHub says that it is not installed there. Null when it is,
     * and when Loop cannot tell: `loop doctor` then says what is wrong.
     */
    fun missingInstallation(
        clientId: String,
        reference: String,
        repo: String,
    ): String? {
        val key = keyOf(clientId, reference)?.let(GitHubAppKey::parse) ?: return null
        return try {
            val installed = runBlocking { auth(clientId, key, repo).installed() }
            if (installed) null else GitHubAppManifest.installUrl(described(clientId, key).slug)
        } catch (e: TrackerError) {
            null
        }
    }

    /** Whether Loop finds the key of the App [clientId] that [reference] names. */
    fun hasKey(
        clientId: String,
        reference: String,
    ): Boolean = keyOf(clientId, reference)?.let(GitHubAppKey::parse) != null

    /** The key that [reference] names. A shell that does not run Loop rarely has the variable, so the saved file counts too. */
    private fun keyOf(
        clientId: String,
        reference: String,
    ): String? {
        val service = KeychainReference.serviceOf(reference)
        return if (service != null) {
            if (InitCommand.isMac(host)) host.keychain.read(service).getOrNull() else null
        } else {
            host.env(reference.removePrefix("$"))
                ?: if (reference == "$$KEY_VARIABLE") savedFile(clientId)?.let(::readText)?.trim() else null
        }?.also { learn(KEY_NAME, it) }
    }

    /** The key file Loop saved for the App [clientId], null when its key is not in a file. */
    fun savedFile(clientId: String): Path? =
        saved
            .all()
            .firstOrNull { it.clientId == clientId }
            ?.let { (it.key as? StoredKey.InFile)?.file }
            ?.takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }

    /** Whether [app] is installed on [repo], `owner/name`. */
    fun isInstalled(
        app: LocalGitHubApp,
        repo: String,
    ): Boolean = runBlocking { auth(app.clientId, app.key, repo).installed() }

    /** Why Loop does not take the App [info] for the repositories of [owner], null when it does. */
    private fun refusal(
        info: GitHubAppInfo,
        owner: String,
    ): String? {
        if (!info.owner.equals(owner, ignoreCase = true)) {
            return "the App ${info.slug} belongs to ${info.owner}, not to $owner, so it cannot be installed on this repository"
        }
        val missing = GitHubAppManifest.missing(info.permissions).ifEmpty { return null }
        return "the App ${info.slug} does not have the permissions ${missing.shown()}. Add them on the page of the App, " +
            "then accept them on its installation"
    }

    /** `workflows: write` has no warning, since Loop's guide says when to add it. */
    private fun warnExtra(info: GitHubAppInfo) {
        val extra = GitHubAppManifest.extra(info.permissions) - WORKFLOWS
        if (extra.isNotEmpty()) warn("The App ${info.slug} also has the permissions ${extra.shown()}, which Loop does not need.")
    }

    private fun Map<String, String>.shown(): String = entries.joinToString(", ") { "${it.key} ${it.value}" }

    private fun local(
        info: GitHubAppInfo,
        key: GitHubAppKey,
        stored: StoredKey,
    ) = LocalGitHubApp(info.slug, info.clientId, info.owner, info.inOrganization, key, stored)

    /** The App [clientId] as GitHub describes it to [key], null when GitHub does not take this key for it. */
    private fun accepted(
        clientId: String,
        key: GitHubAppKey,
    ): GitHubAppInfo? =
        try {
            described(clientId, key)
        } catch (e: TrackerError.Status) {
            if (e.status !in KEY_REFUSED) fail("GitHub did not describe the App: ${e.sentence()}")
            null
        } catch (e: TrackerError) {
            fail("GitHub did not describe the App: ${e.sentence()}")
        }

    private fun described(
        clientId: String,
        key: GitHubAppKey,
    ): GitHubAppInfo = runBlocking { auth(clientId, key, NO_REPO).describe() }

    private fun auth(
        clientId: String,
        key: GitHubAppKey,
        repo: String,
    ) = GitHubAppAuth(
        clientId,
        key,
        GitHubTrackerSettings.DEFAULT_API_URL,
        repo.substringBefore('/'),
        repo.substringAfter('/'),
        transport,
    )

    /** Every place of this machine that may hold an App key: the saved Apps, Loop's keychain file and the key files. */
    private fun keysHere(): Sequence<StoredKey> =
        sequence {
            yieldAll(saved.all().map { it.key })
            if (InitCommand.isMac(host)) {
                val services = host.keychain.services().getOrDefault(emptyList())
                yieldAll(services.filter { it.startsWith(SERVICE_PREFIX) }.map { StoredKey.InKeychain(it) })
            }
            yieldAll(saved.keyFiles().map { StoredKey.InFile(it) })
        }.distinctBy { if (it is StoredKey.InFile) it.file.toString() else it.reference }

    private fun keyAt(place: StoredKey): GitHubAppKey? {
        val text =
            when (place) {
                is StoredKey.InKeychain -> if (InitCommand.isMac(host)) host.keychain.read(place.service).getOrNull() else null
                is StoredKey.InFile -> readText(place.file)
            } ?: return null
        learn(KEY_NAME, text.trim())
        return GitHubAppKey.parse(text)
    }

    private fun readText(file: Path): String? =
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= MAX_KEY_FILE) Files.readString(file) else null
        } catch (e: IOException) {
            null
        }

    /** The key in [file], which the user named, so a link is followed. */
    private fun readKey(file: Path): String {
        val text =
            try {
                if (!Files.isRegularFile(file)) fail("$file is not a file")
                if (Files.size(file) > MAX_KEY_FILE) fail("$file is too large for a private key")
                Files.readString(file)
            } catch (e: IOException) {
                fail("cannot read $file, ${e.javaClass.simpleName}")
            }
        return GitHubAppKey.oneLine(text) ?: fail("$file holds no RSA private key")
    }

    private fun remember(app: LocalGitHubApp) {
        try {
            saved.save(SavedGitHubApp(app.slug, app.clientId, app.owner, app.stored))
        } catch (e: IOException) {
            warn("Loop could not note the App in ${host.loopHome.resolve(KEY_FOLDER)}, so loop init will not offer it: ${e.sentence()}.")
        }
    }

    /**
     * Makes sure the folder of the key files can take a file, before GitHub gives the key once: creates it with mode
     * 0700 when missing and writes and deletes a probe file in it.
     */
    private fun keyFolderReady() {
        val folder = host.loopHome.resolve(KEY_FOLDER)
        try {
            keyFolder(folder)
            val probe = Files.createTempFile(folder, ".probe-", ".tmp")
            Files.delete(probe)
        } catch (e: IOException) {
            fail("cannot write the App's key to $folder: ${e.sentence()}")
        }
    }

    /** Stores the key [pem] of the App [slug]: in Loop's keychain file when [keychain], else, or when that fails, in a file. */
    private fun store(
        slug: String,
        pem: String,
        keychain: Boolean,
    ): StoredKey {
        val service = SERVICE_PREFIX + slug
        if (keychain) {
            val stored = host.keychain.store(service, pem)
            if (stored.isSuccess) return StoredKey.InKeychain(service)
            warn("Loop's keychain file did not take the key, ${stored.exceptionOrNull()?.sentence()}, so it goes to a file.")
        }
        return StoredKey.InFile(writeKeyFile(slug, pem))
    }

    /** Writes [pem] on one line to a new file of `LOOP_HOME/github-apps`, mode 0600, in a folder of mode 0700. */
    private fun writeKeyFile(
        slug: String,
        pem: String,
    ): Path {
        val folder = host.loopHome.resolve(KEY_FOLDER)
        keyFolder(folder)
        val bytes = (pem + "\n").toByteArray(Charsets.US_ASCII)
        for (n in 1..MAX_KEY_FILES) {
            val file = folder.resolve(if (n == 1) "$slug.pem" else "$slug-$n.pem")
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
        throw IOException("$folder holds $MAX_KEY_FILES key files of $slug already")
    }

    private fun learn(
        name: String,
        value: String,
    ) {
        val learned = SecretRedactor().apply { learn(mapOf(name to value)) }
        val before = scope.redactor
        scope.redactor = Redactor { text -> before.redact(learned.redact(text)) }
    }

    private fun fail(sentence: String): Nothing = throw GitHubAppFailure(sentence)

    companion object {
        /** The keychain service of an App's key is this and its slug. */
        const val SERVICE_PREFIX: String = "github-app-"

        /** The variable the file key is given to Loop with, where there is no keychain. */
        const val KEY_VARIABLE: String = "LOOP_GITHUB_APP_KEY"

        /** The folder of `LOOP_HOME` the key files go to. */
        const val KEY_FOLDER: String = "github-apps"

        /** The line that gives the key in [file] to Loop. */
        fun exportLine(file: Path): String = "export $KEY_VARIABLE=\"$(cat ${doubleQuoted(file.toString())})\""

        /**
         * op-14: [text] in double quotes for a POSIX shell, its `\`, `"`, `$` and backquote escaped, so a key file path with
         * a space reads as one word inside the printed `$(cat ...)`.
         */
        private fun doubleQuoted(text: String): String = "\"" + text.replace(SHELL_SPECIAL) { "\\" + it.value } + "\""

        private val SHELL_SPECIAL = Regex("""[\\"$`]""")

        /** The longest key on one line Loop plans for: GitHub's 2048 bit keys take about 1,600 bytes. */
        private const val WORST_KEY_BYTES = 1700

        private const val MAX_KEY_FILE = 64 * 1024L
        private const val MAX_KEY_FILES = 100
        private const val FILE_MODE = "rw-------"
        private const val CODE_NAME = "GITHUB_APP_CODE"
        private const val KEY_NAME = "GITHUB_APP_KEY"
        private const val WORKFLOWS = "workflows"

        /** `GET /app` needs no repository. */
        private const val NO_REPO = "none/none"

        /** What GitHub answers to a key that is not one of the App's, and to an App it does not know. */
        private val KEY_REFUSED = setOf(401, 404)
    }
}

/** [folder], made with mode 0700 when missing, its mode set to 0700. */
internal fun keyFolder(folder: Path) {
    if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
        Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FOLDER_MODE)))
    }
    Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(FOLDER_MODE))
}

private const val FOLDER_MODE = "rwx------"
