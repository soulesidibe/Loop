package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import loop.core.workspace.CloneGitVersion
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * `loop init` (r1-08): writes a commented starter `WORKFLOW.md` in the working folder, then runs `loop doctor` on it.
 * It asks for the tracker, the runner, the check command and the delivery, each with a default read from the folder:
 * the git remote, the agent CLIs on the `PATH` and the build files. `--yes` takes every default and reads nothing. It
 * refuses to replace an existing `WORKFLOW.md` unless given `--force`, and never writes auto merge. Tokens are
 * `keychain:` references on macOS and `$NAME` references elsewhere, where the keychain does not exist; the sandbox is
 * `seatbelt` on macOS and `none` elsewhere. Exits 0 once the file is written, whatever the doctor finds: a token not
 * stored yet is the usual state of a new project, and the last lines say how to store it.
 */
class InitCommand(
    private val host: Host,
    /** The executable [name] on the `PATH`, or null; tests give a fake lookup. */
    private val tool: (name: String) -> Path? = { name -> DoctorMachine.of(host).tool(name) },
    /** The `loop doctor` that checks the new file, given its path as its one argument; tests give a stand in. */
    private val doctor: () -> CliktCommand = { DoctorCommand(host) },
    /** How long each read only git command of init may run before it is killed (Loop-511); tests give a short one. */
    private val gitTimeout: Duration = GIT_TIMEOUT,
) : GuardedCommand("init", host) {
    private val yes by option("--yes", "-y", help = "Take every default, ask nothing").flag()

    private val force by option("--force", help = "Replace an existing WORKFLOW.md").flag()

    override fun help(context: Context): String =
        "Write a starter WORKFLOW.md in this folder from what it finds there, then run loop doctor on it"

    override fun body(scope: RedactorScope) {
        val folder = host.workingDir
        val path = folder.resolve(WORKFLOW)
        if (Files.exists(path) && !force) fail("$path exists, give --force to replace it")
        val found = StarterFound.read(folder, host, tool, gitTimeout)
        val choices = ask(found)
        val text = StarterWorkflow(choices, found, host).render()
        try {
            Files.writeString(path, text)
            if (choices.tracker == StarterTracker.FILES) Files.createDirectories(folder.resolve(ISSUES_DIR))
        } catch (e: IOException) {
            fail("cannot write $path: ${e.sentence()}")
        }
        val summary = "the ${choices.tracker.word} tracker, the ${choices.runner.kind} runner, ${choices.checkSummary()}"
        echo("Wrote $path: $summary, ${choices.delivery.summary}.")
        if (!found.gitRepository) {
            echo("$folder is not a git repository with a commit, which the clone workspaces need.")
            echo("Run git init and commit, then run loop doctor.")
        }
        olderGitLines(found.gitVersion).forEach { echo(it) }
        echo("Running loop doctor on it.")
        val signedIn = runDoctor(path)
        nextSteps(choices, signedIn).forEach { echo(it) }
    }

    /**
     * Loop-511: the lines that name a git older than [CloneGitVersion.MINIMUM], which `loop run` refuses in the clone
     * workspaces the starter file writes, and how to get a newer one, so the user learns it before the first run. Empty
     * when git is recent enough, absent, or prints a version init cannot read: the doctor's git line covers the last two.
     */
    private fun olderGitLines(version: String?): List<String> {
        val found = version?.let(CloneGitVersion::parse) ?: return emptyList()
        if (CloneGitVersion.problem(version) == null) return emptyList()
        val minimum = CloneGitVersion.MINIMUM
        return listOf(
            "Clone workspaces need git $minimum or later, and found git ${found.joinToString(".")}, so loop run would refuse it.",
            "On Ubuntu 24.04, whose git is 2.43, get a newer one from the git-core PPA: " +
                "sudo add-apt-repository ppa:git-core/ppa && sudo apt update && sudo apt install git.",
            "Elsewhere, install git $minimum or later and put it first on the PATH of the shell that starts loop run.",
        )
    }

    private fun fail(sentence: String): Nothing {
        echo(redact("loop init: $sentence."), err = true)
        throw ProgramResult(EXIT_STARTUP)
    }

    private fun ask(found: StarterFound): StarterChoices {
        val tracker =
            if (found.gitHubRepo == null) {
                StarterTracker.FILES
            } else {
                val question = "Tracker, github for the issues of ${found.gitHubRepo} or files for issue files under $ISSUES_DIR"
                choose(question, StarterTracker.entries, StarterTracker.GITHUB) {
                    it.word
                }
            }
        val defaultRunner = StarterRunner.entries.firstOrNull { found.cli[it] != null } ?: StarterRunner.CLAUDE_CODE
        val runner = choose("Runner, from the agent CLIs claude, codex and agy", StarterRunner.entries, defaultRunner) { it.kind }
        val check = askCheck(found.check)
        val delivery =
            if (found.gitHubRepo == null) {
                StarterDelivery.HUMAN
            } else {
                val question = "Delivery, human for your approval or pull-request for a pull request after it"
                choose(question, StarterDelivery.entries, StarterDelivery.HUMAN) { it.word }
            }
        return StarterChoices(tracker, runner, check, delivery)
    }

    /** One question with [options], the answer read from standard input; an empty line or the end of input takes [default]. */
    private fun <T> choose(
        question: String,
        options: List<T>,
        default: T,
        word: (T) -> String,
    ): T {
        if (yes) return default
        val words = options.map(word)
        while (true) {
            echo("$question [${word(default)}]: ", trailingNewline = false)
            val answer = readAnswer()?.lowercase()
            if (answer.isNullOrEmpty()) return default
            options.firstOrNull { word(it) == answer || answer in aliases(word(it)) }?.let { return it }
            echo("Answer ${words.joinedWithOr()}.")
        }
    }

    private fun aliases(word: String): Set<String> =
        when (word) {
            StarterRunner.CLAUDE_CODE.kind -> setOf("claude")
            StarterRunner.CODEX.kind -> setOf("codex")
            StarterRunner.AGY.kind -> setOf("agy")
            StarterDelivery.PULL_REQUEST.word -> setOf("pr", "pull_request", "pull request")
            else -> emptySet()
        }

    private fun askCheck(default: StarterCheck): StarterCheck {
        if (yes) return default
        val shown = default.command ?: "none found, a placeholder that fails until you set it"
        echo("Check command, which builds and tests the project [$shown]: ", trailingNewline = false)
        val answer = readAnswer()
        return when {
            answer.isNullOrEmpty() || answer == default.command -> default
            else -> StarterCheck.Given(answer, tool = default.takeIf { it.runs(answer) })
        }
    }

    /** One line of standard input, trimmed, or null at its end. A terminal shows the typed line and its Return, a pipe does not. */
    private fun readAnswer(): String? {
        val line = terminal.readLineOrNull(hideInput = false)?.trim()
        if (line == null || !terminal.terminalInfo.inputInteractive) echo()
        return line
    }

    /**
     * Runs the doctor on [path] on this command's terminal. Its exit code is its own: init has done its part. Gives
     * true when the doctor found the runner signed in (Loop-545), from the check it already ran, so init makes no
     * second probe.
     */
    private fun runDoctor(path: Path): Boolean {
        val command = doctor()
        command.context { terminal = this@InitCommand.terminal }
        try {
            command.parse(listOf(path.toString()))
        } catch (e: ProgramResult) {
            // The doctor's lines already say what failed and how to fix it.
        }
        return (command as? RunnerSignInReport)?.runnerSignedIn == true
    }

    /**
     * The token to store or export when it is missing, with where to make it and its permissions (Loop-516), then the
     * check command to set when the check is the placeholder, then the sign in of a sandboxed runner unless the doctor
     * found it [signedIn] (Loop-545), then the run.
     */
    private fun nextSteps(
        choices: StarterChoices,
        signedIn: Boolean,
    ): List<String> {
        val steps = mutableListOf<String>()
        if (choices.needsToken()) {
            if (isMac(host)) {
                if (host.keychain.read(TOKEN_SERVICE).isFailure) {
                    val command =
                        if (host.keychain.writable().isSuccess) {
                            "loop keychain set $TOKEN_SERVICE"
                        } else {
                            "loop keychain init, then loop keychain set $TOKEN_SERVICE"
                        }
                    steps += "The GitHub token is not stored yet. Store it with $command."
                    steps += KeychainSetCommand.TOKEN_HELP
                }
            } else if (host.env(TOKEN_VARIABLE) == null) {
                steps += "The GitHub token is not set. Export it in the shell that starts loop run: export $TOKEN_VARIABLE=<token>."
                steps += KeychainSetCommand.TOKEN_HELP
            }
        }
        if (choices.check.command == null) {
            steps += "The check is a placeholder that fails. Set the check command in $WORKFLOW before the first run."
        }
        if (isMac(host) && choices.check.setup.gitHubPackages) {
            steps += "The packages of Package.swift come from github.com, which the sandbox blocks. " +
                "See the comment under sandbox in $WORKFLOW to open it."
        }
        if (isMac(host) && !signedIn) steps += "Sign the agent in for the sandbox with loop sign-in ${choices.runner.signIn}."
        steps +=
            if (choices.tracker == StarterTracker.GITHUB) {
                // Loop-518: a new repository has no ready-for-agent label, and Loop never creates it.
                "Then create the label ready-for-agent on the repository when it is missing, put it on an issue and run " +
                    "loop run --once."
            } else {
                "Then label an issue ready-for-agent and run loop run --once."
            }
        return steps
    }

    internal companion object {
        const val WORKFLOW = "WORKFLOW.md"
        const val ISSUES_DIR = ".loop/issues"
        const val TOKEN_SERVICE = "github-token"
        const val TOKEN_VARIABLE = "GITHUB_TOKEN"

        /** The longest a read only git command of init runs before it is killed. */
        val GIT_TIMEOUT = 10.seconds

        fun isMac(host: Host): Boolean = host.osName.startsWith("Mac")

        private fun List<String>.joinedWithOr(): String =
            if (size <= 2) joinToString(" or ") else dropLast(1).joinToString(", ") + " or " + last()
    }
}

