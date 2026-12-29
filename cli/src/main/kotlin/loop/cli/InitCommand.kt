package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import loop.api.HostGit
import loop.cli.starter.ActionsWorkflows
import loop.cli.starter.AutoMergeAnswer
import loop.cli.starter.AutoMergeQuestion
import loop.cli.starter.CustomTool
import loop.cli.starter.DeliveryBlock
import loop.cli.starter.IosUiTestMode
import loop.cli.starter.ProjectFolder
import loop.cli.starter.ProjectTests
import loop.cli.starter.Read
import loop.cli.starter.SANDBOX_TEXT
import loop.cli.starter.StarterCheck
import loop.cli.starter.TestLanguageFinder
import loop.cli.starter.XcodeFiles
import loop.cli.starter.XcodeProject
import loop.cli.starter.isMachO
import loop.cli.starter.joinedWith
import loop.cli.starter.starterCheck
import loop.cli.starter.tokenPermissions
import loop.cli.starter.toolFolders
import loop.cli.starter.typesWithNoCheck
import loop.cli.starter.underHome
import loop.cli.starter.yamlComment
import loop.cli.starter.yamlEscaped
import loop.cli.starter.yamlQuoted
import loop.cli.starter.yamlValue
import loop.cli.starter.yamlWord
import loop.core.verify.WorkspaceGit
import loop.core.workspace.CloneGitVersion
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * `loop init` (r1-08): writes a commented starter `WORKFLOW.md` in the working folder, then runs `loop doctor` on it.
 * It asks for the tracker, the runner and the check command, each with a default read from the folder: the git remote, the
 * agent CLIs on the `PATH` and the build files. At a terminal, it asks two more questions about a tool that no project type
 * knows, see [CustomTool]. Then it asks who merges: on macOS whether Loop may merge low risk changes by itself, see
 * [AutoMergeQuestion], elsewhere for the delivery, with no auto merge. With the `github` tracker, it asks last whether GitHub
 * should notify the user, see [InitGitHubApp] (Loop-641). `--yes` takes every default and reads nothing. On
 * macOS the file also has the readiness section, the acceptance commands and the guards, with the languages of the tests it
 * finds. It refuses to replace an existing `WORKFLOW.md` unless given `--force`. Tokens are `keychain:` references on macOS
 * and `$NAME` references elsewhere, where the keychain does not exist; the sandbox is `seatbelt` on macOS and `none`
 * elsewhere. Exits 0 once the file is written, whatever the doctor finds: a token not stored yet is the usual state of a new
 * project, and the last lines say how to store it.
 */
