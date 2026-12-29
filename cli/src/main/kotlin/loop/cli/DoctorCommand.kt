package loop.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import kotlinx.coroutines.runBlocking
import loop.api.AgentEnvPolicy
import loop.api.HostGit
import loop.api.Issue
import loop.api.IssueTextTrust
import loop.api.RunnerDoctorCheck
import loop.api.RunnerSandbox
import loop.api.SecretRedactor
import loop.cli.starter.ActionsWorkflows
import loop.core.secrets.KeychainError
import loop.core.secrets.KeychainReference
import loop.core.template.TemplateEngine
import loop.core.trackers.TrackerEntry
import loop.core.verify.DenyGuards
import loop.core.verify.Holdouts
import loop.core.verify.TestCount
import loop.core.verify.TestCounts
import loop.core.verify.WorkspaceGit
import loop.core.workflow.ChannelConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.ConfigValue
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.GuardsConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.NamedTestLanguages
import loop.core.workflow.TestLanguage
import loop.core.workflow.WorkflowFile
import loop.core.workflow.WorkspaceGitMode
import loop.core.workspace.CloneGitVersion
import loop.core.workspace.WorkspaceClones
import loop.tracker.github.BranchRules
import loop.tracker.github.GitHubTracker
import loop.tracker.github.GitHubTrackerSettings
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.io.path.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What `loop doctor` reads from the machine (r1-06), a seam so tests do not depend on the machine running them: the Java
 * Loop runs on, its version, [javaFeature] and home, the install folder that holds `runtime/` when Loop runs from an
 * install, the tools found on the `PATH` with their version, and the free disk under a folder.
 */
class DoctorMachine(
    /** The Java version as `java.version` gives it, such as `25.0.1`. */
    val javaVersion: String,
    /** The feature release of [javaVersion], 25 for `25.0.1`. */
    val javaFeature: Int,
    val javaHome: Path,
    /** The install folder, which holds `bin/loop` and `runtime/`, or null outside an install, as in tests. */
    val installHome: Path?,
    /** The executable [name] on the `PATH`, or null. */
    val tool: (name: String) -> Path?,
    /** The first line `<tool> --version` prints, or null when it prints none. */
    val toolVersion: (tool: Path) -> String?,
    /** The bytes free under a folder, or null when they cannot be read. */
    val freeBytes: (folder: Path) -> Long?,
) {
    companion object {
        /** This JVM and the `PATH` of [host]. */
        fun of(host: Host): DoctorMachine =
            DoctorMachine(
                javaVersion = System.getProperty("java.version").orEmpty(),
                javaFeature = Runtime.version().feature(),
                javaHome = Path(System.getProperty("java.home")),
                installHome = BuildInfo.installHome(),
                tool = { name -> onPath(name, host.path) },
                toolVersion = { tool -> versionOf(tool, host.rawEnv) },
                freeBytes = ::freeBytesUnder,
            )

        private const val VERSION_SECONDS = 10L

        private fun onPath(
            name: String,
            path: String?,
        ): Path? =
            path
                .orEmpty()
                .split(':')
                .filter { it.isNotBlank() }
                .map { Path(it, name) }
                .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }

        /**
         * The first line `[tool] --version` prints, or null when it prints none within [timeoutSeconds]. The output is
         * read on a thread of its own, so a tool that hangs, or leaves a child holding its output open, is cut at the
         * limit (Loop-426): the tool and its children are then stopped.
         */
        internal fun versionOf(
            tool: Path,
            env: Map<String, String>,
            timeoutSeconds: Long = VERSION_SECONDS,
        ): String? {
            val process =
                try {
                    // Git by its real binary where the tool is the launcher of macOS, as every host side git of Loop.
                    ProcessBuilder(HostGit.binary(tool).toString(), "--version")
                        .redirectErrorStream(true)
                        .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                        .apply {
                            environment().clear()
                            environment().putAll(env.filterKeys { it in VERSION_ENV })
                        }.start()
                } catch (e: IOException) {
                    return null
                }
            val firstLine = CompletableFuture<String?>()
            thread(isDaemon = true, name = "loop-doctor-version") {
                firstLine.complete(
                    runCatching {
                        process.inputStream.bufferedReader().useLines { lines ->
                            lines.map { it.trim() }.firstOrNull { it.isNotEmpty() }
                        }
                    }.getOrNull(),
                )
            }
            return try {
                firstLine.get(timeoutSeconds, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                null
            } finally {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
            }
        }

        /** The few names a `--version` needs, never a token of the host env. */
        private val VERSION_ENV = setOf("PATH", "HOME", "LANG", "TMPDIR")

        /** The free bytes of the file store of [folder], or of its nearest folder that exists, since a workspace root may not yet. */
        private fun freeBytesUnder(folder: Path): Long? {
            var existing: Path? = folder.toAbsolutePath()
            while (existing != null && !Files.exists(existing)) existing = existing.parent
            return existing?.let { runCatching { Files.getFileStore(it).usableSpace }.getOrNull() }
        }
    }
}

/**
 * Loop-545: what a `loop doctor` run tells `loop init` of the sign in of the workflow's runner, so init says to sign the
 * agent in only when the doctor did not find it signed in.
 */
internal interface RunnerSignInReport {
    /** True only when the doctor found the runner signed in; false when it found no login or could not check it. */
    val runnerSignedIn: Boolean
}

/**
 * `loop doctor [path-to-WORKFLOW.md]` (r1-06): read only checks of what `loop run` needs, one line each, `ok`, `warn`
 * or `fail`, the check's name and what it found, with the command or step that fixes each line that is not `ok`. It
 * changes nothing, short of the agent keychain a runner's sign in line unlocks under a sandbox, as `loop run` does; it
 * starts no model turn, writes nothing to a tracker and never prints a secret value. Exits 1 when a check fails, 0
 * otherwise, warnings included. Without an argument it reads `./WORKFLOW.md` when present; with no workflow only the
 * machine wide checks run. The workflow passes the startup checks of `loop run` through [StartupChecks], the code
 * `loop run` calls.
 */