internal enum class StarterTracker(
    val word: String,
) {
    GITHUB("github"),
    FILES("files"),
}

internal enum class StarterRunner(
    /** The `runner.kind`. */
    val kind: String,
    /** The CLI looked up on the `PATH`. */
    val cli: String,
    /** The argument of `loop sign-in`. */
    val signIn: String,
) {
    CLAUDE_CODE("claude-code", "claude", "claude-code"),
    CODEX("codex-app-server", "codex", "codex"),
    AGY("acp", "agy", "agy"),
}

internal enum class StarterDelivery(
    val word: String,
    val summary: String,
) {
    HUMAN("human", "delivered on your approval"),
    PULL_REQUEST("pull-request", "delivered as a pull request on your approval"),
}

/** The check command: one found from the build files, a placeholder for an Xcode project or none, or one given. */
internal sealed class StarterCheck(
    /** The command, or null for the placeholder. */
    val command: String?,
) {
    data object Gradle : StarterCheck("./gradlew build") {
        override fun runs(command: String): Boolean = command.isRunOf("./gradlew")
    }

    /**
     * Loop-552: a Gradle project with an Android module. The unit tests of the debug variant, not `build`, which also
     * runs lint on code an issue does not touch and signs with the debug keystore of `~/.android`.
     */
    data object Android : StarterCheck("./gradlew --no-daemon testDebugUnitTest") {
        override fun runs(command: String): Boolean = command.isRunOf("./gradlew")
    }

    /**
     * An npm project. A workspace is a fresh clone with no `node_modules`, so the check installs them: `npm ci` with a
     * lock file, else an install that writes none in the workspace. `--prefer-offline` takes what the cache holds, since
     * a check after the attempt has no network. With no `test` script the command is null: `npm test` could never pass.
     */
    class Npm private constructor(
        /** The command once the project has a `test` script. */
        val withTest: String,
        tested: Boolean,
    ) : StarterCheck(withTest.takeIf { tested }) {
        constructor(locked: Boolean, tested: Boolean) : this(
            if (locked) {
                "npm ci --prefer-offline && npm test"
            } else {
                "npm install --no-package-lock --prefer-offline && npm test"
            },
            tested,
        )

        override fun runs(command: String): Boolean = command.isRunOf("npm")
    }

    /** A project of another Node package manager, [example] its usual command: a placeholder, since its sandbox setup is not known. */
    class OtherNode(
        val example: String,
    ) : StarterCheck(null)

    /**
     * A Swift package. SwiftPM runs its manifests and plugins in a sandbox of its own, which cannot start inside
     * Seatbelt, so on macOS ([sandboxed]) the check turns it off. With [remotePackages], SwiftPM starts git, which stops on
     * the user's `~/.gitconfig` the sandbox closes, so the check gives it an empty one.
     */
    class Swift(
        sandboxed: Boolean,
        remotePackages: Boolean,
        override val gitHubPackages: Boolean,
    ) : StarterCheck(
            when {
                !sandboxed -> "swift test"
                remotePackages -> "GIT_CONFIG_GLOBAL=/dev/null swift test --disable-sandbox"
                else -> "swift test --disable-sandbox"
            },
        ) {
        override fun runs(command: String): Boolean = "swift" in command.split(' ')
    }

    data object Xcode : StarterCheck(null)

    data object Unknown : StarterCheck(null)

    /** A typed command. [tool] is the check found when the command runs the same tool: it keeps that check's sandbox setup. */
    class Given(
        command: String,
        val tool: StarterCheck? = null,
    ) : StarterCheck(command) {
        override val setup: StarterCheck get() = tool ?: this
    }

    /** The check whose sandbox setup the workflow gets: this one, or the tool of a typed command. */
    open val setup: StarterCheck get() = this

    /** Whether the check fetches packages from github.com, a host `loop init` leaves closed (decided 2026-12-20). */
    open val gitHubPackages: Boolean get() = false

    /** Whether a typed [command] runs the tool of this check, so it needs the same sandbox setup. */
    open fun runs(command: String): Boolean = false

    protected fun String.isRunOf(tool: String): Boolean = this == tool || startsWith("$tool ")
}