class InitCommand(
    private val host: Host,
    /** The executable [name] on the `PATH`, or null; tests give a fake lookup. */
    private val tool: (name: String) -> Path? = { name -> DoctorMachine.of(host).tool(name) },
    /** The `loop doctor` that checks the new file, given its path as its one argument; tests give a stand in. */
    private val doctor: () -> CliktCommand = { DoctorCommand(host) },
    /** How long each read only git command of init may run before it is killed (Loop-511); tests give a short one. */
    private val gitTimeout: Duration = GIT_TIMEOUT,
    /** Forgets what a person typed before a question was there; tests count the calls. */
    private val dropTypedAhead: () -> Unit = { dropPending(System.`in`) },
    /** Installed iOS simulator runtime versions on this Mac (such as `"18.4"`), or null to skip the runtime check; tests inject a fake. */
    private val iosRuntimes: () -> List<String>? = {
        if (isMac(host)) XcodeFiles.installedIosRuntimes(host.rawEnv)?.map { it.toString() } else null
    },
    /** What the setup of a GitHub App reaches; tests give a fake GitHub and browser. */
    private val gitHubApp: GitHubAppTools = GitHubAppTools(),
) : GuardedCommand("init", host) {
    private val yes by option(
        "--yes",
        "-y",
        help = "Take every default, ask nothing. On macOS, this turns on auto merge, unless loop init had to guess",
    ).flag()

    private val force by option("--force", help = "Replace an existing WORKFLOW.md").flag()

    private val noAutoMerge by option("--no-auto-merge", help = "Keep auto merge off, with no question about it").flag()

    private val noGitHubApp by option(
        "--no-github-app",
        help = "Post on GitHub with your token, with no question about a GitHub App",
    ).flag()

    private val noBrowser by option("--no-browser", help = "Print the links of the GitHub App instead of opening the browser").flag()

    override fun help(context: Context): String =
        "Write a starter WORKFLOW.md in this folder from what it finds there, then run loop doctor on it"

    private val page by lazy { Page(terminal, host.rawEnv, ::redact, prompt = { echo(it, trailingNewline = false) }) { echo(it) } }

    override fun body(scope: RedactorScope) {
        val folder = host.workingDir
        val path = folder.resolve(WORKFLOW)
        if (Files.exists(path) && !force) fail("$path exists, give --force to replace it")
        page.header("loop init", folder.fileName?.toString())
        val found = page.during(ReadProject) { StarterFound.read(folder, host, tool, gitTimeout, ::parsedRuntimes) }
        val oldApps = if (Files.exists(path)) appsOf(path) else emptyList()
        val choices = ask(found, oldApps, scope)
        val text = StarterWorkflow(choices, found, host).render()
        try {
            Files.writeString(path, text)
            if (choices.tracker == StarterTracker.FILES) Files.createDirectories(folder.resolve(ISSUES_DIR))
        } catch (e: IOException) {
            fail("cannot write $path: ${e.sentence()}")
        }
        val summary = "the ${choices.tracker.word} tracker, the ${choices.runner.kind} runner, ${choices.checkSummary()}"
        page.done("Wrote $path: $summary, ${deliverySummary(choices, found)}.")
        if (!found.gitRepository) {
            page.warn("$folder is not a git repository with a commit, which the clone workspaces need.")
            page.say("Run git init and commit, then run loop doctor.")
        }
        olderGitLines(found.gitVersion).forEachIndexed { index, line -> if (index == 0) page.warn(line) else page.say(line) }
        page.say("Running loop doctor on it.")
        val doctor = runDoctor(path)
        val signedIn = (doctor as? RunnerSignInReport)?.runnerSignedIn == true
        page.title("Next steps")
        page.steps(nextSteps(choices, found, signedIn))
        (doctor as? PartsReport)?.printParts()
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

    /** The delivery in the line on the written file. On macOS it says who merges. */
    private fun deliverySummary(
        choices: StarterChoices,
        found: StarterFound,
    ): String =
        when {
            choices.delivery == StarterDelivery.AUTO_MERGE ->
                if (found.tests.languages.isEmpty()) {
                    "auto merge held until Loop can read your tests"
                } else {
                    "auto merge on for low risk changes into ${found.baseBranch}"
                }
            isMac(host) -> "${choices.delivery.summary}, auto merge off"
            else -> choices.delivery.summary
        }

    /** The GitHub Apps of the file at [path], which init replaces, with a line when Loop cannot read them. */
    private fun appsOf(path: Path): List<WorkflowGitHubApp> {
        val text =
            try {
                Files.readString(path)
            } catch (e: IOException) {
                page.warn("Loop cannot read the $WORKFLOW before, so it takes no GitHub App from it: ${e.sentence()}.")
                return emptyList()
            }
        return WorkflowGitHubApps.of(text).getOrElse {
            page.warn("Loop cannot read the $WORKFLOW before, so it takes no GitHub App from it: ${it.sentence()}.")
            emptyList()
        }
    }

    private fun ask(
        found: StarterFound,
        oldApps: List<WorkflowGitHubApp>,
        scope: RedactorScope,
    ): StarterChoices {
        if (isMac(host)) {
            page.title("Sandbox")
            page.text(SANDBOX_TEXT)
            if (!yes) page.gap()
        }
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
        val check = askCheck(found)
        val delivery = if (isMac(host)) askAutoMerge(found, tracker, runner, check) else askDelivery(found)
        return StarterChoices(tracker, runner, check, delivery, askGitHubApp(found, tracker, oldApps, scope))
    }

    /**
     * Loop-641: the GitHub App that Loop posts as, null for the token. An App of [oldApps] counts only for the same owner on
     * github.com, since a private App installs only on the account that owns it.
     */
    private fun askGitHubApp(
        found: StarterFound,
        tracker: StarterTracker,
        oldApps: List<WorkflowGitHubApp>,
        scope: RedactorScope,
    ): StarterApp? {
        val repo = found.gitHubRepo.takeIf { tracker == StarterTracker.GITHUB }
        val old =
            oldApps.firstOrNull { app ->
                !app.enterprise && repo != null && app.repo?.substringBefore('/').equals(repo.substringBefore('/'), ignoreCase = true)
            }
        if (old == null) {
            oldApps.firstOrNull()?.let {
                page.say("The new $WORKFLOW does not use the GitHub App ${it.clientId} of the file before.")
                if (it.literalKey) {
                    page.warn(
                        "That file held the private key of the App. If you have no other copy, make a new key on the page of the App.",
                    )
                }
            }
        }
        if (repo == null) return null
        val setup = GitHubAppSetup(host, gitHubApp.transport, gitHubApp.browse, gitHubApp.timeout, scope, page, page::warn)
        val lines =
            object : InitGitHubApp.Terminal {
                override val page = this@InitCommand.page

                override fun ask(
                    question: String,
                    default: String?,
                ): String? {
                    page.ask(question, default)
                    return readAnswer()
                }

                override fun dropTypedAhead() = this@InitCommand.dropTypedAhead()
            }
        val app = InitGitHubApp(host, gitHubApp, setup, noBrowser, repo, old, lines)
        return when {
            noGitHubApp -> app.refused()
            yes || !typed() -> app.unasked()
            else -> app.ask()
        }
    }

    /** Whether a person reads the text and types the answers. With the output in a file, nobody saw the text. */
    private fun typed(): Boolean = terminal.terminalInfo.inputInteractive && terminal.terminalInfo.outputInteractive

    /** The delivery with no sandbox, where init never offers auto merge. */
    private fun askDelivery(found: StarterFound): StarterDelivery {
        if (noAutoMerge) page.warn("--no-auto-merge changes nothing here: loop init turns on auto merge only on macOS.")
        if (found.gitHubRepo == null) return StarterDelivery.HUMAN
        val question = "Delivery, human for your approval or pull-request for a pull request after it"
        return choose(question, listOf(StarterDelivery.HUMAN, StarterDelivery.PULL_REQUEST), StarterDelivery.HUMAN) { it.word }
    }

    /**
     * Who merges: Loop after a yes to [AutoMergeQuestion], else the user, on GitHub when the repository is there. After a
     * guess of init, see [AutoMergeQuestion.guesses], only a typed yes turns auto merge on: `--yes` and Return do not.
     */
    private fun askAutoMerge(
        found: StarterFound,
        tracker: StarterTracker,
        runner: StarterRunner,
        check: StarterCheck,
    ): StarterDelivery {
        page.gap()
        val repo = found.gitHubRepo
        val base = found.baseBranch
        val off = if (repo == null) StarterDelivery.HUMAN else StarterDelivery.PULL_REQUEST
        val reason =
            when {
                noAutoMerge -> "Auto merge is off, because of --no-auto-merge."
                repo == null && found.remote == null ->
                    "Auto merge is off: Loop found no GitHub remote for this folder. Add one, then run loop init --force."
                repo == null ->
                    "Auto merge is off: Loop looks only at the remote ${found.remote} here, and it is not on github.com. " +
                        "To use auto merge, name your GitHub remote origin, then run loop init --force."
                check.noAutoMerge != null -> check.noAutoMerge
                base == null ->
                    "Auto merge is off: Loop cannot tell your main branch. Check out a branch, then run loop init --force."
                else -> null
            }
        // The user chose what a typed command tests.
        val types = if (check.fromUser) emptyList() else found.untestedTypes
        val guesses = AutoMergeQuestion.guesses(types, base.takeIf { found.baseGuessed }, found.remote, yes)
        val on =
            when {
                reason != null || repo == null || base == null -> {
                    reason?.let(page::warn)
                    false
                }
                yes && guesses.isNotEmpty() -> {
                    guesses.forEach(page::warn)
                    false
                }
                else -> agrees(AutoMergeQuestion(repo, base, tracker, runner, check, found.tests, found.workflows), guesses)
            }
        if (on && found.tests.languages.isEmpty()) AutoMergeQuestion.HELD.forEach(page::warn)
        page.gap()
        return if (on) StarterDelivery.AUTO_MERGE else off
    }

    /**
     * Whether the user lets Loop merge by itself, asked once the whole text is printed. `--yes` is a yes. With [guesses],
     * their lines come before the question, and its default answer is no.
     */
    private fun agrees(
        autoMerge: AutoMergeQuestion,
        guesses: List<String>,
    ): Boolean {
        page.text(autoMerge.text(), titled = true, risk = AutoMergeQuestion.RISK)
        if (yes) {
            page.say("Auto merge is on, because --yes agrees to it. To keep it off, run loop init --force --yes --no-auto-merge.")
            return true
        }
        val typed = typed()
        // A Return that was typed ahead answers nothing the person read.
        if (typed) dropTypedAhead()
        guesses.forEach(page::warn)
        val sure = guesses.isEmpty()
        while (true) {
            page.ask(autoMerge.question, if (sure) "yes" else "no")
            when (val answer = AutoMergeQuestion.answer(readAnswer(), typed && sure)) {
                AutoMergeAnswer.Yes -> return true
                is AutoMergeAnswer.No -> {
                    answer.reason?.let(page::warn)
                    return false
                }
                AutoMergeAnswer.Unclear -> page.again("Answer yes or no.")
            }
        }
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
            page.ask(question, word(default))
            val answer = readAnswer()?.lowercase()
            if (answer.isNullOrEmpty()) return default
            options.firstOrNull { word(it).lowercase() == answer || answer in aliases(word(it)) }?.let { return it }
            page.again("Answer ${words.joinedWith("or")}.")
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

    private fun askCheck(found: StarterFound): StarterCheck {
        val default = found.check
        if (yes) return default
        val plan = default.iosPlan
        if (plan != null) {
            return askIosCheck(default, plan)
        }
        val shown = default.displaySummary ?: "none found, a placeholder that fails until you set it"
        page.ask("Check command, which builds and tests the project", shown)
        val answer = readAnswer() ?: return default
        val isDefault = answer.isEmpty() || answer == default.command
        val check = if (isDefault) default else default.typed(answer, ProjectFolder(host.workingDir, host, ::parsedRuntimes, tool))
        return if (check.custom && terminal.terminalInfo.inputInteractive) askTool(check, found.baseBranch) else check
    }

    /** The installed iOS simulator runtimes as versions, or null to skip the runtime check. */
    private fun parsedRuntimes(): List<XcodeFiles.IosVersion>? = iosRuntimes()?.mapNotNull(XcodeFiles.IosVersion::parse)

    /** Interactive iOS scheme and 3-mode UI test selection for a ready Xcode project. */
    private fun askIosCheck(
        default: StarterCheck,
        plan: XcodeProject.XcodePlan.Ready,
    ): StarterCheck {
        val folder = ProjectFolder(host.workingDir, host, ::parsedRuntimes, tool)
        val schemeOptions = (plan.sharedSchemes + plan.appTargets).distinct()
        val chosenScheme =
            when {
                plan.defaultScheme != null -> plan.defaultScheme
                schemeOptions.isEmpty() -> null
                else -> {
                    // The question names each scheme: its default alone would hide the others.
                    val question = "Xcode scheme to build and test, ${schemeOptions.joinedWith("or")}"
                    choose(question, schemeOptions, schemeOptions.first()) { it }
                }
            }
        val effectivePlan =
            if (chosenScheme != null && chosenScheme != plan.defaultScheme) {
                XcodeProject.forScheme(XcodeFiles(folder), plan, chosenScheme)
            } else {
                plan
            }
        val chosenMode =
            if (effectivePlan.hasUiTests) {
                page.gap()
                page.text(XcodeProject.UI_TEST_MODE_TEXT)
                choose("iOS UI test mode, sandboxed, unconfined or none", IosUiTestMode.entries, IosUiTestMode.SANDBOXED) { it.word }
            } else {
                IosUiTestMode.NONE
            }
        val configured = XcodeProject.starterCheckFor(effectivePlan, chosenScheme, chosenMode, folder)
        val shown = configured.displaySummary ?: "none found, a placeholder that fails until you set it"
        page.ask("Check command, or Return to keep", shown)
        val answer = readAnswer() ?: return configured
        return if (answer.isEmpty() || answer == configured.command) {
            configured
        } else {
            configured.typed(answer, folder)
        }
    }

    /**
     * What the sandbox needs for the tool of [check], which no project type knows, asked at a terminal only: the hosts of
     * its packages and its cache. An empty answer skips a question. The end of input at the first one leaves [check] as
     * it is with no terminal.
     */
    private fun askTool(
        check: StarterCheck,
        baseBranch: String?,
    ): StarterCheck {
        // Without a sandbox, no host is closed and no cache is apart.
        if (!isMac(host)) {
            return check.withTool(guards = CustomTool.guardsExample(baseBranch?.let(::yamlWord)))
        }
        val custom = CustomTool(host, tool)
        page.say("Loop does not know the build tool of this project. Two questions for its sandbox follow, Return skips each.")
        val hosts =
            askMore("Package hosts the build downloads from, such as registry.example.com:443, separated by commas", custom::hosts)
                ?: return check
        val cache = askMore("Cache variable of the tool, such as TOOL_CACHE_DIR, to give it a folder of its own", custom::cache)
        return check.withTool(
            guards = CustomTool.testsExample(),
            sandbox = custom.sandbox(check.command, hosts, cache.orEmpty()),
            nextSteps = custom.closedTool(check.command),
        )
    }

    /** The list that [read] gives of the answer to [question], asked again while it refuses it; null at the end of input. */
    private fun <T> askMore(
        question: String,
        read: (String) -> Read<List<T>>,
    ): List<T>? {
        while (true) {
            page.ask(question, "none")
            val answer = readAnswer() ?: return null
            if (answer.isEmpty() || answer.lowercase() == "none") return emptyList()
            when (val given = read(answer)) {
                is Read.Given -> return given.value
                is Read.Refused -> page.again("${given.reason}.")
            }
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
     * the doctor back for what its run found, the sign in of the runner (Loop-545) and the parts that are on, so init
     * makes no second probe.
     */
    private fun runDoctor(path: Path): CliktCommand {
        val command = doctor()
        (command as? PartsReport)?.partsHeld = true
        command.context { terminal = this@InitCommand.terminal }
        try {
            command.parse(listOf(path.toString()))
        } catch (e: ProgramResult) {
            // The doctor's lines already say what failed and how to fix it.
        }
        return command
    }

    /**
     * The token to store or export when it is missing, with where to make it and its permissions (Loop-516), then the
     * check command to set when the check is the placeholder and the lines of the project type, or what is not set up for
     * a tool no type knows, then the sign in of a sandboxed runner unless the doctor found it [signedIn] (Loop-545), then the
     * first issue and the run.
     */
    private fun nextSteps(
        choices: StarterChoices,
        found: StarterFound,
        signedIn: Boolean,
    ): List<Step> {
        val steps = mutableListOf<Step>()
        choices.app?.let { steps += appSteps(it, found) }
        if (choices.needsToken()) {
            if (isMac(host)) {
                if (host.keychain.read(TOKEN_SERVICE).isFailure) {
                    val command =
                        if (host.keychain.writable().isSuccess) {
                            "loop keychain set $TOKEN_SERVICE"
                        } else {
                            "loop keychain init, then loop keychain set $TOKEN_SERVICE"
                        }
                    steps +=
                        Step(
                            "The GitHub token is not stored yet. Store it with $command.",
                            listOf(
                                "Make a fine grained GitHub token at $TOKEN_PAGE, limited to ${found.gitHubRepo}.",
                                "Give it ${tokenPermissions(choices.tracker)}.",
                            ),
                        )
                }
            } else if (host.env(TOKEN_VARIABLE) == null) {
                steps +=
                    Step(
                        "The GitHub token is not set. Export it in the shell that starts loop run: export $TOKEN_VARIABLE=<token>.",
                        KeychainSetCommand.TOKEN_HELP,
                    )
            }
        }
        if (!choices.check.hasCheck) {
            steps += Step("The check is a placeholder that fails. Set the check command in $WORKFLOW before the first run.")
        }
        steps += choices.check.nextSteps.map { Step(it) }
        if (choices.check.sandbox.gitIdentity && found.gitIdentity == null) {
            steps +=
                Step(
                    "Set your name and your email in sandbox.env of $WORKFLOW, where the comment asks: the commits of the agent need them.",
                )
        }
        if (choices.check.custom) {
            val missing = CustomTool.nextSteps(choices.check, isMac(host), found.tests.languages.isNotEmpty())
            if (missing.isNotEmpty()) steps += Step(missing.first(), missing.drop(1))
        }
        val auto = choices.delivery == StarterDelivery.AUTO_MERGE
        steps += XcodeProject.nextSteps(choices.check, autoMerge = auto).map { Step(it, note = true) }
        if (auto) steps += AutoMergeQuestion.unknownFiles(choices.check).map { Step(it) }
        if (isMac(host) && !signedIn) steps += Step("Sign the agent in for the sandbox with loop sign-in ${choices.runner.signIn}.")
        steps +=
            if (isMac(host)) {
                firstIssue(choices, found)
            } else if (choices.tracker == StarterTracker.GITHUB) {
                // Loop-518: a new repository has no ready-for-agent label, and Loop never creates it.
                listOf(
                    Step(
                        "Then create the label ready-for-agent on the repository when it is missing, put it on an issue and run " +
                            "loop run --once.",
                    ),
                )
            } else {
                listOf(Step("Then label an issue ready-for-agent and run loop run --once."))
            }
        return steps
    }

    /** Loop-641: the key to give to Loop, when it is in a variable, and the App to install, when it is not installed. */
    private fun appSteps(
        app: StarterApp,
        found: StarterFound,
    ): List<Step> {
        val variable = app.privateKey.takeIf { it.startsWith("$") }?.removePrefix("$")
        val key =
            when {
                variable == null -> emptyList()
                app.keyFile != null ->
                    listOf(
                        Step(
                            "Give the key of the GitHub App to Loop: run this line in the shell that starts loop run.",
                            copy = "  ${GitHubAppSetup.exportLine(app.keyFile)}",
                        ),
                    )
                host.env(variable) == null ->
                    listOf(Step("Export $variable, the private key of the GitHub App, in the shell that starts loop run."))
                else -> emptyList()
            }
        return key + listOfNotNull(app.installUrl?.let { Step("Install the GitHub App on ${found.gitHubRepo} at $it") })
    }

    /** The first issue on macOS, where Loop works only one with acceptance criteria, then the run and who merges. */
    private fun firstIssue(
        choices: StarterChoices,
        found: StarterFound,
    ): List<Step> {
        val gitHub = choices.tracker == StarterTracker.GITHUB
        val issue = if (gitHub) "an issue" else "an issue file under $ISSUES_DIR"
        val label = if (gitHub) "the label" else "the label ready-for-agent"
        val steps = mutableListOf<Step>()
        // Loop-518: a new repository has no ready-for-agent label, and Loop never creates it.
        if (gitHub) steps += Step("Create the label ready-for-agent on the repository when it is missing.")
        val auto = choices.delivery == StarterDelivery.AUTO_MERGE
        steps +=
            Step(
                "Write $issue with a section \"## Acceptance criteria\". Give each criterion a command, such as: " +
                    "- [ ] `test -f hello.txt` passes",
                listOfNotNull("A criterion with no command is fine, but its result then waits for loop approve <issue>.".takeIf { auto }),
            )
        steps += Step("Put $label on the issue, run loop doctor, then loop run.")
        if (!auto) {
            val merge = " Loop then opens the pull request, and you merge it on GitHub.".takeIf { found.gitHubRepo != null }
            steps += Step("Each verified result waits for loop approve <issue>." + merge.orEmpty(), note = true)
            if (found.gitHubRepo != null && found.baseBranch != null && choices.check.noAutoMerge == null) {
                steps += Step("To turn auto merge on, run loop init --force and answer yes. It replaces $WORKFLOW.", note = true)
            }
        }
        return steps
    }

    internal companion object {
        const val WORKFLOW = "WORKFLOW.md"
        const val ISSUES_DIR = ".loop/issues"
        const val TOKEN_SERVICE = "github-token"
        const val TOKEN_VARIABLE = "GITHUB_TOKEN"
        const val TOKEN_PAGE = "https://github.com/settings/personal-access-tokens/new"

        /** Reads what waits in [input], and never blocks. Loop reads answers byte by byte, so no other buffer holds a part. */
        fun dropPending(input: InputStream) {
            while (input.available() > 0) input.read()
        }

        /** The longest a read only git command of init runs before it is killed. */
        val GIT_TIMEOUT = 10.seconds

        fun isMac(host: Host): Boolean = host.osName.startsWith("Mac")
    }
}

/** What `loop init` does before its first question. */
private object ReadProject : LiveStep {
    override val text = "Reading the project"
    override val slow = "it has many files"
}

internal enum class StarterTracker(
    val word: String,
    /** The terminal state of an issue whose pull request is merged. */
    val mergedState: String,
) {
    GITHUB("github", "closed"),
    FILES("files", "done"),
}

internal enum class StarterRunner(
    /** The `runner.kind`. */
    val kind: String,
    /** The CLI looked up on the `PATH`. */
    val cli: String,
    /** The argument of `loop sign-in`. */
    val signIn: String,
    /** The model of the merge risk reviewer that runs on the same CLI, so that one sign in is enough. */
    val reviewer: String,
) {
    CLAUDE_CODE("claude-code", "claude", "claude-code", "sonnet"),
    CODEX("codex-app-server", "codex", "codex", "gpt-6.1-sol"),
    AGY("acp", "agy", "agy", "gemini-4-neon-high"),
}

internal enum class StarterDelivery(
    val word: String,
    val summary: String,
) {
    HUMAN("human", "delivered on your approval"),
    PULL_REQUEST("pull-request", "delivered as a pull request on your approval"),

    /** Loop merges a low risk pull request by itself. Only [AutoMergeQuestion] gives it. */
    AUTO_MERGE("auto-merge", "auto merge on"),
}

internal class StarterChoices(
    val tracker: StarterTracker,
    val runner: StarterRunner,
    val check: StarterCheck,
    val delivery: StarterDelivery,
    /** The GitHub App that Loop posts as, null with a token. Only the `github` tracker has one. */
    val app: StarterApp? = null,
) {
    fun needsToken(): Boolean = app == null && (tracker == StarterTracker.GITHUB || delivery != StarterDelivery.HUMAN)

    fun checkSummary(): String = check.displaySummary?.let { "the check $it" } ?: "a placeholder check that fails until you set it"
}

/** The name and the email that git gives the commits of the user. */
internal data class GitIdentity(
    val name: String,
    val email: String,
)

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
    /** The name of the git remote that [gitHubRepo] is read from, or null with no remote. */
    val remote: String? = null,
    /** [baseBranch] as a name that git finds in this repository, for the guards, which compare with it here. */
    val guardsBase: String? = baseBranch,
    /** The tests that the deny guards can read, looked for on macOS only: the Linux file has no guards. */
    val tests: ProjectTests = ProjectTests.NONE,
    /** The workflows that run for a pull request to [baseBranch], read on macOS only, for auto merge. */
    val workflows: ActionsWorkflows = ActionsWorkflows(emptyList(), emptyList()),
    /** The `user.name` and `user.email` that git has here, read only for a check whose sandbox needs them, else null. */
    val gitIdentity: GitIdentity? = null,
    /** The other types of project at the top of the folder with tests, which [check] does not run, see [typesWithNoCheck]. */
    val untestedTypes: List<String> = emptyList(),
    /**
     * Whether [baseBranch] is a guess: the fetched `main` or `master` of [remote], which has no recorded default branch,
     * when it is not the current branch. On a detached HEAD, it is a guess too.
     */
    val baseGuessed: Boolean = false,
) {
    companion object {
        fun read(
            folder: Path,
            host: Host,
            tool: (String) -> Path?,
            gitTimeout: Duration = InitCommand.GIT_TIMEOUT,
            iosRuntimes: () -> List<XcodeFiles.IosVersion>? = { null },
        ): StarterFound {
            val git = GitReader(folder, host.rawEnv, gitTimeout)
            val top = git.run("rev-parse", "--show-toplevel")?.let { runCatching { Path(it).toRealPath() }.getOrNull() }
            val isTop = top != null && top == runCatching { folder.toRealPath() }.getOrNull()
            val hasCommit = isTop && git.run("rev-parse", "--verify", "--quiet", "HEAD") != null
            val remote = if (isTop) remoteOf(git) else null
            val recordedBranch = if (isTop) recordedBranchOf(git, remote) else null
            val fetchedBranch = recordedBranch ?: if (isTop) fetchedMainOf(git, remote) else null
            val currentBranch = if (isTop) git.run("symbolic-ref", "--quiet", "--short", "HEAD") else null
            val tests =
                if (isTop && InitCommand.isMac(host)) {
                    TestLanguageFinder(WorkspaceGit(host.rawEnv, git.executable, gitTimeout)).find(folder)
                } else {
                    ProjectTests.NONE
                }
            val baseBranch = fetchedBranch ?: currentBranch
            val project = ProjectFolder(folder, host, iosRuntimes, tool)
            val check = project.starterCheck()
            return StarterFound(
                gitHubRepo = remote?.let { git.run("remote", "get-url", "--", it) }?.let(::gitHubRepoOf),
                gitRepository = hasCommit,
                cli = StarterRunner.entries.associateWith { tool(it.cli) },
                check = check,
                gitVersion = git.run("version"),
                baseBranch = baseBranch,
                remote = remote,
                guardsBase = if (isTop) guardsBaseOf(git, remote, fetchedBranch) ?: currentBranch else null,
                tests = tests,
                workflows =
                    when {
                        !InitCommand.isMac(host) -> ActionsWorkflows(emptyList(), emptyList())
                        currentBranch == baseBranch -> ActionsWorkflows.of(folder, baseBranch)
                        // The folder has the files of another branch.
                        else -> ActionsWorkflows.UNKNOWN
                    },
                gitIdentity = if (check.sandbox.gitIdentity) gitIdentityOf(git) else null,
                untestedTypes = project.typesWithNoCheck(),
                baseGuessed = recordedBranch == null && fetchedBranch != null && fetchedBranch != currentBranch,
            )
        }

        /** The name and the email of the user's commits here, or null when git has not both. */
        private fun gitIdentityOf(git: GitReader): GitIdentity? {
            val name = git.run("config", "user.name")?.takeIf { it.isNotBlank() } ?: return null
            val email = git.run("config", "user.email")?.takeIf { it.isNotBlank() } ?: return null
            return GitIdentity(name, email)
        }

        /**
         * The name that git resolves here for the [fetched] default branch of [remote]: its own, or its fetched copy when
         * only that one exists, since the user never checked it out. With neither, as when nothing was fetched or the
         * remote renamed its branch, the local `main` or `master`, since a feature branch may be checked out, or null.
         */
        private fun guardsBaseOf(
            git: GitReader,
            remote: String?,
            fetched: String?,
        ): String? =
            when {
                fetched != null && git.exists("refs/heads/$fetched") -> fetched
                fetched != null && git.exists("refs/remotes/$remote/$fetched") -> "$remote/$fetched"
                else -> MAIN_BRANCHES.firstOrNull { git.exists("refs/heads/$it") }
            }

        /** The default branch of [remote] as the last clone or `git remote set-head` recorded it, or null. */
        private fun recordedBranchOf(
            git: GitReader,
            remote: String?,
        ): String? =
            remote?.let { "refs/remotes/$it/" }?.let { refs ->
                git
                    .run("symbolic-ref", "--quiet", "${refs}HEAD")
                    ?.takeIf { it.startsWith(refs) }
                    ?.removePrefix(refs)
            }

        /** The fetched `main` or `master` of [remote], tried when git recorded no default branch, or null. */
        private fun fetchedMainOf(
            git: GitReader,
            remote: String?,
        ): String? = remote?.let { name -> MAIN_BRANCHES.firstOrNull { git.exists("refs/remotes/$name/$it") } }

        private fun GitReader.exists(ref: String): Boolean = run("rev-parse", "--verify", "--quiet", ref) != null

        /** The usual names of a default branch, in the order Loop tries them. */
        private val MAIN_BRANCHES = listOf("main", "master")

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
    }
}

/**
 * The trimmed standard output of [command], or null when it fails, cannot start or runs past [timeout]. The output goes to a
 * file, not a pipe, so a process that never exits, or leaves a child holding its output, cannot block the read
 * (Loop-511): the wait alone is bounded, and on expiry the process and its descendants are killed.
 */
internal fun outputOf(
    command: List<String>,
    folder: Path,
    env: Map<String, String>,
    timeout: Duration,
): String? {
    val output =
        try {
            Files.createTempFile("loop-output", ".txt")
        } catch (e: IOException) {
            return null
        }
    return try {
        val process =
            ProcessBuilder(command)
                .directory(folder.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .redirectOutput(output.toFile())
                .apply {
                    environment().clear()
                    environment().putAll(env)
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
    val executable: String =
        env["PATH"]
            .orEmpty()
            .split(':')
            .filter { it.isNotBlank() }
            .map { Path(it, "git") }
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
            ?.let(HostGit::binary)
            ?.toString() ?: "git"

    /** The trimmed standard output of git, or null when it fails, cannot start or runs past [timeout]. */
    fun run(vararg args: String): String? = outputOf(listOf(executable) + args, folder, env + ("GIT_TERMINAL_PROMPT" to "0"), timeout)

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

    private val app = choices.app

    private val token = if (mac) "keychain:${InitCommand.TOKEN_SERVICE}" else "\$${InitCommand.TOKEN_VARIABLE}"

    /** Whether the user agreed to auto merge and Loop reads no test: without `deny`, the engine holds each result. */
    private val held = choices.delivery == StarterDelivery.AUTO_MERGE && found.tests.languages.isEmpty()

    private val permissions = if (mac) tokenPermissions(choices.tracker) else "Issues read and write"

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
            append(channel())
            append(workspace())
            append(sandbox())
            append(agent())
            append(budgets())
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
                |${credential().joinToString("\n") { "    $it" }}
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

    /** The token, or the GitHub App that Loop posts as (Loop-641). */
    private fun credential(): List<String> {
        if (app == null) {
            return listOf("# A fine grained token limited to this repository, with $permissions.", "# $tokenHelp", "token: $token")
        }
        val place =
            if (app.privateKey.startsWith("$")) {
                "the variable ${app.privateKey.drop(1)}, exported in the shell that starts loop run"
            } else {
                "Loop's keychain file"
            }
        val key = if (PLAIN_REFERENCE.matches(app.privateKey)) app.privateKey else yamlQuoted(app.privateKey)
        return listOf(
            "# The GitHub App that Loop posts as, so that GitHub notifies you. See Loop's docs/github-app.md.",
            "app_client_id: ${yamlWord(app.clientId)}",
            "# Read from $place.",
            "app_private_key: $key",
        )
    }

    /** The people that the GitHub App notifies, nothing with a token. */
    private fun channel(): String {
        if (app == null) return ""
        return "channel:\n" +
            "  # The GitHub logins that Loop mentions when an issue needs you. Loop trusts the issues and the comments that they write.\n" +
            "  approvers: [${app.approvers.joinToString(", ") { yamlWord(it) }}]\n"
    }

    private fun workspace(): String {
        val root = "../${host.workingDir.fileName}-workspaces"
        val hooks =
            choices.check.afterCreateHook
                ?.let { cmd ->
                    "hooks:\n  after_create: ${yamlQuoted(cmd)}\n\n"
                }.orEmpty()
        // The Linux file stays as it is for each user, so only macOS quotes a name that YAML would misread.
        return """
            |workspace:
            |  # Each issue gets a clone of this repository there, outside your checkout, on a branch of its own.
            |  root: ${if (mac && !PLAIN_ROOT.matches(root)) yamlQuoted(root) else root}
            |  git: clone
            |
            """.trimMargin() + hooks
    }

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
        lines += "# The agents, the checks and the hooks run in the macOS Seatbelt sandbox. If it blocks a run, see Loop's"
        lines += "# docs/sandbox-and-auth.md. Never write kind: none while Loop merges by itself: without a sandbox, an agent has"
        lines += "# all of your access."
        lines += "sandbox:"
        lines += "  kind: seatbelt"
        val setup = choices.check.sandbox
        lines += setup.comment.map { "  # ${yamlComment(it)}" }
        val identity = if (setup.gitIdentity) gitIdentity() else emptyList()
        lines += block("env", setup.env.flatMap { commented(it.comment, "${it.name}: ${yamlValue(it.value)}") } + identity)
        lines += block("writable", setup.writable.map { "- $it" })
        lines += block("read_only", setup.readOnly.map { "- $it" })
        val cli = cliFolders()
        val readHome = (cli + setup.readHome).distinct()
        if (readHome.isNotEmpty()) {
            val what = (listOf("the agent CLI").filter { cli.isNotEmpty() } + setup.readHomeNames).joinedWith("and")
            lines += "  # Folders of your home the sandboxed processes may read: $what."
            lines += block("read_home", readHome.map { "- $it" })
        }
        lines += "  # The hosts the sandboxed processes reach, beside the model API of the runner. Add the registries your build uses."
        lines += setup.closedHosts.map { "  # $it" }
        if (setup.hosts.isNotEmpty()) {
            lines += "  network:"
            lines += "    allow:"
            // YAML reads a plain * as an alias.
            val hosts = setup.hosts.flatMap { commented(it.comment, if (it.name.startsWith("*")) "- \"${it.name}\"" else "- ${it.name}") }
            lines += hosts.map { "      $it" }
        } else if (setup.closedHosts.isEmpty()) {
            lines += "  # For example: network: { allow: [registry.example.com:443] }"
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    /**
     * The name and the email of the agent's commits, for a `GIT_CONFIG_GLOBAL` that has none. With no identity found,
     * the four variables are comments with a placeholder, and a next step asks for them.
     */
    private fun gitIdentity(): List<String> {
        val identity = found.gitIdentity
        val name = identity?.name ?: "Your Name"
        val email = identity?.email ?: "you@example.com"
        val variables =
            listOf(
                "GIT_AUTHOR_NAME" to name,
                "GIT_AUTHOR_EMAIL" to email,
                "GIT_COMMITTER_NAME" to name,
                "GIT_COMMITTER_EMAIL" to email,
            ).map { (key, value) -> "$key: ${yamlQuoted(value)}" }
        return if (identity != null) {
            listOf("# That git config has no name and no email, so the commits of the agent take yours from here.") + variables
        } else {
            listOf("# That git config has no name and no email, and Loop found none in your git config. The commits of the") +
                "# agent need both: set them here, then remove the # of each line." +
                variables.map { "# $it" }
        }
    }

    /** The key [name] of `sandbox:` with its [entries], or nothing when there are none. */
    private fun block(
        name: String,
        entries: List<String>,
    ): List<String> = if (entries.isEmpty()) emptyList() else listOf("  $name:") + entries.map { "    $it" }

    /** [line] under its [comment], when it has one. */
    private fun commented(
        comment: String?,
        line: String,
    ): List<String> = listOfNotNull(comment?.let { "# ${yamlComment(it)}" }, line)

    /**
     * The folders of the chosen agent CLI under the home folder, as `~/...` in YAML. Of a native Claude Code, not the
     * folder of its real file: the name of that folder has the version, so an update would leave a dead entry, and the
     * runner and the risk reviewer open the file itself at each launch. A Claude Code that is a script keeps it, for the
     * files beside the script, and so do Codex and agy, whose real file is not opened by every process that runs them.
     */
    private fun cliFolders(): List<String> {
        val cli = found.cli[choices.runner] ?: return emptyList()
        val native = choices.runner == StarterRunner.CLAUDE_CODE && isMachO(cli)
        val folders = if (native) listOfNotNull(cli.parent?.let(host::underHome)) else host.toolFolders(cli)
        return folders.map(::yamlValue)
    }

    private fun agent(): String =
        """
        |agent:
        |  # One agent at a time to start with, ten turns per attempt.
        |  max_concurrent_agents: 1
        |  max_turns: 10
        |
        """.trimMargin()

    /** The budgets, off: a limit that the user did not choose would park their issues. In dollars only for a runner with a cost. */
    private fun budgets(): String =
        """
        |# Limits on what the agents spend. At 80 percent Loop warns. Past the limit, it parks the issue. To set a limit,
        |# remove the # before budgets: and before the limit. A dollar limit holds only with the claude-code runner, the only
        |# one that reports its cost.
        |#budgets:
        |#  per_issue_tokens: 20000000
        |#  per_day_tokens: 100000000
        |
        """.trimMargin() + if (choices.runner == StarterRunner.CLAUDE_CODE) "#  per_day_usd: 20\n" else ""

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
                StarterRunner.AGY -> "  acp:\n    command: agy acp\n    preset: agy\n    model: ${StarterRunner.AGY.reviewer}\n"
            }
        return missing + "runner:\n  kind: ${runner.kind}\nrunners:\n" + section
    }

    private fun kinds(): String =
        "# Loop mode: when the agent hands off, Loop runs the checks in its workspace, and delivers only a verified result.\n" +
            "kinds:\n" +
            "  code:\n" +
            (if (mac) guardedChecks() else checks()) +
            "    delivery:\n" +
            (if (mac) macDelivery() else delivery())

    private fun macDelivery(): String {
        val block =
            DeliveryBlock(
                tracker = choices.tracker,
                runner = choices.runner,
                check = choices.check,
                workflows = found.workflows,
                repo = found.gitHubRepo,
                base = found.baseBranch,
                remote = found.remote,
                token = token.takeIf { app == null },
                tokenHelp = tokenHelp,
            )
        return if (choices.delivery == StarterDelivery.AUTO_MERGE) block.auto() else block.human()
    }

    /** The delivery for Linux, where init offers no auto merge. */
    private fun delivery(): String {
        val pullRequest =
            if (choices.delivery == StarterDelivery.PULL_REQUEST) {
                val credential =
                    if (app == null) {
                        " The token also needs\n      # Contents read and write, Pull requests read and write, and Actions read.\n"
                    } else {
                        "\n"
                    }
                "      # After your approval, Loop pushes the verified commit and opens a pull request." + credential +
                    "      pull_request:\n" +
                    "        repo: ${found.gitHubRepo}\n" +
                    (if (app == null) "        token: $token\n" else "") +
                    found.baseBranch
                        ?.let { "        # The branch the pull request targets.\n        base: ${yamlWord(it)}\n" }
                        .orEmpty() +
                    // Without it, Loop looks for origin and does not start.
                    found.remote
                        ?.takeIf { it != "origin" }
                        ?.let { "        # The git remote of this repository on GitHub.\n        remote: ${yamlWord(it)}\n" }
                        .orEmpty()
            } else {
                ""
            }
        return "      # human: a verified result waits for loop approve <issue>. loop init never turns on auto merge.\n" +
            "      policy: human\n" +
            pullRequest
    }

    /** The check alone, for Linux, with the example of the guards as a comment for a tool no type knows. */
    private fun checks(): String =
        "    verify:\n" +
            "      checks:\n" +
            check() +
            choices.check.guards.joinToString("") { "      $it\n" }

    /** The readiness section, then the check between the guards and the commands of the issue. */
    private fun guardedChecks(): String =
        "    # An issue without this section gets a comment and waits.\n" +
            "    ready: { require_sections: [Acceptance criteria] }\n" +
            "    verify:\n" +
            "      checks:\n" +
            "        - { type: diff_policy }\n" +
            check() +
            "        # The command of each acceptance criterion, such as: - [ ] `test -f hello.txt` passes\n" +
            "        - { type: acceptance_commands }\n" +
            "      guards:\n" +
            (guardsBase() + PROTECT + testGuards()).joinToString("") { "        $it\n" }

    private fun guardsBase(): List<String> =
        found.guardsBase?.let { listOf("base: ${yamlWord(it)}") }
            ?: listOf(
                "# Loop could not tell your main branch. Before the first run, remove the # of the next line and name the branch.",
                "# Without a name Loop takes main, and every issue stops when this repository has no main.",
                "#base: main",
            )

    /**
     * `deny` and `languages` for the tests that init found. With none they are a comment: the deny guards pass when they
     * read no test, so an active `deny` would look like a proof that no test was lost.
     */
    private fun testGuards(): List<String> {
        val languages = found.tests.languages
        if (languages.isEmpty()) {
            val example = choices.check.guards.ifEmpty { return noTestFound() }
            return listOfNotNull("# Auto merge is held until the test guards are on: each result waits for you.".takeIf { held }) + example
        }
        return listOfNotNull(
            "# A result that deletes, skips or weakens a test is refused. loop doctor shows the tests that Loop finds.",
            CustomTool.DENY,
            "languages: [${languages.joinToString(", ") { it.name }}]",
            "# For tests in a language that Loop does not know, see ${CustomTool.DOCS}".takeIf { choices.check.custom },
        )
    }

    private fun noTestFound(): List<String> {
        val off = if (held) "Auto merge is held" else "The test guards are off"
        return listOf(
            "# $off: Loop found no test that it can read. When the project has tests, remove the # of the",
            "# next two lines, name the language, and run loop doctor. Names and patterns: docs/custom-language.md",
            "#${CustomTool.DENY}",
            "#languages: [${found.tests.likely ?: "python"}]",
        )
    }

    /** The check under its comment lines. Renders `ios_ui_test` when present, else a `command` check or failing placeholder. */
    private fun check(): String {
        val check = choices.check
        val ios = check.iosUiTest
        if (ios != null) {
            val lines = mutableListOf<String>()
            lines += check.comment.map { "        # ${yamlComment(it)}" }
            lines += "        - type: ios_ui_test"
            val containerKey = if (ios.isWorkspace) "workspace" else "project"
            lines += "          $containerKey: ${yamlWord(ios.containerPath)}"
            lines += "          scheme: ${yamlWord(ios.scheme)}"
            lines += "          sandbox_mode: ${ios.sandboxMode.wire}"
            if (ios.onlyTesting.isNotEmpty()) {
                lines += "          only_testing:"
                ios.onlyTesting.forEach { target -> lines += "            - ${yamlWord(target)}" }
            }
            return lines.joinToString("\n", postfix = "\n")
        }
        val comment =
            if (check.command == null) {
                check.comment + "Until then this check fails, so a first run never passes by accident."
            } else {
                check.comment
            }
        return comment.joinToString("") { "        # ${yamlComment(it)}\n" } +
            "        - { type: command, run: \"${yamlEscaped(check.command ?: PLACEHOLDER_CHECK)}\" }\n"
    }

    private fun prompt(): String {
        val check =
            choices.check.command?.let {
                "Run `${literal(
                    it,
                )}` before you hand off: Loop runs it too, and delivers only a result that passes it."
            }
        val guarded =
            "Do not change WORKFLOW.md or a file under .github/workflows/ or .github/actions/: Loop stops the issue when you do. " +
                "Do not delete, skip or weaken a test."
        return (
            listOfNotNull(
                "You are working on issue {{ issue.identifier }}: {{ issue.title }}.",
                "{{ issue.description }}",
                "Do the work in the current directory, a clone of the repository on a branch of its own, and commit it there. " +
                    "Never push, never switch branches and never rewrite history.",
                guarded.takeIf { mac },
                check,
            ) + choices.check.promptNotes +
                listOf(
                    "When the work is committed, move the issue to review with Loop's move tool " +
                        "(`mcp__loop__move`, or `loop tool move review`). " +
                        "If you need a human to answer a question, comment it with Loop's comment tool, then move the issue to needs_info.",
                    "{% if loop.verify_findings %}{% if loop.retry_kind == \"sent_back\" %}" +
                        "A human read your last result and sent it back for the reason below. " +
                        "Address every point of it, and keep the work it does not mention." +
                        "{% else %}Your last result was not accepted. Fix what is named below, without changing or skipping a check." +
                        "{% endif %}\n\n{{ loop.verify_findings }}{% endif %}",
                    "{% if loop.answer %}A human answered your earlier question:\n\n{{ loop.answer }}{% endif %}",
                )
        ).joinToString("\n\n", postfix = "\n")
    }

    /** [command] in the template of the prompt, which would read a `{{` or a `{%` of it. */
    private fun literal(command: String): String {
        if ("{{" !in command && "{%" !in command) return command
        // An endraw of the command would end the raw block early, so a new block starts inside each {% of it.
        val text = if ("endraw" in command) command.replace("{%", "{{% endraw %}{% raw %}%") else command
        return "{% raw %}$text{% endraw %}"
    }

    private companion object {
        val PLAIN_REFERENCE = Regex("""\$[A-Za-z_][A-Za-z0-9_]*|keychain:[A-Za-z0-9_.-]+""")
        val PLAIN_ROOT = Regex("""\.\./[A-Za-z0-9_./~+-]*""")
        val PROTECT =
            listOf(
                "# A change to one of these stops the issue.",
                "protect: [WORKFLOW.md, .github/workflows/, .github/actions/]",
            )
    }
}