class DoctorCommand(
    private val host: Host,
    private val machine: () -> DoctorMachine = { DoctorMachine.of(host) },
    /** The sandbox the runner of a workflow gets, [runnerSandboxFor] it; tests give one that starts no process. */
    private val runnerSandbox: (WorkflowFile) -> Result<RunnerSandbox?> = { runnerSandboxFor(it, host) },
    /** The rules of the base branch on GitHub, [baseBranchRules]; tests give one that sends no request. */
    private val branchRules: (WorkflowFile, String, (Map<String, String>) -> Unit) -> BranchRules = { workflow, base, learn ->
        baseBranchRules(workflow, base, host, learn)
    },
    /** Whether the terminal can show the symbols; tests say so, since theirs is not the one of the process. */
    private val symbols: () -> Boolean = TerminalText::canShowSymbols,
) : GuardedCommand("doctor", host),
    RunnerSignInReport,
    PartsReport {
    /**
     * Loop-545: true once a run found the sign in line of the workflow's runner `ok`, the login in the agent home of its
     * sandbox when it has one. False before a run, and when the line is missing, fails, warns or cannot be checked.
     */
    override var runnerSignedIn: Boolean = false
        private set

    override var partsHeld: Boolean = false

    private var parts: () -> Unit = {}

    override fun printParts() = parts()

    /** The tests that [guardLines] counted for the `code` kind, null when it could not. */
    private var codeCounts: List<TestCount>? = null

    private val workflowPath by argument(
        name = "path-to-WORKFLOW.md",
        help = "The workflow file, default ./WORKFLOW.md when present",
    ).optional()

    override fun help(context: Context): String =
        "Check Loop, its Java, the tools, the secrets, the workflow and the machine, with the fix for each problem"

    override fun body(scope: RedactorScope) {
        val started = TimeSource.Monotonic.markNow()
        // Lines name secrets, never their values; the redactor is a second guard over the values read.
        val values = SecretRedactor()
        val hide = { text: String -> redact(values.redact(text)) }
        val symbols = symbols()
        LiveLine(terminal, LiveLine.movesOn(terminal, host.rawEnv), symbols).use { live ->
            check(scope, Report(TerminalText(terminal, hide, symbols, { live }) { echo(it) }, live, values, hide), started)
        }
    }

    /**
     * Where the lines of a run go. At a terminal each line prints as soon as its check ends, and in a pipe all of them at the
     * end, as before Loop-645. A line can only hold a secret that Loop has read, so before each print the redactor learns
     * what the Keychain gave until then; it knows the variables of the workflow from the start.
     */
    private inner class Report(
        val text: TerminalText,
        private val live: LiveLine,
        val values: SecretRedactor,
        val hide: (String) -> String,
    ) {
        val lines = mutableListOf<DoctorLine>()

        fun step(step: DoctorStep) = live.show(step)

        /** The work is over, so the rest prints with no live line. */
        fun worked() = live.close()

        fun add(vararg found: DoctorLine) = add(found.toList())

        fun add(found: List<DoctorLine>) {
            lines += found
            if (!text.laidOut) return
            learnKeychain()
            text.states(found.map { it.styled() })
        }

        fun learnKeychain() = values.learn(keychainSecrets(host.keychain))

        fun count(status: Status): Int = lines.count { it.status == status }
    }

    private fun check(
        scope: RedactorScope,
        report: Report,
        started: TimeMark,
    ) {
        val text = report.text
        val machine = machine()
        val path =
            workflowPath?.let {
                host.workingDir
                    .resolve(it)
                    .toAbsolutePath()
                    .normalize()
            }
                ?: host.workingDir.resolve(DEFAULT_WORKFLOW).takeIf { Files.exists(it) }
        val noWorkflow = "No $DEFAULT_WORKFLOW in ${host.workingDir}, so only the machine wide checks run."
        if (path == null && !text.laidOut) echo(noWorkflow)
        report.step(DoctorStep.READ)
        // A load that reads no secret, for the references and the settings the other checks need.
        val draft = path?.let { host.workflowLoader(deferSecrets = true).load(it).getOrNull() }
        val references = path?.let { secretReferences(it, draft) }.orEmpty()
        report.values.learn(
            references
                .filterIsInstance<SecretReference.Env>()
                .mapNotNull { ref -> host.rawEnv[ref.name]?.takeIf { it.isNotBlank() }?.let { ref.name to it } }
                .toMap()
                .filterValues { it.length >= SecretRedactor.MIN_SECRET_LENGTH },
        )
        if (text.laidOut) {
            // `loop init` says itself that it runs the doctor.
            if (partsHeld) {
                text.space()
            } else {
                text.header(
                    "loop doctor",
                    draft?.let { pullRequestBase(it)?.first } ?: host.workingDir.fileName?.toString(),
                )
            }
            if (path == null) text.paragraph(noWorkflow)
        }
        report.step(DoctorStep.MACHINE)
        report.add(loopLine(), javaLine(machine))
        val git = gitLine(machine, clone = draft?.workspaceGit == WorkspaceGitMode.Clone)
        report.add(git)
        if (draft != null && draft.trackers.all.any { it.kind == GITHUB }) report.add(toolLine(machine, "gh", required = false))
        report.step(DoctorStep.SECRETS)
        // r1-06, Loop-426: the short secrets loop run warns about through shortSecretNames, a variable by its name.
        val short = draft?.let { shortSecretNames(it, host.rawEnv) }.orEmpty().toSet()
        val referenced = references.filterIsInstance<SecretReference.Env>().map { it.name }.toSet()
        val secrets =
            references.map { secretLine(it, short) } +
                (short - referenced).filter { KeychainReference.serviceOf(it) == null }.map { shortEnvLine(SecretReference.Env(it)) }
        report.add(secrets)
        var agentTools: FutureTask<DoctorLine?>? = null
        if (path != null) {
            report.step(DoctorStep.WORKFLOW)
            val (line, workflow) =
                workflowLine(
                    path,
                    scope,
                    gitFailed = git.status == Status.FAIL,
                    gitMissing = machine.tool("git") == null,
                    secretsFailed = secrets.any { it.status == Status.FAIL },
                )
            report.add(line)
            // The longest check of this machine runs beside the requests to the trackers. It reads no login and no secret, and it
            // ends before the checks of the runner start, which can write in the agent home.
            agentTools =
                draft
                    ?.takeIf(::hasSandbox)
                    ?.let { FutureTask { agentToolsLine(it) } }
                    ?.also { thread(isDaemon = true, name = "loop-doctor-agent", block = it::run) }
            if (workflow != null) {
                report.step(if (workflow.trackers.all.any { it.kind == GITHUB }) DoctorStep.GITHUB else DoctorStep.TRACKERS)
                val trackers =
                    try {
                        trackerLines(workflow)
                    } catch (e: Throwable) {
                        // It ends first, so its folder and its process do not stay behind.
                        runCatching { agentTools?.get() }
                        throw e
                    }
                report.add(trackers)
            }
        }
        val agentLine =
            try {
                agentTools?.let {
                    report.step(DoctorStep.AGENT_TOOLS)
                    it.get()
                }
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        if (draft != null) {
            report.step(DoctorStep.RUNNER)
            val runner = runnerLines(draft)
            report.add(runner)
            val signIn = "runner ${draft.runner.kind} sign in"
            runnerSignedIn = runner.any { it.name == signIn && it.status == Status.OK }
        }
        agentLine?.let { report.add(it) }
        if (draft != null) report.add(readerLines(draft))
        draft?.let { androidSdkLine(it) }?.let { report.add(it) }
        report.step(DoctorStep.TESTS)
        val unread = draft?.let { unreadTests(it, host.rawEnv) }.orEmpty()
        if (draft != null) report.add(guardsBaseLines(draft) + guardLines(draft))
        report.add(unread.map { DoctorLine(Status.WARN, GUARDS, it.found, it.fix) })
        report.add(diskLine(machine, draft?.workspaceRoot ?: path?.parent ?: host.loopHome))
        if (host.osName.startsWith("Mac")) report.add(caffeinateLine(machine))
        report.learnKeychain()
        val failed = report.count(Status.FAIL)
        val warned = report.count(Status.WARN)
        val result = { text.result(failed, warned, report.count(Status.OK), started.elapsedNow()) }
        if (path != null) {
            report.step(DoctorStep.PARTS)
            // Read here, so that the redactor knows each secret of the read before the first line prints.
            val found =
                try {
                    val missed = unread.any { KindsConfig.CODE in it.kinds }
                    draft?.let { WorkflowParts(it, partsFacts(it, missed, report.values::learn)).lines() }
                        ?: listOf(WorkflowParts.NOT_LOADED)
                } catch (e: Exception) {
                    // The checks still print. By its class alone, since a message could hold a value.
                    listOf(WorkflowParts.notRead(e))
                }
            parts = { printParts(found, text, report.hide) }
        }
        report.worked()
        // The parts of `loop init` come after its next steps, so the result stays with the checks.
        if (text.laidOut && partsHeld) result()
        if (!text.laidOut) {
            report.lines.forEach { echo(report.hide(it.render())) }
            echo(summary(failed, warned))
        }
        // They say what the workflow does, not whether a check passed, so they change neither the summary nor the exit code.
        if (!partsHeld) {
            printParts()
            if (text.laidOut) result()
        }
        if (failed > 0) throw ProgramResult(EXIT_STARTUP)
    }

    private fun printParts(
        lines: List<PartLine>,
        text: TerminalText,
        hide: (String) -> String,
    ) {
        if (text.laidOut) {
            text.paragraph(WorkflowParts.TITLE.removeSuffix(":"), Look.STRONG)
            text.states(lines.map { it.styled() })
        } else {
            echo(WorkflowParts.TITLE)
            lines.forEach { echo(it.render(hide)) }
        }
    }

    /** What the lines of the parts of [workflow] need from the project, the machine and GitHub, read only. */
    private fun partsFacts(
        workflow: WorkflowFile,
        unread: Boolean,
        learn: (Map<String, String>) -> Unit,
    ): PartsFacts {
        val folder = workflow.path.parent
        val git = WorkspaceGit(host.rawEnv, timeout = GUARDS_GIT_TIMEOUT)
        val read = { args: Array<String> ->
            try {
                git
                    .run(folder, *args)
                    .takeIf { it.code == 0 }
                    ?.stdout
                    ?.trim()
            } catch (e: IOException) {
                null
            }
        }
        val base = pullRequestBase(workflow)?.second
        val top = read(arrayOf("rev-parse", "--show-toplevel"))
        val current = read(arrayOf("symbolic-ref", "--quiet", "--short", "HEAD"))
        return PartsFacts(
            mac = host.osName.startsWith("Mac"),
            counts = codeCounts,
            unread = unread,
            sandboxRefusal = sandboxPreflight(host, Holdouts.dir(host.loopHome)).refusal(workflow),
            remotes = read(arrayOf("remote", "-v"))?.let(::remotesOf),
            reviewer = reviewerProblem(workflow),
            // The folder has the workflow files of the branch checked out, and a pull request runs those of its base.
            workflows = if (top != null && base != null && current == base) ActionsWorkflows.of(Path(top), base) else null,
            rules = base?.let { branchRules(workflow, it, learn) },
        )
    }

    /** The URL of each remote in the output of `git remote -v`, by its name. */
    private fun remotesOf(listed: String): Map<String, String> =
        listed
            .lines()
            .filter { '\t' in it }
            .associate { it.substringBefore('\t') to it.substringAfter('\t').substringBeforeLast(" (") }

    /** Why the merge risk reviewer of [workflow] cannot run, its login in the sandbox included; null when it can or none is set. */
    private fun reviewerProblem(workflow: WorkflowFile): ReviewerProblem? {
        val delivery =
            workflow.config.kinds
                ?.code
                ?.delivery ?: return null
        if (delivery.policy != DeliveryPolicy.Auto || delivery.pullRequest?.merge == null || delivery.risk.reviewer == null) return null
        riskReviewerProblem(workflow, host.rawEnv)?.let { return it }
        val sandbox =
            runnerSandbox(workflow).getOrElse {
                return ReviewerProblem(
                    "Loop cannot build the sandbox, so it cannot check the sign in",
                    "fix the runner line first",
                    known = false,
                )
            }
        return reviewerLoginRefusal(riskReviewerRuntime(workflow), workflow, sandbox, host.rawEnv)
            ?.let { refusal ->
                // The refusal ends with the command to run, which is the fix here.
                val at = refusal.lastIndexOf("run `")
                if (at <= 0) return ReviewerProblem(refusal, "sign the reviewer's CLI in as the message says")
                ReviewerProblem(refusal.take(at).trimEnd(' ', ':', ';', ','), refusal.drop(at))
            }
    }

    private fun loopLine(): DoctorLine = DoctorLine(Status.OK, "loop", "version ${host.loopVersion}")

    /**
     * Loop-552: the `ANDROID_HOME` of `sandbox.env`, which `loop init` writes for an Android project, ok when it names a
     * folder and a warning with the fix when it does not, since every sandboxed Android build then fails. No line when
     * the sandbox is off, where `sandbox.env` is not used, or sets no `ANDROID_HOME`.
     */
    private fun androidSdkLine(workflow: WorkflowFile): DoctorLine? {
        val sandbox = workflow.config.sandbox?.takeIf { !it.none } ?: return null
        val sdk = sandbox.env[ANDROID_HOME] ?: return null
        val found = "$ANDROID_HOME of sandbox.env is $sdk"
        if (Files.isDirectory(Path(sdk))) return DoctorLine(Status.OK, ANDROID_SDK, found)
        return DoctorLine(
            Status.WARN,
            ANDROID_SDK,
            "$found, which does not exist, so the sandboxed Android builds find no SDK",
            "set $ANDROID_HOME in sandbox.env of ${workflow.path} to the SDK folder Android Studio shows under Settings, " +
                "Languages & Frameworks, Android SDK, and add that folder to sandbox.read_home, or install the SDK there",
        )
    }

    /**
     * A warning per `guards.base` of [workflow] that is not a commit of the project repository, which every check that
     * reads the diff then refuses, after the agent worked. None for what the engine resolves elsewhere: a pull request
     * delivery takes its fetched base, and a workspace of hooks its own refs. None for a repository with no commit, where
     * no branch exists yet.
     */
    private fun guardsBaseLines(workflow: WorkflowFile): List<DoctorLine> {
        if (workflow.workspaceGit != WorkspaceGitMode.Clone) return emptyList()
        val kinds =
            workflow.config.kinds
                ?.named
                .orEmpty()
                .filterValues { kind -> kind.delivery.pullRequest == null && kind.checks.any { it is CheckConfig.DiffPolicy } }
        val folder = workflow.path.parent
        val git = WorkspaceGit(host.rawEnv, timeout = GUARDS_GIT_TIMEOUT)
        // The resolution of the engine, in the same repository.
        val project = WorkspaceClones(folder, git)
        return try {
            if (kinds.isEmpty() || project.projectCommit("HEAD") == null) return emptyList()
            kinds.entries
                .groupBy({ it.value.guards?.base ?: GuardsConfig.DEFAULT_BASE }, { "kinds.${it.key}.verify.guards.base" })
                .filterKeys { project.projectCommit(it) == null }
                .map { (base, keys) ->
                    val current = git.run(folder, "symbolic-ref", "--quiet", "--short", "HEAD").stdout.trim()
                    val other =
                        listOf("main", "master", "origin/main", "origin/master", current)
                            .firstOrNull { it.isNotEmpty() && project.projectCommit(it) != null }
                    DoctorLine(
                        Status.WARN,
                        GUARDS,
                        "the base $base is not a commit of $folder, so diff_policy cannot run and every issue parks after the agent worked",
                        "set ${keys.joinToString(" and ")} to a branch of this repository" + other?.let { ", such as $it" }.orEmpty(),
                    )
                }
        } catch (e: IOException) {
            // The git line or the workflow line tells why git does not run.
            emptyList()
        }
    }

    /**
     * One line per language that the deny guards of [workflow] read, with the tests and the files its patterns find in
     * the files git tracks ([TestCounts]). A line of two kinds is shown once. These lines are `ok` or `warn`, never
     * `fail`, whatever the count throws, so they never change the exit code. None without `guards.deny`.
     */
    private fun guardLines(workflow: WorkflowFile): List<DoctorLine> {
        val guards =
            workflow.config.kinds
                ?.named
                .orEmpty()
                .mapNotNull { (kind, config) -> config.guards?.takeIf { it.deny.isNotEmpty() }?.let { "kinds.$kind" to it } }
        if (guards.isEmpty()) return emptyList()
        val folder = workflow.path.parent
        val tracked =
            try {
                TestCounts.tracked(folder, WorkspaceGit(host.rawEnv, timeout = GUARDS_GIT_TIMEOUT))
            } catch (e: Exception) {
                return listOf(
                    DoctorLine(
                        Status.WARN,
                        GUARDS,
                        "the tests are not counted, git cannot list the files of $folder: ${e.sentence()}",
                        "keep ${workflow.path.fileName} in the git repository the agents work on, or check the test patterns by hand",
                    ),
                )
            }
        val counts =
            try {
                val start = System.nanoTime()
                guards.map { it.second.languages }.distinct().associateWith { TestCounts.count(it, tracked, startNanos = start) }
            } catch (e: Exception) {
                return listOf(
                    DoctorLine(Status.WARN, GUARDS, "the tests are not counted: ${e.sentence()}", "check the test patterns by hand"),
                )
            }
        codeCounts =
            workflow.config.kinds
                ?.code
                ?.guards
                ?.let { counts[it.languages] }
        val found =
            guards.flatMap { (kind, config) ->
                counts.getValue(config.languages).map { count ->
                    count to GuardPlace(kind, config.namedLanguages.indexOf(count.language.name).takeIf { it >= 0 })
                }
            }
        val shown = found.groupBy({ it.first }, { it.second }).map { (count, places) -> GuardCount(count, places) }.filter { it.shown }
        val names = shown.groupingBy { it.name }.eachCount()
        return shown.map { it.line(alone = names[it.name] == 1) }
    }

    private fun javaLine(machine: DoctorMachine): DoctorLine {
        val source = javaSource(machine.javaHome, machine.installHome, host.env("JAVA_HOME"), host.env("LOOP_JAVA_HOME"))
        val found = "Java ${machine.javaVersion} at ${machine.javaHome}, from $source"
        return if (machine.javaFeature < MIN_JAVA) {
            DoctorLine(
                Status.FAIL,
                "java",
                "$found, under $MIN_JAVA, the minimum",
                "install Java $MIN_JAVA or later and point JAVA_HOME at it, or install a release archive with its own runtime",
            )
        } else {
            DoctorLine(Status.OK, "java", found)
        }
    }

    private fun toolLine(
        machine: DoctorMachine,
        name: String,
        required: Boolean,
    ): DoctorLine {
        val tool =
            machine.tool(name)
                ?: return DoctorLine(
                    if (required) Status.FAIL else Status.WARN,
                    name,
                    "not found on the PATH",
                    "install $name and put it on the PATH of the shell that starts loop run",
                )
        val version = machine.toolVersion(tool) ?: "no version"
        return DoctorLine(Status.OK, name, "$version at $tool")
    }

    /**
     * Loop-446: [toolLine] for git, which must be [CloneGitVersion.MINIMUM] or later when the workflow uses clone workspaces
     * ([clone]), read with the parsing of the clone steps and of the startup check of `loop run`. A version the doctor
     * cannot read here (`git --version` slow, or a warning before its version line) only warns: the workflow line runs
     * the startup check of `loop run`, which reads `git version` its own way and decides.
     */
    private fun gitLine(
        machine: DoctorMachine,
        clone: Boolean,
    ): DoctorLine {
        val tool = machine.tool("git")
        if (tool == null || !clone) return toolLine(machine, "git", required = true)
        val version = machine.toolVersion(tool)
        val found = "${version ?: "no version"} at $tool"
        val minimum = CloneGitVersion.MINIMUM
        if (CloneGitVersion.problem(version.orEmpty()) == null) {
            return DoctorLine(Status.OK, "git", "$found, $minimum or later as clone workspaces need")
        }
        if (CloneGitVersion.parse(version.orEmpty()) == null) {
            return DoctorLine(
                Status.WARN,
                "git",
                "$found, a version the doctor cannot read, and clone workspaces need $minimum or later",
                "check that git --version prints git version $minimum or later; the workflow line reads it as loop run does",
            )
        }
        return DoctorLine(Status.FAIL, "git", "$found, under $minimum, the minimum of clone workspaces, which turn lazy fetch off", GIT_FIX)
    }

    /**
     * The secrets [path] references: each `keychain:<service>` and unset or blank `$NAME` the [draft] load deferred, then
     * each `$NAME` of a tracker's `provider`, the pull request token, and each `$NAME` secret of the runner's section
     * and of the `exporters:` sections, set or not (Loop-426), in the order met, once each. When the draft did not load,
     * a best effort read of the tracker `provider` maps and of the pull request token stands in.
     */
    private fun secretReferences(
        path: Path,
        draft: WorkflowFile?,
    ): List<SecretReference> {
        val found = linkedSetOf<SecretReference>()
        draft?.deferredSecrets?.forEach { deferred ->
            found += deferred.keychainService?.let { SecretReference.Keychain(it) } ?: SecretReference.Env(deferred.name)
        }
        val loader = host.workflowLoader(deferSecrets = true)
        val providers = draft?.trackers?.all?.map { it.provider } ?: loader.trackerProviders(path)
        trackerSecretNames(providers).forEach { found += SecretReference.Env(it) }
        if (draft == null) {
            providers
                .flatMap { it.values }
                .mapNotNull { (it as? ConfigValue.Str)?.value?.let(KeychainReference::serviceOf) }
                .forEach { found += SecretReference.Keychain(it) }
            val token = loader.pullRequestToken(path)
            val tokenReference =
                token?.let { written ->
                    KeychainReference.serviceOf(written)?.let { SecretReference.Keychain(it) }
                        ?: envName(written)?.let { SecretReference.Env(it) }
                }
            tokenReference?.let { found += it }
            return found.toList()
        }
        draft.config.kinds
            ?.code
            ?.delivery
            ?.pullRequest
            ?.tokenEnvName
            ?.let { found += SecretReference.Env(it) }
        (runnerSecretNames(draft) + exporterSecretNames(draft)).forEach { found += SecretReference.Env(it) }
        return found.toList()
    }

    /** The variables the secret keys of the runner plugin's profile name as `$NAME` in its section of [workflow]. */
    private fun runnerSecretNames(workflow: WorkflowFile): List<String> {
        val provider = host.runnerPlugins.getOrNull()?.provider(workflow.runner.kind) ?: return emptyList()
        val section = workflow.runner.section(provider.section)
        return provider.profile.secrets
            .sorted()
            .mapNotNull { (section[it] as? String)?.let(::envName) }
    }

    /**
     * The variables each `exporters:` section of [workflow] names as `$NAME` under a secret key of its plugin's profile,
     * then those its plugin sends, such as a header's, which the run's redactor learns.
     */
    private fun exporterSecretNames(workflow: WorkflowFile): List<String> {
        if (workflow.exporters.isEmpty()) return emptyList()
        val plugins = host.exporterPlugins.getOrNull() ?: return emptyList()
        val declared =
            workflow.exporters.flatMap { (key, written) ->
                val profile = plugins.provider(key)?.profile ?: return@flatMap emptyList()
                val section = written as? Map<*, *> ?: return@flatMap emptyList()
                profile.secrets.sorted().mapNotNull { (section[it] as? String)?.let(::envName) }
            }
        return declared + plugins.secretEnvNames(workflow.exporters).sorted()
    }

    /** The variable [value] references when it is exactly `$NAME` once trimmed, null otherwise. */
    private fun envName(value: String): String? = ENV_REF.matchEntire(value.trim())?.groupValues?.get(1)

    private fun secretLine(
        reference: SecretReference,
        short: Set<String>,
    ): DoctorLine =
        when (reference) {
            is SecretReference.Env -> {
                val value = host.rawEnv[reference.name]
                val fix = "export ${reference.name} in the shell that starts loop run"
                when {
                    value == null -> DoctorLine(Status.FAIL, reference.label, "is not set", fix)
                    value.isBlank() -> DoctorLine(Status.FAIL, reference.label, "is blank", fix)
                    reference.name in short -> shortEnvLine(reference)
                    else -> DoctorLine(Status.OK, reference.label, "is set")
                }
            }
            is SecretReference.Keychain -> keychainLine(reference)
        }

    /** The warning `loop run` gives a set variable under [SecretRedactor.MIN_SECRET_LENGTH] characters. */
    private fun shortEnvLine(reference: SecretReference.Env): DoctorLine =
        DoctorLine(
            Status.WARN,
            reference.label,
            "is set, but $SHORT",
            "check the value of ${reference.name}, a real secret is longer",
        )

    /**
     * The line of a `keychain:<service>` reference. A read that failed offers `loop keychain init` only when the file is
     * missing and `loop keychain set` only when the item is absent or empty (Loop-426): any other reason, a file that
     * does not unlock or a `security` that failed, names its own fix or none. A value Loop refuses at load, one that
     * starts with `$`, fails here too, and a short one warns as `loop run` does.
     */
    private fun keychainLine(reference: SecretReference.Keychain): DoctorLine {
        val service = reference.service
        if (!host.osName.startsWith("Mac")) {
            return DoctorLine(
                Status.FAIL,
                reference.label,
                "is read from the Keychain, which only macOS has, and this machine runs ${host.osName}",
                "write the token as a \$NAME reference in place of keychain:$service",
            )
        }
        val file = host.keychain.file
        val set = "run loop keychain set $service"
        val value =
            host.keychain.read(service).getOrElse { error ->
                val fix =
                    when {
                        file.isAbsolute && Files.notExists(file) -> "run loop keychain init, then loop keychain set $service"
                        (error as? KeychainError)?.absent == true -> set
                        else -> null
                    }
                return DoctorLine(Status.FAIL, reference.label, (error as? KeychainError)?.reason ?: error.sentence(), fix)
            }
        val found = "is in Loop's keychain file $file"
        return when {
            value.trimStart().startsWith("$") ->
                DoctorLine(
                    Status.FAIL,
                    reference.label,
                    "starts with \$, which Loop does not read as a variable",
                    "$set with the token itself",
                )
            value.length < SecretRedactor.MIN_SECRET_LENGTH ->
                DoctorLine(Status.WARN, reference.label, "$found, but $SHORT", "check the item, a real secret is longer, then $set")
            else -> DoctorLine(Status.OK, reference.label, found)
        }
    }

    /**
     * The workflow at [path] through the startup checks of `loop run`, the same [StartupChecks], and what they loaded, for
     * [trackerLines], once it passed. A failure points at the line whose fix the startup checks wait for:
     * the git line when it failed and the failure is git's (git [gitMissing], or the refusal of an older git), then the
     * secret lines when [secretsFailed]. A refusal of git with no failed git line names the fix itself.
     */
    private fun workflowLine(
        path: Path,
        scope: RedactorScope,
        gitFailed: Boolean,
        gitMissing: Boolean,
        secretsFailed: Boolean,
    ): Pair<DoctorLine, WorkflowFile?> {
        val shown = runCatching { path.toRealPath() }.getOrDefault(path)
        val startup = StartupChecks(host, TemplateEngine())
        val project =
            try {
                host.openProject(path.toString(), Access.WRITE, scope, startup::load)
            } catch (e: StartupFailure) {
                val refused = CloneGitVersion.REFUSAL in e.sentence
                val fix =
                    when {
                        gitFailed && (gitMissing || refused) -> "fix the git line above first"
                        refused -> GIT_FIX
                        secretsFailed -> "fix the secret lines above first"
                        else -> "edit $shown as the message says"
                    }
                return DoctorLine(Status.FAIL, "workflow", e.sentence, fix) to null
            }
        val workflow = project.workflow
        val exporters = host.exporterPlugins.getOrNull()?.warnings(workflow.exporters, host.rawEnv)
        val warnings = workflow.configWarnings + startup.warnings + exporters.orEmpty()
        val passes = "${workflow.path} passes the startup checks of loop run"
        val line =
            if (warnings.isEmpty()) {
                DoctorLine(Status.OK, "workflow", passes)
            } else {
                DoctorLine(
                    Status.WARN,
                    "workflow",
                    "$passes, with warnings: ${warnings.joinToString("; ")}",
                    "edit $shown as the warnings say",
                )
            }
        return line to workflow
    }

    /** One read only request to each tracker of [workflow], its issues in its active states. */
    private fun trackerLines(workflow: WorkflowFile): List<DoctorLine> {
        val registry =
            try {
                trackerRegistryFor(workflow, host.loopHome, plugins = host.trackerPlugins.getOrThrow())
            } catch (e: Exception) {
                return listOf(DoctorLine(Status.FAIL, "tracker", e.sentence(), "check the tracker settings of ${workflow.path}"))
            }
        return workflow.trackers.all.flatMapIndexed { index, entry ->
            val name = "tracker ${entry.id}"
            val adapter = registry.adapter(entry.id)
            val read =
                try {
                    adapter?.let { runBlocking { it.fetchIssuesByStates(entry.activeStates) } }
                        ?: Result.failure(IllegalStateException("no tracker was built for ${entry.id}"))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            read.fold(
                onSuccess = { issues ->
                    val noun = if (issues.size == 1) "issue" else "issues"
                    val answered = "the ${entry.kind} tracker answered, ${issues.size} $noun in its active states"
                    val line =
                        untrustedAuthorLine(name, answered, issues, entry, index)
                            ?: DoctorLine(Status.OK, name, answered)
                    val github = adapter?.native as? GitHubTracker
                    listOfNotNull(line, github?.let { requiredLabelsLine(name, it, entry, index) })
                },
                onFailure = {
                    listOf(
                        DoctorLine(
                            Status.FAIL,
                            name,
                            "the ${entry.kind} tracker did not answer: ${it.sentence()}",
                            "check its token, its settings and the network, then run loop doctor again",
                        ),
                    )
                },
            )
        }
    }

    /**
     * Loop-518: the line of the `required_labels` of [entry], the [index]th tracker of the workflow, a GitHub tracker
     * that answered: a warning naming each label its repository does not have and the fix, since `loop run` picks up no
     * issue without them and Loop never creates them. Null when it has no required label.
     */
    private fun requiredLabelsLine(
        tracker: String,
        adapter: GitHubTracker,
        entry: TrackerEntry,
        index: Int,
    ): DoctorLine? {
        val required = entry.requiredLabels.map { it.trim() }.filter { it.isNotEmpty() }
        if (required.isEmpty()) return null
        val name = "$tracker labels"
        val field = if (index == 0) "tracker.required_labels" else "trackers[${index - 1}].required_labels"
        val repo = (entry.settings as? GitHubTrackerSettings)?.let { "${it.owner}/${it.repo}" } ?: "the repository"
        val missing =
            try {
                runBlocking { adapter.missingLabels(required) }
            } catch (e: Exception) {
                Result.failure(e)
            }
        return missing.fold(
            onSuccess = { absent ->
                if (absent.isEmpty()) {
                    DoctorLine(Status.OK, name, "every label of $field exists on $repo: ${required.joinToString(", ")}")
                } else {
                    val shown = absent.joinToString(", ")
                    val one = absent.size == 1
                    DoctorLine(
                        Status.WARN,
                        name,
                        (if (one) "the label $shown of $field does not" else "the labels $shown of $field do not") +
                            " exist on $repo, so loop run picks up no issue of this tracker",
                        "create $shown on the repository, then put ${if (one) "it" else "them"} on the issues Loop should work",
                    )
                }
            },
            onFailure = {
                DoctorLine(
                    Status.WARN,
                    name,
                    "cannot check that the labels of $field exist on $repo: ${it.sentence()}",
                    "check that each label of $field exists on the repository",
                )
            },
        )
    }

    /**
     * Loop-497: a warning, never a failure, when [issues] of [entry], the [index]th tracker of the workflow, hold issues
     * that `loop run` skips as `untrusted_author`, with the associations GitHub gave their authors and both fixes. When
     * the tracker posts as a GitHub App, it also names why an organization member shows as `CONTRIBUTOR`. Null when
     * none is skipped for its author, so the line stays [answered].
     */
    private fun untrustedAuthorLine(
        name: String,
        answered: String,
        issues: List<Issue>,
        entry: TrackerEntry,
        index: Int,
    ): DoctorLine? {
        val associations = untrustedAuthorAssociations(issues)
        if (associations.isEmpty()) return null
        val listed = associations.distinct().sorted()
        val shown = listed.joinToString(", ")
        val reasons = listed.joinToString(", ") { "${IssueTextTrust.UNTRUSTED_AUTHOR} ($it)" }
        val app =
            if (entry.provider[GitHubTrackerSettings.APP_CLIENT_ID] != null) {
                ". This tracker posts as a GitHub App, which cannot see a private organization membership, so GitHub " +
                    "reports such a member as CONTRIBUTOR"
            } else {
                ""
            }
        val section = if (index == 0) "tracker.provider" else "trackers[${index - 1}].provider"
        // Loop-640: only a tracker that posts as a GitHub App trusts the approvers by login.
        val approvers =
            if (app.isEmpty()) {
                ""
            } else {
                "add the authors to channel.${ChannelConfig.APPROVERS}, which also lets them approve results, "
            }
        val restart = if (app.isEmpty()) "a change under $section waits" else "these changes wait"
        return DoctorLine(
            Status.WARN,
            name,
            "$answered, and loop run skips ${associations.size} of them as $reasons, GitHub giving their authors the " +
                "association${if (listed.size == 1) "" else "s"} $shown$app",
            "${approvers}make the authors' organization membership public on the organization's People page, or add $shown to " +
                "$section.trusted_associations, then restart loop run, since $restart for a restart",
        )
    }

    /**
     * The lines of the runner of [workflow] (r1-10), from its plugin's [loop.api.RunnerProvider.doctor] hook: its CLI on
     * the `PATH` of the agent env, Loop's own with the launcher folder first ([agentHostEnv]), its version and its sign in, in the agent home of the workflow's sandbox when it has
     * one. A plugin whose hook reports nothing, one built before it, gives one warning. No line when no plugin serves
     * the runner, which the workflow line already says.
     */
    private fun runnerLines(workflow: WorkflowFile): List<DoctorLine> {
        val kind = workflow.runner.kind
        val provider = host.runnerPlugins.getOrNull()?.provider(kind) ?: return emptyList()
        val name = "runner $kind"
        val sandbox =
            runnerSandbox(workflow).getOrElse {
                return listOf(
                    DoctorLine(
                        Status.FAIL,
                        name,
                        "cannot build the sandbox of the runner, so its sign in cannot be checked: ${it.sentence()}",
                        "fix the sandbox settings of ${workflow.path} as the workflow line says",
                    ),
                )
            }
        val env = AgentEnvPolicy(agentHostEnv(), agentEnvAllowedNames(workflow), workflow.config.agent.env)
        val failed = { e: Throwable ->
            listOf(
                DoctorLine(
                    Status.FAIL,
                    name,
                    "the checks of the runner plugin failed: ${e.sentence()}",
                    "check runners.${provider.section}",
                ),
            )
        }
        val checks =
            try {
                provider.doctor(workflow.runner.section(provider.section), env, sandbox)
            } catch (e: Exception) {
                return failed(e)
            } catch (e: LinkageError) {
                // A third party plugin built against another plugin-api, or missing a class it needs.
                return failed(e)
            }
        if (checks.isEmpty()) {
            return listOf(
                DoctorLine(
                    Status.WARN,
                    name,
                    "the runner plugin has no checks, so its CLI, version and sign in are not checked",
                    "check them by hand, or update the runner plugin",
                ),
            )
        }
        return checks.map { check ->
            val status =
                when (check.status) {
                    RunnerDoctorCheck.Status.OK -> Status.OK
                    RunnerDoctorCheck.Status.WARN -> Status.WARN
                    RunnerDoctorCheck.Status.FAIL -> Status.FAIL
                }
            DoctorLine(status, if (check.name.isBlank()) name else "$name ${check.name}", check.found, check.fix)
        }
    }

    /**
     * Whether an agent can start `loop` in the sandbox of [workflow], as `loop tool mcp` and the `loop tool` commands do
     * ([AgentLoopCheck]): a failure when it cannot, since an agent then has none of Loop's tools and the attempt goes on
     * without them. No line without a sandbox, or with one that cannot be built, which the runner's lines say.
     */
    private fun hasSandbox(workflow: WorkflowFile): Boolean = workflow.config.sandbox?.takeUnless { it.none } != null

    private fun agentToolsLine(workflow: WorkflowFile): DoctorLine? {
        val found = AgentLoopCheck(host, runnerSandbox).run(workflow, agentHostEnv()) ?: return null
        if (found.started) return DoctorLine(Status.OK, AGENT_TOOLS, "an agent can start ${found.launcher} in the sandbox")
        return DoctorLine(
            Status.FAIL,
            AGENT_TOOLS,
            "an agent cannot start ${found.launcher} in the sandbox, so it has none of Loop's tools: ${found.said}",
            "add the folder Loop is installed in and its Java, ${host.javaHome}, to sandbox.read_only of ${workflow.path}, take " +
                "them out of sandbox.deny_read, or install Loop outside your home folder",
        )
    }

    /**
     * Loop-469: the line of the comment reader, `channel.reader`, while `channel.comments` is on, as `loop run` checks
     * it at its start: a warning when its program cannot be found ([commentReaderWarning]), a failure when it is not
     * signed in in the agent home of the workflow's sandbox ([reviewerLoginRefusal]), `loop run` refusing to start then.
     * No line when the channel is off.
     */
    private fun readerLines(workflow: WorkflowFile): List<DoctorLine> {
        val runtime = commentReaderRuntime(workflow) ?: return emptyList()
        val model = workflow.config.channel.reader
        val name = "channel.reader"
        commentReaderWarning(workflow, host.rawEnv)?.let { warning ->
            return listOf(
                DoctorLine(
                    Status.WARN,
                    name,
                    warning,
                    "install its CLI as the message says, or set channel.reader to a model whose CLI is installed",
                ),
            )
        }
        val sandbox =
            runnerSandbox(workflow).getOrElse {
                return listOf(
                    DoctorLine(
                        Status.FAIL,
                        name,
                        "cannot build the sandbox of the runner, so the sign in of the comment reader cannot be checked: ${it.sentence()}",
                        "fix the sandbox settings of ${workflow.path} as the workflow line says",
                    ),
                )
            }
        reviewerLoginRefusal(runtime, workflow, sandbox, host.rawEnv)?.let { refusal ->
            return listOf(DoctorLine(Status.FAIL, name, refusal, "sign the reader's CLI in as the message says"))
        }
        return listOf(DoctorLine(Status.OK, name, "$model runs through ${reviewerCommand(runtime, workflow)}"))
    }

    /**
     * The host env the runner hook gets, its `PATH` with the folder of the launcher first, as `loop run` gives its agents
     * (Loop-429), so a CLI that sits only beside `loop` is found. With no launcher, as outside an install, the host env.
     */
    private fun agentHostEnv(): Map<String, String> {
        val launcherDir =
            host
                .launcher()
                .getOrNull()
                ?.parent
                ?.toString() ?: return host.rawEnv
        val path = host.rawEnv["PATH"]
        return host.rawEnv + ("PATH" to if (path.isNullOrEmpty()) launcherDir else "$launcherDir${File.pathSeparator}$path")
    }

    private fun diskLine(
        machine: DoctorMachine,
        folder: Path,
    ): DoctorLine {
        val free =
            machine.freeBytes(folder)
                ?: return DoctorLine(Status.WARN, "disk", "the free space under $folder cannot be read", "check that $folder is readable")
        val found = String.format(Locale.ROOT, "%.1f GB free under %s", free.toDouble() / GB, folder)
        val fix = "free disk space under $folder"
        return when {
            free < FAIL_BYTES -> DoctorLine(Status.FAIL, "disk", "$found, under 1 GB", fix)
            free < WARN_BYTES -> DoctorLine(Status.WARN, "disk", "$found, under 5 GB", fix)
            else -> DoctorLine(Status.OK, "disk", found)
        }
    }

    private fun caffeinateLine(machine: DoctorMachine): DoctorLine {
        val tool =
            machine.tool(CAFFEINATE)
                ?: return DoctorLine(
                    Status.WARN,
                    CAFFEINATE,
                    "not found on the PATH",
                    "put /usr/bin on the PATH of the shell that starts loop run, so caffeinate keeps the Mac awake during a run",
                )
        return DoctorLine(Status.OK, CAFFEINATE, "$tool keeps the Mac awake during a run")
    }

    private fun summary(
        failed: Int,
        warned: Int,
    ): String {
        val warnings = if (warned == 1) "1 warning" else "$warned warnings"
        return when {
            failed == 0 && warned == 0 -> "Every check passed."
            failed == 0 -> "No check failed, $warnings."
            else -> (if (failed == 1) "1 check failed" else "$failed checks failed") + (if (warned > 0) ", $warnings." else ".")
        }
    }

    private companion object {
        const val DEFAULT_WORKFLOW = "WORKFLOW.md"
        const val GITHUB = "github"
        const val CAFFEINATE = "caffeinate"
        const val ANDROID_HOME = "ANDROID_HOME"
        const val ANDROID_SDK = "android sdk"

        /** How long the git that lists the tracked files for the guard lines may take. */
        val GUARDS_GIT_TIMEOUT = 10.seconds

        /** Loop-446: the fix of a git older than clone workspaces need, on the git line or the workflow line. */
        val GIT_FIX = "install git ${CloneGitVersion.MINIMUM} or later and put it first on the PATH of the shell that starts loop run"

        /** What a secret under [SecretRedactor.MIN_SECRET_LENGTH] characters is, as the warning of `loop run` says. */
        const val SHORT = "under ${SecretRedactor.MIN_SECRET_LENGTH} characters, so Loop does not redact it"

        /** A value that is exactly `$NAME`. */
        val ENV_REF = Regex("""^\$([A-Za-z_][A-Za-z0-9_]*)$""")

        /** r1-02: the oldest Java the launcher starts Loop on. */
        const val MIN_JAVA = 21

        const val GB = 1024.0 * 1024 * 1024
        const val WARN_BYTES = 5L * 1024 * 1024 * 1024
        const val FAIL_BYTES = 1L * 1024 * 1024 * 1024
    }
}

/** Where the Java at [javaHome] came from: `runtime` in [installHome], the variable that names it in the launcher's order, else `PATH`. */
internal fun javaSource(
    javaHome: Path,
    installHome: Path?,
    envJavaHome: String?,
    envLoopJavaHome: String? = null,
): String {
    val home = realOf(javaHome)
    return when {
        installHome != null && home == realOf(installHome.resolve("runtime")) -> "runtime"
        envLoopJavaHome != null && home == realOf(Path(envLoopJavaHome)) -> "LOOP_JAVA_HOME"
        envJavaHome != null && home == realOf(Path(envJavaHome)) -> "JAVA_HOME"
        else -> "PATH"
    }
}

/** What `loop doctor` does, on its live line while it works. */
private enum class DoctorStep(
    override val text: String,
    override val slow: String = "this takes longer than usual",
) : LiveStep {
    READ("Reading the workflow"),
    MACHINE("Checking the tools"),
    SECRETS("Checking the secrets"),
    WORKFLOW("Checking the workflow"),
    GITHUB("Asking GitHub for the issues", "GitHub is slow to answer"),
    TRACKERS("Reading the issues"),
    AGENT_TOOLS("Starting Loop in the sandbox"),
    RUNNER("Checking the agent CLI", "the CLI is slow to answer"),
    TESTS("Counting the tests"),
    PARTS("Checking what is on in this project"),
}

private enum class Status(
    val word: String,
) {
    OK("ok"),
    WARN("warn"),
    FAIL("fail"),
}

/** One line of `loop doctor`: its status, the check's name, what it found, and the fix of a line that is not ok. */
private class DoctorLine(
    val status: Status,
    val name: String,
    val found: String,
    val fix: String? = null,
) {
    fun render(): String {
        val head = "${status.word.padEnd(STATUS_WIDTH)}$name: $found"
        return if (status == Status.OK || fix == null) head else "$head. Fix: $fix."
    }

    /** The line for a terminal, not redacted, which [TerminalText] does. */
    fun styled(): StateLine {
        val sign =
            when (status) {
                Status.OK -> Sign.OK
                Status.WARN -> Sign.WARN
                Status.FAIL -> Sign.FAIL
            }
        val ok = status == Status.OK
        return StateLine(sign, name, found, fix.takeIf { !ok }, apart = !ok)
    }

    private companion object {
        const val STATUS_WIDTH = 6
    }
}

/** The name of the doctor line on the launcher an agent starts. */
private const val AGENT_TOOLS = "agent tools"

/** The name of the doctor lines on what the deny guards read. */
private const val GUARDS = "guards"

/** Where a [kind], such as `kinds.code`, reads a language: the [index] in its `guards.languages`, null when it does not name it. */
private class GuardPlace(
    val kind: String,
    val index: Int?,
) {
    val list = "$kind.verify.guards.languages"
}

/** What the deny guards find of one language, its [count], for the kinds of [places], which all give the same count. */
private class GuardCount(
    private val count: TestCount,
    private val places: List<GuardPlace>,
) {
    val name = count.language.name

    /** The kinds whose workflow entry a fix can name: those that name the language, else all of them. */
    private val fixed = places.filter { it.index != null }.ifEmpty { places }
    private val named = places.any { it.index != null }
    private val lists = fixed.joinToString(" and ") { it.list }

    /** Named by its name alone, so its patterns are Loop's and not the user's. */
    private val known = count.language in TestLanguage.BUILT_IN + NamedTestLanguages.ALL

    /** Kotlin and Swift are always read, so without being named they show only once there is something to say. */
    val shown: Boolean =
        named ||
            count.tests > 0 ||
            count.failure != null ||
            count.unread.isNotEmpty() ||
            (count.stoppedAfter != null && count.files > 0)

    /** The line, which names its kinds too when the language is not [alone] with its name. */
    fun line(alone: Boolean): DoctorLine {
        val label = if (alone) name else "$name of ${places.joinToString(" and ") { it.kind }}"
        val problem = problem() ?: return DoctorLine(Status.OK, GUARDS, "$label, ${found()}${unread()}")
        return DoctorLine(Status.WARN, GUARDS, "$label, ${problem.first}${unread()}", problem.second)
    }

    /** The key [field] of the language in each kind that names it. */
    private fun keys(field: String): String = fixed.joinToString(" and ") { "${it.list}[${it.index}].$field" }

    private fun found(): String {
        val limit = count.stoppedAfter?.shown()
        if (count.language.test == null) {
            val stopped = if (limit == null) "" else "at least ${count.filesRead} of "
            return "$stopped${files(count.files)}, no test pattern, so deleted tests are not read one by one"
        }
        val tests = "${count.tests} ${if (count.tests == 1) "test" else "tests"}"
        if (limit == null) return "$tests in ${readFiles()}"
        return "at least $tests in the first ${count.filesRead} of ${files(count.files)}, stopped after $limit"
    }

    /** What is wrong with the count and its fix, or null. */
    private fun problem(): Pair<String, String>? {
        val limit = count.stoppedAfter?.shown()
        val failure = count.failure
        return when {
            failure != null ->
                "the test pattern fails on ${printable(failure.path)} (${printable(failure.reason)}), " +
                    "so a check that reads this file cannot run" to pattern("change")
            count.slowFile != null ->
                "the test pattern is slow on ${printable(count.slowFile!!)}, stopped after $limit with " +
                    "${count.filesRead} of ${files(count.files)} read" to
                    pattern("simplify") + ", since a check whose guards take over ${DenyGuards.BUDGET.shown()} cannot run"
            count.files == 0 && count.taken > 0 -> {
                val takers = count.takenBy.joinToString(" and ")
                val verb = if (count.takenBy.size == 1) "reads" else "read"
                "reads no file, $takers $verb the ${files(count.taken)} it matches first" to
                    "give $name globs that $takers ${if (count.takenBy.size == 1) "does" else "do"} not match, in $lists"
            }
            count.files == 0 && limit != null ->
                "no file found before the count stopped after $limit" to "check $lists"
            count.files == 0 ->
                "no file that git tracks matches ${globs()}" to
                    if (known) {
                        "take $name out of $lists, or add its test files to git"
                    } else {
                        "check ${keys("files")}, and add new test files to git"
                    }
            count.language.test == null || count.tests > 0 -> null
            count.unread.isNotEmpty() && (!named || count.unread.size == count.files) ->
                "no test counted" to "split a file over 16 MiB or make it readable, since a check that reads it cannot run"
            limit != null && count.filesRead == 0 ->
                "${files(count.files)} not counted, the count stopped after $limit" to
                    "run loop doctor again, or fix a slow pattern of the other guards lines first"
            limit != null ->
                "no test found in the first ${count.filesRead} of ${files(count.files)}, stopped after $limit" to pattern("check")
            else -> "no test found in ${readFiles()}, the test pattern finds nothing" to pattern("check")
        }
    }

    /** The fix of a `test` pattern: its key, or for a language Loop knows, the map that replaces its patterns. */
    private fun pattern(verb: String): String =
        if (known) "describe how $name tests are written in a map named $name in $lists" else "$verb ${keys("test")}"

    private fun unread(): String =
        when (count.unread.size) {
            0 -> ""
            1 -> "; ${printable(count.unread.single())} cannot be read"
            else -> "; ${count.unread.size} files cannot be read, such as ${printable(count.unread.first())}"
        }

    private fun globs(): String {
        val globs = count.language.files
        val more = globs.size - GLOBS_SHOWN
        return globs.take(GLOBS_SHOWN).joinToString(", ") + if (more > 0) " and $more more" else ""
    }

    private fun Duration.shown(): String = "$inWholeSeconds s"

    /** The files of a count that ended, `1 of 2 files` when one cannot be read. */
    private fun readFiles(): String = (if (count.unread.isEmpty()) "" else "${count.filesRead} of ") + files(count.files)

    private fun files(count: Int): String = "$count ${if (count == 1) "file" else "files"}"

    /** A file name comes from the repository, so it cannot send control characters to the terminal. */
    private fun printable(text: String): String = text.map { if (it.isISOControl()) '\uFFFD' else it }.joinToString("")

    private companion object {
        const val GLOBS_SHOWN = 3
    }
}

/** A secret a workflow references: a variable, `$NAME`, or an item of Loop's keychain file, `keychain:<service>`. */
private sealed interface SecretReference {
    val label: String

    data class Env(
        val name: String,
    ) : SecretReference {
        override val label: String get() = "\$$name"
    }

    data class Keychain(
        val service: String,
    ) : SecretReference {
        override val label: String get() = KeychainReference.PREFIX + service
    }
}

/**
 * Loop-497: the author association of each of [issues] its tracker blocks for its author, read from the blocked reason
 * as the tracker sets it, `untrusted_author (CONTRIBUTOR)`. An issue blocked for another reason is not counted.
 */
internal fun untrustedAuthorAssociations(issues: List<Issue>): List<String> =
    issues.mapNotNull { issue ->
        val reason = issue.blockedReason ?: return@mapNotNull null
        if (!reason.startsWith(IssueTextTrust.UNTRUSTED_AUTHOR)) return@mapNotNull null
        reason
            .removePrefix(IssueTextTrust.UNTRUSTED_AUTHOR)
            .trim()
            .removeSurrounding("(", ")")
            .trim()
            .ifEmpty { "missing" }
    }