internal class StarterChoices(
    val tracker: StarterTracker,
    val runner: StarterRunner,
    val check: StarterCheck,
    val delivery: StarterDelivery,
) {
    fun needsToken(): Boolean = tracker == StarterTracker.GITHUB || delivery == StarterDelivery.PULL_REQUEST

    fun checkSummary(): String = check.command?.let { "the check $it" } ?: "a placeholder check that fails until you set it"
}

/** What `loop init` reads from the folder and the machine. */
internal class StarterFound(
    /** `owner/name` of the GitHub remote, or null. */
    val gitHubRepo: String?,
    /** Whether the folder is the top of a git repository with a commit. */
    val gitRepository: Boolean,
    /** The path of each agent CLI found on the `PATH`. */
    val cli: Map<StarterRunner, Path?>,
    val check: StarterCheck,
    /** What `git version` printed, or null when git fails or cannot start. */
    val gitVersion: String? = null,
    /** The branch pull requests target, or null when init cannot tell. */
    val baseBranch: String? = null,
    /** The `node` on the `PATH`, or null. */
    val node: Path? = null,
) {
    companion object {
        fun read(
            folder: Path,
            host: Host,
            tool: (String) -> Path?,
            gitTimeout: Duration = InitCommand.GIT_TIMEOUT,
        ): StarterFound {
            val git = GitReader(folder, host.rawEnv, gitTimeout)
            val top = git.run("rev-parse", "--show-toplevel")?.let { runCatching { Path(it).toRealPath() }.getOrNull() }
            val isTop = top != null && top == runCatching { folder.toRealPath() }.getOrNull()
            val hasCommit = isTop && git.run("rev-parse", "--verify", "--quiet", "HEAD") != null
            val remote = if (isTop) remoteOf(git) else null
            return StarterFound(
                gitHubRepo = remote?.let { git.run("remote", "get-url", "--", it) }?.let(::gitHubRepoOf),
                gitRepository = hasCommit,
                cli = StarterRunner.entries.associateWith { tool(it.cli) },
                check = checkOf(folder, mac = InitCommand.isMac(host)),
                gitVersion = git.run("version"),
                baseBranch = if (isTop) baseBranchOf(git, remote) else null,
                node = tool("node"),
            )
        }

        /**
         * The default branch of [remote] as the last clone or `git remote set-head` recorded it, else its fetched `main`
         * or `master`, else the current branch, since a feature branch may be checked out; null on a detached `HEAD`.
         */
        private fun baseBranchOf(
            git: GitReader,
            remote: String?,
        ): String? {
            val fetched =
                remote?.let { "refs/remotes/$it/" }?.let { refs ->
                    git
                        .run("symbolic-ref", "--quiet", "${refs}HEAD")
                        ?.takeIf { it.startsWith(refs) }
                        ?.removePrefix(refs)
                        ?: listOf("main", "master").firstOrNull { git.run("rev-parse", "--verify", "--quiet", "$refs$it") != null }
                }
            return fetched ?: git.run("symbolic-ref", "--quiet", "--short", "HEAD")
        }

        /** `origin`, else the first remote, or null. */
        private fun remoteOf(git: GitReader): String? {
            val remotes =
                git
                    .run("remote")
                    ?.lines()
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    .orEmpty()
            return if ("origin" in remotes) "origin" else remotes.firstOrNull()
        }

        /** `owner/name` of a github.com remote [url], ssh, scp like or https, or null. */
        fun gitHubRepoOf(url: String): String? =
            GITHUB_URL
                .matchEntire(url.trim())
                ?.let { "${it.groupValues[1]}/${it.groupValues[2].removeSuffix(".git")}" }
                ?.takeIf { OWNER_NAME.matches(it) }

        private val GITHUB_URL =
            Regex("""(?:https://(?:[^@/]+@)?github\.com/|ssh://git@github\.com(?::\d+)?/|git@github\.com:)([^/]+)/([^/]+?)/?""")

        private val OWNER_NAME = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")

        fun checkOf(
            folder: Path,
            mac: Boolean,
        ): StarterCheck {
            val names = runCatching { folder.listDirectoryEntries().map { it.name }.toSet() }.getOrDefault(emptySet())
            return when {
                GRADLE_FILES.any { it in names } -> if (AndroidProject.detect(folder)) StarterCheck.Android else StarterCheck.Gradle
                "package.json" in names -> nodeCheckOf(folder, names)
                "Package.swift" in names -> swiftCheckOf(folder, mac)
                names.any { it.endsWith(".xcodeproj") || it.endsWith(".xcworkspace") } -> StarterCheck.Xcode
                else -> StarterCheck.Unknown
            }
        }

        /** The check of the tool `packageManager` names, else of the lock file found, since another tool may have left one. */
        private fun nodeCheckOf(
            folder: Path,
            names: Set<String>,
        ): StarterCheck {
            val json =
                runCatching { Json.parseToJsonElement(folder.resolve("package.json").readText()) as? JsonObject }.getOrNull()
            val manager = json?.text("packageManager").orEmpty()
            val script = (json?.get("scripts") as? JsonObject)?.text("test").orEmpty()
            val tool =
                manager.substringBefore('@').takeIf { it in NODE_TOOLS }
                    ?: when {
                        "pnpm-lock.yaml" in names -> "pnpm"
                        "yarn.lock" in names -> "yarn"
                        else -> "npm"
                    }
            return when (tool) {
                "pnpm" -> StarterCheck.OtherNode("pnpm install --frozen-lockfile && pnpm test")
                "yarn" ->
                    // Yarn 1 has another flag than the later versions, whose settings are in .yarnrc.yml.
                    StarterCheck.OtherNode(
                        if (".yarnrc.yml" in names || (manager.startsWith("yarn@") && !manager.startsWith("yarn@1."))) {
                            "yarn install --immutable && yarn test"
                        } else {
                            "yarn install --frozen-lockfile && yarn test"
                        },
                    )
                else ->
                    StarterCheck.Npm(
                        locked = NPM_LOCKS.any { it in names },
                        tested = script.isNotBlank() && NO_TEST !in script,
                    )
            }
        }

        private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

        private fun swiftCheckOf(
            folder: Path,
            mac: Boolean,
        ): StarterCheck {
            val manifest = withoutComments(runCatching { folder.resolve("Package.swift").readText() }.getOrDefault(""))
            val remote = REMOTE_PACKAGE.containsMatchIn(manifest)
            return StarterCheck.Swift(
                sandboxed = mac,
                remotePackages = remote,
                gitHubPackages = remote && GITHUB_HOST.containsMatchIn(manifest),
            )
        }

        /** [swift] without its comments, whose blocks nest. A `//` or a block opened in a string, as in a URL, is none. */
        private fun withoutComments(swift: String): String =
            buildString {
                var depth = 0
                var at = 0
                while (at < swift.length) {
                    val string = if (depth == 0) SWIFT_STRING.matchAt(swift, at)?.value else null
                    when {
                        string != null -> {
                            append(string)
                            at += string.length
                        }
                        swift.startsWith("/*", at) -> {
                            depth++
                            at += 2
                        }
                        depth > 0 && swift.startsWith("*/", at) -> {
                            depth--
                            at += 2
                            append(' ')
                        }
                        depth > 0 -> at++
                        swift.startsWith("//", at) -> at = swift.indexOf('\n', at).takeIf { it >= 0 } ?: swift.length
                        else -> append(swift[at++])
                    }
                }
            }

        private val NODE_TOOLS = setOf("npm", "pnpm", "yarn")

        private val NPM_LOCKS = setOf("package-lock.json", "npm-shrinkwrap.json")

        /** The text of the `test` script `npm init` writes, which always fails. */
        private const val NO_TEST = "Error: no test specified"

        /** The `url:` of a package, a literal or not. */
        private val REMOTE_PACKAGE = Regex("""\burl\s*:""")

        private val GITHUB_HOST = Regex("""(?<![\w.-])github\.com[/:]""")

        /** A Swift string, of several lines or of one, with its escapes. */
        private val SWIFT_STRING = Regex(""""{3}(?:\\[\s\S]|(?!"{3})[^\\])*+"{3}|"(?:\\.|[^"\\\n])*+"""")

        private val GRADLE_FILES = setOf("gradlew", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")
    }
}

/**
 * Loop-552: whether a Gradle project is an Android one. A build file of the project applies `com.android.application`
 * or `com.android.library`, by its id or by a version catalog alias of `gradle/` that resolves to one of them, or a
 * module holds `src/main/AndroidManifest.xml`. Only the first [MAX_DEPTH] levels are read, and no output, hidden or
 * dependency folder.
 */
internal object AndroidProject {
    private val PLUGIN_IDS = setOf("com.android.application", "com.android.library")
    private val BUILD_FILES = setOf("build.gradle", "build.gradle.kts")
    private val SKIPPED = setOf("build", "node_modules", "out")
    private const val MAX_DEPTH = 6
    private const val CATALOG_SUFFIX = ".versions.toml"

    private val ALIAS = Regex("""alias\(\s*([A-Za-z0-9_]+)\.plugins\.([A-Za-z0-9_.]+)\s*\)""")
    private val SECTION = Regex("""^\s*\[([^\]]+)]\s*$""")
    private val ENTRY = Regex("""^\s*([A-Za-z0-9_.-]+)\s*=\s*(.+)$""")
    private val TABLE_ID = Regex("""\bid\s*=\s*["']([^"']+)["']""")
    private val STRING_ID = Regex("""^["']([^"':]+)(?::[^"']*)?["']""")

    fun detect(folder: Path): Boolean {
        val buildFiles = mutableListOf<Path>()
        var manifest = false
        try {
            Files.walkFileTree(
                folder,
                emptySet(),
                MAX_DEPTH,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        val name = dir.fileName?.toString().orEmpty()
                        return if (dir != folder && (name.startsWith(".") || name in SKIPPED)) {
                            FileVisitResult.SKIP_SUBTREE
                        } else {
                            FileVisitResult.CONTINUE
                        }
                    }

                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        val name = file.fileName.toString()
                        if (name in BUILD_FILES) buildFiles.add(file)
                        if (name == "AndroidManifest.xml" && file.parent.endsWith(Path("src", "main"))) manifest = true
                        return if (manifest) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: Path,
                        exc: IOException,
                    ): FileVisitResult = FileVisitResult.CONTINUE
                },
            )
        } catch (e: IOException) {
            return false
        }
        if (manifest) return true
        val aliases by lazy { catalogAliases(folder) }
        return buildFiles.any { file ->
            val text = runCatching { file.readText() }.getOrDefault("")
            PLUGIN_IDS.any { it in text } ||
                ALIAS.findAll(text).any { match ->
                    val (catalog, accessor) = match.destructured
                    aliases[catalog]?.contains(accessor.normalized()) == true
                }
        }
    }

    /** The plugin aliases of each catalog under `gradle/` that resolve to an Android plugin, by catalog name, normalized. */
    private fun catalogAliases(folder: Path): Map<String, Set<String>> {
        val catalogs =
            runCatching {
                folder.resolve("gradle").listDirectoryEntries().filter { it.name.endsWith(CATALOG_SUFFIX) }
            }.getOrDefault(emptyList())
        return catalogs.associate { catalog ->
            val text = runCatching { catalog.readText() }.getOrDefault("")
            catalog.name.removeSuffix(CATALOG_SUFFIX) to androidAliases(text)
        }
    }

    private fun androidAliases(toml: String): Set<String> {
        var section = ""
        val aliases = mutableSetOf<String>()
        toml.lines().forEach { line ->
            SECTION.matchEntire(line)?.let {
                section = it.groupValues[1].trim()
                return@forEach
            }
            if (section != "plugins") return@forEach
            val entry = ENTRY.matchEntire(line) ?: return@forEach
            val (key, value) = entry.destructured
            val id = TABLE_ID.find(value)?.groupValues?.get(1) ?: STRING_ID.find(value.trim())?.groupValues?.get(1)
            if (id in PLUGIN_IDS) aliases += key.normalized()
        }
        return aliases
    }

    /** A catalog alias as its accessor: Gradle turns `-` and `_` into `.`. */
    private fun String.normalized(): String = replace('-', '.').replace('_', '.')
}

/** Read only git commands in a folder, with a few names of the host env, no prompt and a timeout. */
private class GitReader(
    private val folder: Path,
    env: Map<String, String>,
    private val timeout: Duration,
) {
    private val env = env.filterKeys { it in GIT_ENV || it.startsWith("LC_") }

    /**
     * The first `git` on the `PATH` of [env], the one `loop run` would start (Loop-511), else plain `git`, which the
     * process lookup resolves on Loop's own `PATH`.
     */
    private val git: String =
        env["PATH"]
            .orEmpty()
            .split(':')
            .filter { it.isNotBlank() }
            .map { Path(it, "git") }
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
            ?.toString() ?: "git"

    /**
     * The trimmed standard output, or null when git fails, cannot start or runs past [timeout]. The output goes to a
     * file, not a pipe, so a git that never exits, or leaves a child holding its output, cannot block the read
     * (Loop-511): the wait alone is bounded, and on expiry the process and its descendants are killed.
     */
    fun run(vararg args: String): String? {
        val output =
            try {
                Files.createTempFile("git-output", ".txt")
            } catch (e: IOException) {
                return null
            }
        return try {
            val process =
                ProcessBuilder(listOf(git) + args)
                    .directory(folder.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                    .redirectOutput(output.toFile())
                    .apply {
                        environment().clear()
                        environment().putAll(env)
                        environment()["GIT_TERMINAL_PROMPT"] = "0"
                    }.start()
            if (!process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                null
            } else {
                output.readText().trim().takeIf { process.exitValue() == 0 }
            }
        } catch (e: IOException) {
            null
        } finally {
            output.deleteIfExists()
        }
    }

    private companion object {
        val GIT_ENV = setOf("PATH", "HOME", "LANG", "GIT_CONFIG_NOSYSTEM", "GIT_CONFIG_GLOBAL")
    }
}

/** The text of the starter `WORKFLOW.md` for [choices]. */
internal class StarterWorkflow(
    private val choices: StarterChoices,
    private val found: StarterFound,
    private val host: Host,
) {
    private val mac = InitCommand.isMac(host)

    private val token = if (mac) "keychain:${InitCommand.TOKEN_SERVICE}" else "\$${InitCommand.TOKEN_VARIABLE}"

    private val tokenHelp =
        if (mac) {
            "Read from Loop's keychain file, where loop keychain set ${InitCommand.TOKEN_SERVICE} stores it."
        } else {
            "Read from the variable ${InitCommand.TOKEN_VARIABLE}, exported in the shell that starts loop run."
        }

    fun render(): String =
        buildString {
            append("---\n")
            append("# Written by loop init. The keys are explained in Loop's README and docs/. Check this file with loop doctor.\n")
            append(tracker())
            append(workspace())
            append(sandbox())
            append(agent())
            append(runner())
            append(kinds())
            append("---\n")
            append(prompt())
        }

    private fun tracker(): String =
        when (choices.tracker) {
            StarterTracker.GITHUB ->
                """
                |# The tracker: the issues of ${found.gitHubRepo} on GitHub. Loop works the open ones labeled ready-for-agent.
                |tracker:
                |  kind: github
                |  provider:
                |    repo: ${found.gitHubRepo}
                |    # A fine grained token limited to this repository, with Issues read and write.
                |    # $tokenHelp
                |    token: $token
                |  active_states: [open]
                |  terminal_states: [closed]
                |  required_labels: [ready-for-agent]
                |
                """.trimMargin()
            StarterTracker.FILES ->
                """
                |# The tracker: one Markdown file per issue under ${InitCommand.ISSUES_DIR}. Loop works the todo ones labeled ready-for-agent.
                |tracker:
                |  kind: files
                |  provider:
                |    dir: ${InitCommand.ISSUES_DIR}
                |  active_states: [todo]
                |  terminal_states: [done, canceled]
                |  required_labels: [ready-for-agent]
                |
                """.trimMargin()
        }

    private fun workspace(): String =
        """
        |workspace:
        |  # Each issue gets a clone of this repository there, outside your checkout, on a branch of its own.
        |  root: ../${host.workingDir.fileName}-workspaces
        |  git: clone
        |
        """.trimMargin()

    private fun sandbox(): String {
        if (!mac) {
            return """
                |# This system has no sandbox Loop can use, so the agents, the checks and the hooks run unsandboxed, with
                |# all of your access. Give Loop a user and a machine you are ready to lend to an agent.
                |sandbox:
                |  kind: none
                |
                """.trimMargin()
        }
        val lines = mutableListOf<String>()
        lines += "# The agents, the checks and the hooks run in the macOS Seatbelt sandbox. If it blocks a run, write kind: none"
        lines += "# and restart loop run; the agents then run unsandboxed."
        lines += "sandbox:"
        lines += "  kind: seatbelt"
        val readHome = mutableListOf<String>()
        cliFolders().forEach { readHome += it }
        val android = choices.check.setup == StarterCheck.Android
        val sdk = if (android) androidSdk() else null
        if (choices.check.setup == StarterCheck.Gradle || android) {
            lines += "  # The sandboxed builds get a Gradle home of their own, so no agent writes ~/.gradle, which your own builds run."
            lines += "  env:"
            lines += "    GRADLE_USER_HOME: ~/.gradle-loop"
            if (sdk != null) {
                lines += "    # The Android SDK: the sandboxed builds do not get your own ANDROID_HOME."
                lines += "    ANDROID_HOME: $sdk"
                lines += "    # An Android home of their own, so no agent writes ~/.android, where the debug keystore is."
                lines += "    ANDROID_USER_HOME: ~/.android-loop"
            }
            lines += "  writable:"
            lines += "    - ~/.gradle-loop"
            if (android) lines += "    - ~/.android-loop"
            lines += "  read_only:"
            lines += GRADLE_READ_ONLY.map { "    - $it" }
            readHome += "~/Library/Java/JavaVirtualMachines"
            if (sdk != null) readHome += sdk
        }
        val npm = choices.check.setup is StarterCheck.Npm
        if (npm) {
            lines +=
                "  # The sandboxed processes get an npm cache of their own: the sandbox closes ~/.npm, and npm installs nothing without one."
            lines += "  env:"
            lines += "    NPM_CONFIG_CACHE: ~/.npm-loop"
            lines += "  writable:"
            lines += "    - ~/.npm-loop"
            readHome += nodeFolders()
        }
        if (readHome.isNotEmpty()) {
            val what =
                when {
                    android -> "the agent CLI, the JDKs and the Android SDK"
                    npm -> "the agent CLI and Node"
                    else -> "the agent CLI and the JDKs"
                }
            lines += "  # Folders of your home the sandboxed processes may read: $what."
            lines += "  read_home:"
            lines += readHome.distinct().map { "    - $it" }
        }
        val allow =
            when (choices.check.setup) {
                StarterCheck.Gradle -> GRADLE_HOSTS
                StarterCheck.Android ->
                    GRADLE_HOSTS + "# Google's Maven, for the Android Gradle Plugin and the AndroidX libraries." + GOOGLE_HOSTS
                is StarterCheck.Npm -> listOf("registry.npmjs.org:443")
                else -> emptyList()
            }
        lines += "  # The hosts the sandboxed processes reach, beside the model API of the runner. Add the registries your build uses."
        if (choices.check.setup.gitHubPackages) {
            lines += "  # The packages of Package.swift come from github.com, which stays closed: through it an agent could reach"
            lines += "  # any repository there. To let the builds fetch them, turn the next line into a setting."
            lines += "  # network: { allow: [github.com:443] }"
        } else if (allow.isEmpty()) {
            lines += "  # For example: network: { allow: [registry.example.com:443] }"
        } else {
            lines += "  network:"
            lines += "    allow:"
            lines += allow.map { if (it.startsWith("#")) "      $it" else "      - $it" }
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    /**
     * Loop-552: the Android SDK folder, from `ANDROID_HOME`, else `ANDROID_SDK_ROOT`, else the default of Android Studio
     * on macOS, as `~/...` when it is under the home folder, quoted when YAML would not read it plain.
     */
    private fun androidSdk(): String {
        val given = host.env("ANDROID_HOME") ?: host.env("ANDROID_SDK_ROOT") ?: return DEFAULT_ANDROID_SDK
        val absolute = runCatching { Path(given).toAbsolutePath().normalize() }.getOrNull() ?: return DEFAULT_ANDROID_SDK
        val shown = if (absolute.startsWith(host.home) && absolute != host.home) "~/${host.home.relativize(absolute)}" else "$absolute"
        return if (PLAIN_YAML.matches(shown)) shown else "\"${yamlEscaped(shown)}\""
    }

    /** The folders of the chosen agent CLI under the home folder, as `~/...`, its own and its real file's. */
    private fun cliFolders(): List<String> {
        val cli = found.cli[choices.runner] ?: return emptyList()
        val folders = listOfNotNull(cli.parent, runCatching { cli.toRealPath().parent }.getOrNull())
        return folders.mapNotNull(::underHome)
    }

    /**
     * The folders of a `node` under the home folder, as a version manager such as nvm installs it, as `~/...`: the one on
     * the `PATH`, its real file's, and the global packages beside that one, where npm itself is. Empty for one elsewhere.
     */
    private fun nodeFolders(): List<String> {
        val node = found.node ?: return emptyList()
        val bin = runCatching { node.toRealPath().parent }.getOrNull()
        val packages = bin?.takeIf { it.name == "bin" }?.resolveSibling("lib")?.resolve("node_modules")
        return listOfNotNull(node.parent, bin, packages).mapNotNull(::underHome)
    }

    /** [folder] as `~/...` when it is under the home folder, else null. The home may be reached through a link. */
    private fun underHome(folder: Path): String? {
        val absolute = folder.toAbsolutePath().normalize()
        return listOf(host.home, runCatching { host.home.toRealPath() }.getOrDefault(host.home))
            .firstOrNull { absolute.startsWith(it) && absolute != it }
            ?.let { "~/${it.relativize(absolute)}" }
    }

    private fun agent(): String =
        """
        |agent:
        |  # One agent at a time to start with, ten turns per attempt.
        |  max_concurrent_agents: 1
        |  max_turns: 10
        |
        """.trimMargin()

    private fun runner(): String {
        val runner = choices.runner
        val missing =
            if (found.cli[runner] == null) {
                "# No agent CLI was found on the PATH. Install ${runner.cli}, or name another runner, then run loop doctor.\n"
            } else {
                ""
            }
        val section =
            when (runner) {
                StarterRunner.CLAUDE_CODE -> "  claude-code:\n    command: claude\n"
                StarterRunner.CODEX -> "  codex:\n    command: codex app-server\n"
                StarterRunner.AGY -> "  acp:\n    command: agy acp\n    preset: agy\n    model: $AGY_MODEL\n"
            }
        return missing + "runner:\n  kind: ${runner.kind}\nrunners:\n" + section
    }

    private fun kinds(): String {
        val check =
            when (val c = choices.check) {
                StarterCheck.Xcode ->
                    placeholder(
                        "Set the check command, such as",
                        "xcodebuild test -scheme <scheme> -destination 'platform=iOS Simulator,name=<device>'",
                    )
                StarterCheck.Unknown -> placeholder("Set the check command, the one that builds and tests this project.")
                is StarterCheck.OtherNode ->
                    placeholder(
                        "Set the check command, such as",
                        c.example,
                        "Under the sandbox, also give its cache a folder of its own in sandbox.env and sandbox.writable.",
                    )
                is StarterCheck.Npm if c.command == null ->
                    placeholder(
                        "package.json has no test script, so npm test would always fail. Add one, then set the check command:",
                        c.withTest,
                    )
                StarterCheck.Android ->
                    "        # The unit tests of the debug variant. ./gradlew build also runs lint, which can fail on code\n" +
                        "        # an issue does not touch.\n" +
                        "        - { type: command, run: \"${c.command}\" }\n"
                else -> "        - { type: command, run: \"${yamlEscaped(c.command!!)}\" }\n"
            }
        val pullRequest =
            if (choices.delivery == StarterDelivery.PULL_REQUEST) {
                "      # After your approval, Loop pushes the verified commit and opens a pull request. The token also needs\n" +
                    "      # Contents read and write, Pull requests read and write, and Actions read.\n" +
                    "      pull_request:\n" +
                    "        repo: ${found.gitHubRepo}\n" +
                    "        token: $token\n" +
                    found.baseBranch
                        ?.let { "        # The branch the pull request targets.\n        base: ${yamlWord(it)}\n" }
                        .orEmpty()
            } else {
                ""
            }
        return "# Loop mode: when the agent hands off, Loop runs the checks in its workspace, and delivers only a verified result.\n" +
            "kinds:\n" +
            "  code:\n" +
            "    verify:\n" +
            "      checks:\n" +
            check +
            "    delivery:\n" +
            "      # human: a verified result waits for loop approve <issue>. loop init never turns on auto merge.\n" +
            "      policy: human\n" +
            pullRequest
    }

    /** The check that fails until the user sets the command, under [comment], the lines that say how. */
    private fun placeholder(vararg comment: String): String =
        (comment.toList() + "Until then this check fails, so a first run never passes by accident.")
            .joinToString("") { "        # $it\n" } + "        - { type: command, run: \"$PLACEHOLDER\" }\n"

    private fun prompt(): String {
        val check =
            choices.check.command?.let { "Run `$it` before you hand off: Loop runs it too, and delivers only a result that passes it." }
        return listOfNotNull(
            "You are working on issue {{ issue.identifier }}: {{ issue.title }}.",
            "{{ issue.description }}",
            "Do the work in the current directory, a clone of the repository on a branch of its own, and commit it there. " +
                "Never push, never switch branches and never rewrite history.",
            check,
            "When the work is committed, move the issue to review with Loop's move tool (`mcp__loop__move`, or `loop tool move review`). " +
                "If you need a human to answer a question, comment it with Loop's comment tool, then move the issue to needs_info.",
            "{% if loop.verify_findings %}{% if loop.retry_kind == \"sent_back\" %}" +
                "A human read your last result and sent it back for the reason below. " +
                "Address every point of it, and keep the work it does not mention." +
                "{% else %}Your last result was not accepted. Fix what is named below, without changing or skipping a check." +
                "{% endif %}\n\n{{ loop.verify_findings }}{% endif %}",
            "{% if loop.answer %}A human answered your earlier question:\n\n{{ loop.answer }}{% endif %}",
        ).joinToString("\n\n", postfix = "\n")
    }

    /** [text] as a YAML string, quoted unless it is a plain word no YAML reader takes for a number, a boolean or null. */
    private fun yamlWord(text: String): String =
        if (YAML_WORD.matches(text) && text.lowercase() !in YAML_KEYWORDS) text else "\"${yamlEscaped(text)}\""

    private fun yamlEscaped(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"")

    private companion object {
        const val PLACEHOLDER = "echo 'set the check command' >&2; exit 1"
        const val AGY_MODEL = "gemini-4-neon-high"
        const val DEFAULT_ANDROID_SDK = "~/Library/Android/sdk"
        val PLAIN_YAML = Regex("[A-Za-z0-9_./~+-]+")
        val YAML_WORD = Regex("[A-Za-z][A-Za-z0-9_./-]*")
        val YAML_KEYWORDS = setOf("true", "false", "yes", "no", "on", "off", "y", "n", "null")
        val GRADLE_HOSTS = listOf("repo.maven.apache.org:443", "\"*.gradle.org\"")
        val GOOGLE_HOSTS = listOf("dl.google.com:443", "maven.google.com:443")
        val GRADLE_READ_ONLY =
            listOf(
                "~/.gradle/init.d",
                "~/.gradle/gradle.properties",
                "~/.gradle-loop/init.d",
                "~/.gradle-loop/init.gradle",
                "~/.gradle-loop/init.gradle.kts",
                "~/.gradle-loop/gradle.properties",
            )
    }
}
