package loop.cli

import loop.cli.starter.ActionsWorkflows
import loop.core.delivery.AutoMerge
import loop.core.events.PrintableText
import loop.core.sandbox.SandboxConfig
import loop.core.trackers.TrackerEntry
import loop.core.verify.TestCount
import loop.core.workflow.CheckConfig
import loop.core.workflow.CiMode
import loop.core.workflow.CiNoRun
import loop.core.workflow.ConfigValue
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.DenyGuard
import loop.core.workflow.IosSandboxMode
import loop.core.workflow.JudgmentCallsMode
import loop.core.workflow.KindConfig
import loop.core.workflow.SandboxPreflight
import loop.core.workflow.WorkflowFile
import loop.tracker.github.BranchRules
import loop.tracker.github.GitHubTrackerSettings

/** The check that `loop init` writes when it knows no check command: it always fails. */
internal const val PLACEHOLDER_CHECK = "echo 'set the check command' >&2; exit 1"

/** Whether a part of Loop works in a project; [UNKNOWN] when Loop cannot tell, never a guess. */
internal enum class PartState(
    val word: String,
) {
    ON("on"),
    OFF("off"),
    UNKNOWN("unknown"),
}

/** The line of one part of Loop: its state, what Loop [found], and the [fix] of a part that is not on. */
internal class PartLine(
    val state: PartState,
    val name: String,
    val found: String,
    val fix: String? = null,
) {
    fun render(): String {
        val head = "${state.word.padEnd(STATE_WIDTH)}$name: $found"
        return if (fix == null) head else "$head. Fix: $fix."
    }

    private companion object {
        const val STATE_WIDTH = 9
    }
}

/**
 * What a `loop doctor` run hands to `loop init`, which prints the lines of the parts itself, after its next steps, so
 * they are the last lines of both commands.
 */
internal interface PartsReport {
    /** Set before the run, so that the doctor does not print [parts]. */
    var partsHeld: Boolean

    /** The lines to print, redacted; empty before the run and with no workflow. */
    val parts: List<String>
}

/**
 * Why the merge risk reviewer cannot run, [found], and its [fix], with no end mark. With [known] false, Loop could not
 * check it.
 */
internal class ReviewerProblem(
    val found: String,
    val fix: String?,
    val known: Boolean = true,
)

/** What [WorkflowParts] cannot read from the workflow file. Null is what Loop could not read. */
internal class PartsFacts(
    /** Whether this machine is a Mac, the only one with a sandbox and where `loop init` sets up pull requests. */
    val mac: Boolean,
    /** The tests that the deny guards of the `code` kind find. */
    val counts: List<TestCount>?,
    /** Whether the project has tests that the deny guards do not read. */
    val unread: Boolean,
    /** The URL of each git remote of the project, by its name. */
    val remotes: Map<String, String>?,
    /** Why the merge risk reviewer cannot run, null when it can. */
    val reviewer: ReviewerProblem?,
    /** The workflow files that run for a pull request to the base branch. */
    val workflows: ActionsWorkflows?,
    /** The rules of the base branch on GitHub, null without a pull request. */
    val rules: BranchRules?,
)

/**
 * The parts of Loop that are on and off for the `code` kind of [workflow], one line each, for the end of `loop doctor`
 * and `loop init`. The state comes from the loaded file and not from the answers of `loop init`, so it is right for a
 * file edited by hand too. A part that depends on another names the first line to fix.
 */
internal class WorkflowParts(
    private val workflow: WorkflowFile,
    private val facts: PartsFacts,
) {
    private val kind: KindConfig? = workflow.config.kinds?.code
    private val delivery = kind?.delivery
    private val pullRequest = delivery?.pullRequest
    private val merge = pullRequest?.merge
    private val base = pullRequest?.base ?: "main"
    private val auto = delivery?.policy == DeliveryPolicy.Auto

    /** As the gate of an auto merge reads them, holdout checks included. */
    private val checks = kind?.let { it.checks + it.holdout }.orEmpty()
    private val deny = checks.filterIsInstance<CheckConfig.DiffPolicy>().flatMap { it.deny }.distinct()

    private val sandbox = sandboxLine()
    private val check = checkLine()
    private val guards = guardsLine()
    private val pull = pullRequestLine()
    private val unconfined = AutoMerge.hasUnconfinedSimulator(checks)

    /** The first line, in the order of the work, that keeps Loop from an auto merge whatever the policy is. */
    private val blocker: PartLine? =
        when {
            kind == null -> check
            unconfined -> sandbox
            check.state == PartState.OFF -> check
            deny.isEmpty() -> guards
            pull.state == PartState.OFF -> pull
            else -> null
        }

    fun lines(): List<PartLine> {
        val risk = riskLine()
        val ci = ciLine()
        return listOf(issuesLine(), sandbox, check, guards, pull, risk, ci, autoMergeLine(risk, ci), rulesLine())
    }

    private fun issuesLine(): PartLine =
        PartLine(
            PartState.ON,
            "Issues",
            workflow.trackers.all
                .map(::issues)
                .listed(),
        )

    private fun issues(entry: TrackerEntry): String {
        val place =
            when (entry.kind) {
                "github" -> {
                    val settings = entry.settings as? GitHubTrackerSettings
                    val repo = settings?.let { "${it.owner}/${it.repo}" } ?: (entry.provider["repo"] as? ConfigValue.Str)?.value
                    "the GitHub issues of ${repo ?: "the repository"}"
                }
                "files" -> "the issue files under ${entry.dir}"
                else -> "the issues of the ${entry.kind} tracker"
            }
        val labels = entry.requiredLabels.listed()
        val noun = if (entry.requiredLabels.size == 1) "label" else "labels"
        return if (labels.isEmpty()) place else "$place, with the $noun $labels"
    }

    private fun sandboxLine(): PartLine {
        val config = workflow.config.sandbox
        val simulator = checks.firstOrNull { AutoMerge.hasUnconfinedSimulator(listOf(it)) }
        return when {
            config == null -> off(SANDBOX, "the workflow has no sandbox block", "fix the workflow line first")
            config.none -> {
                val found = "sandbox.kind is ${SandboxConfig.NONE}, so the agents and the checks run with the access of your user"
                if (facts.mac) off(SANDBOX, found, "set sandbox.kind: ${SandboxPreflight.SEATBELT}") else off(SANDBOX, "$found. $MAC_ONLY")
            }
            config.kind == SandboxPreflight.SEATBELT && !facts.mac -> off(SANDBOX, "sandbox.kind is ${config.kind}. $MAC_ONLY")
            simulator is CheckConfig.IosUiTest ->
                off(
                    SANDBOX,
                    "the iOS tests run on a simulator outside the sandbox",
                    "set sandbox_mode: ${IosSandboxMode.Sandboxed.wire} on the ios_ui_test check",
                )
            simulator != null ->
                off(
                    SANDBOX,
                    "the check ${short(simulator.label)} uses an iOS simulator outside the sandbox",
                    "replace this check with an ios_ui_test check",
                )
            config.kind == SandboxPreflight.SEATBELT -> on(SANDBOX, "the agents and the checks run in the macOS sandbox")
            else -> on(SANDBOX, "the agents and the checks run in the sandbox ${config.kind}")
        }
    }

    private fun checkLine(): PartLine {
        if (kind == null) {
            return off(CHECKS, "the workflow has no kinds, so Loop verifies nothing", "add kinds.code, as loop init writes it")
        }
        val run = kind.checks.filterNot { it is CheckConfig.DiffPolicy || it is CheckConfig.AcceptanceCommands }
        return when {
            run.any { it is CheckConfig.Command && it.run.trim() == PLACEHOLDER_CHECK } ->
                off(CHECKS, "the check is a placeholder that fails", "set the check command in kinds.code.verify.checks")
            run.isEmpty() && kind.checks.any { it is CheckConfig.AcceptanceCommands } ->
                on(CHECKS, "only the command of each acceptance criterion")
            run.isEmpty() ->
                off(CHECKS, "no check builds or tests the project", "add the check command to kinds.code.verify.checks")
            onlyBuilds(run) -> on(CHECKS, "builds the app, runs no test")
            else -> {
                val more = run.size - 1
                val others = if (more == 0) "" else ", and $more more ${if (more == 1) "check" else "checks"}"
                on(CHECKS, described(run.first(), others))
            }
        }
    }

    private fun described(
        check: CheckConfig,
        others: String,
    ): String =
        when {
            check !is CheckConfig.IosUiTest -> short(check.label) + others
            check.onlyTesting.isEmpty() -> "the iOS tests of the scheme ${short(check.scheme)}$others"
            else ->
                "the iOS tests ${short(check.onlyTesting.listed())} of the scheme ${short(check.scheme)}$others. " +
                    "Other tests, such as UI tests, are not run"
        }

    /** Whether every one of the checks [run] is the `xcodebuild` command that `loop init` writes for an app with no test. */
    private fun onlyBuilds(run: List<CheckConfig>): Boolean =
        run.isNotEmpty() &&
            run.all { it is CheckConfig.Command && XCODEBUILD in it.run && BUILD_ONLY in it.run && "test-without-building" !in it.run }

    private fun guardsLine(): PartLine {
        val key = "kinds.code.verify.guards"
        if (kind == null) return dependent(GUARDS_PART, "Loop verifies nothing", check)
        if (deny.isEmpty()) {
            return off(
                GUARDS_PART,
                "guards.deny is not set, so Loop does not see a lost test",
                "set $key.deny, and name the language of your tests in guards.languages",
            )
        }
        val counts = facts.counts
        val tests = counts.orEmpty().sumOf { it.tests }
        val partial = counts == null || counts.any { it.stoppedAfter != null || it.failure != null }
        if (tests == 0 && partial) return PartLine(PartState.UNKNOWN, GUARDS_PART, "the tests are not all counted, see the guards line")
        if (tests == 0) return off(GUARDS_PART, "Loop finds no test that it can read", "name the language of your tests in $key.languages")
        val refused =
            if (missingDeny().isEmpty()) {
                "a lost, skipped or weakened test is refused"
            } else {
                "only ${deny.listed { it.key }} ${if (deny.size == 1) "is" else "are"} refused"
            }
        val found =
            counts.orEmpty().filter { it.tests > 0 }.listed {
                "${it.tests} ${it.language.name} ${if (it.tests == 1) "test" else "tests"}"
            }
        val unread = if (facts.unread) ". Other tests are not read, see the guards line" else ""
        return on(GUARDS_PART, "$refused, ${if (partial) "at least " else ""}$found found$unread")
    }

    private fun missingDeny(): List<DenyGuard> = DenyGuard.entries - deny.toSet()

    private fun pullRequestLine(): PartLine {
        if (kind == null) return dependent(PULL_REQUEST, "Loop delivers nothing", check)
        val remotes = facts.remotes
        val init = "run loop init --force, which replaces WORKFLOW.md"
        return when {
            pullRequest == null && remotes != null && remotes.values.none { StarterFound.gitHubRepoOf(it) != null } ->
                off(
                    PULL_REQUEST,
                    "this repository has no GitHub remote",
                    "add a GitHub remote, then ${if (facts.mac) init else "set $PULL_REQUEST_KEY"}",
                )
            pullRequest == null ->
                off(PULL_REQUEST, "$PULL_REQUEST_KEY is not set", if (facts.mac) "$init, or set this key" else "set this key")
            remotes != null && pullRequest.remote !in remotes ->
                off(
                    PULL_REQUEST,
                    "this repository has no git remote ${short(pullRequest.remote)}",
                    "add it, or name yours in $PULL_REQUEST_KEY.remote",
                )
            else -> on(PULL_REQUEST, "Loop opens it on ${repository()}, into $base")
        }
    }

    private fun repository(): String = pullRequestBase(workflow)?.first ?: "the repository"

    private fun riskLine(): PartLine {
        val reviewer = delivery?.risk?.reviewer
        val problem = facts.reviewer
        return when {
            !auto || merge == null || reviewer == null -> dependent(RISK, "only an auto merge needs it", blocker)
            problem != null ->
                PartLine(if (problem.known) PartState.OFF else PartState.UNKNOWN, RISK, problem.found, problem.fix)
            else -> on(RISK, "${short(reviewer)} rates each change before an auto merge")
        }
    }

    private fun ciLine(): PartLine {
        val add = "add a GitHub Actions workflow for pull requests"
        val workflows = facts.workflows
        val noFile = "Loop finds no workflow file that runs for a pull request"
        return when {
            pullRequest == null -> dependent(CI, "Loop opens no pull request", if (kind == null) check else pull)
            merge == null -> dependent(CI, "Loop does not merge the pull request", blocker)
            merge.ci == CiMode.None ->
                off(
                    CI,
                    "ci is none, so a merge waits for no run",
                    if (workflows?.run == true) "set ci: actions" else "$add, then set ci: actions",
                )
            workflows == null && merge.ciNoRun == CiNoRun.Pass ->
                PartLine(PartState.UNKNOWN, CI, "$base is not checked out here, so Loop cannot tell which workflow runs")
            workflows == null -> on(CI, "a merge waits for the GitHub Actions runs")
            workflows.run -> on(CI, "a merge waits for the GitHub Actions runs, ${short(workflows.files.listed())} here")
            merge.ciNoRun == CiNoRun.Pass ->
                off(CI, "$noFile, so a merge goes on when no run starts", "$add, then remove ci_no_run")
            else ->
                PartLine(PartState.UNKNOWN, CI, "$noFile, and a merge with no run waits for you", "$add, or set ci_no_run: pass")
        }
    }

    private fun autoMergeLine(
        risk: PartLine,
        ci: PartLine,
    ): PartLine {
        val waits = "each result waits for you"
        val missing = missingDeny()
        return when {
            blocker != null -> dependent(AUTO_MERGE, waits, blocker)
            !auto -> humanLine()
            merge == null ->
                off(AUTO_MERGE, "Loop opens the pull request, and you merge it on GitHub", "set merge under $PULL_REQUEST_KEY")
            missing.isNotEmpty() ->
                off(
                    AUTO_MERGE,
                    "guards.deny leaves out ${missing.listed { it.key }}, so $waits",
                    "add ${if (missing.size == 1) "it" else "them"} to kinds.code.verify.guards.deny",
                )
            risk.state == PartState.OFF -> dependent(AUTO_MERGE, waits, risk)
            risk.state == PartState.UNKNOWN -> PartLine(PartState.UNKNOWN, AUTO_MERGE, "it depends on the $RISK line")
            // A merge with no run waits for the user, and no workflow file is here to start one.
            ci.state == PartState.UNKNOWN && ci.fix != null ->
                PartLine(PartState.UNKNOWN, AUTO_MERGE, "it depends on the $CI line")
            else -> {
                val judged =
                    delivery?.autoMerge?.judgmentCalls == JudgmentCallsMode.Wait &&
                        kind?.checks.orEmpty().any { it is CheckConfig.AcceptanceCommands }
                on(
                    AUTO_MERGE,
                    "Loop merges a low risk change into $base by itself, any other result waits for $APPROVE" +
                        if (judged) ", also one with a criterion that has no command" else "",
                )
            }
        }
    }

    /** Auto merge under `policy: human`, with no other line to fix first. */
    private fun humanLine(): PartLine {
        val run = kind?.checks.orEmpty().filterIsInstance<CheckConfig.Command>()
        val init = "run loop init --force"
        val keys = "set policy: auto, auto_merge.enabled, risk.reviewer and pull_request.merge under kinds.code.delivery"
        return when {
            onlyBuilds(run) ->
                off(
                    AUTO_MERGE,
                    "the check runs no test, so each verified result waits for $APPROVE",
                    "add a test target, then $init, which replaces WORKFLOW.md",
                )
            run.any { XCODEBUILD in it.run } ->
                off(
                    AUTO_MERGE,
                    "policy is human, so each verified result waits for $APPROVE",
                    "use an ios_ui_test check in place of the xcodebuild command, then $keys",
                )
            else -> {
                val found =
                    if (merge == null) {
                        "policy is human, so each verified result waits for $APPROVE, and you merge it on GitHub"
                    } else {
                        "policy is human, so Loop merges only after $APPROVE"
                    }
                off(AUTO_MERGE, found, if (facts.mac) "$init and answer yes, which replaces WORKFLOW.md, or $keys" else keys)
            }
        }
    }

    private fun rulesLine(): PartLine {
        if (pullRequest == null) {
            val first = if (kind == null) check else pull
            return PartLine(PartState.UNKNOWN, RULES, "Loop opens no pull request", "fix the ${first.name} line first")
        }
        return when (val rules = facts.rules) {
            null -> PartLine(PartState.UNKNOWN, RULES, "the rules of $base were not read")
            is BranchRules.Unreadable -> PartLine(PartState.UNKNOWN, RULES, PrintableText.oneLine(rules.reason))
            BranchRules.NotOnPlan -> off(RULES, "the GitHub plan of ${repository()} has no rulesets")
            is BranchRules.Read -> {
                val missing =
                    listOfNotNull(
                        "need a pull request".takeIf { !rules.pullRequestRequired },
                        "refuse a force push".takeIf { !rules.forcePushRefused },
                        "refuse a deletion".takeIf { !rules.deletionRefused },
                    )
                if (missing.isEmpty()) return on(RULES, "$base needs a pull request, and refuses a force push and a deletion")
                off(
                    RULES,
                    "no ruleset on GitHub makes $base ${missing.listed()}. Loop does not read classic branch protection",
                    "add a ruleset for $base on GitHub that does, with 0 required approvals, since a required review stops an auto merge",
                )
            }
        }
    }

    private fun on(
        name: String,
        found: String,
    ) = PartLine(PartState.ON, name, found)

    private fun off(
        name: String,
        found: String,
        fix: String? = null,
    ) = PartLine(PartState.OFF, name, found, fix)

    /** The line of the part [name], off because of the line [first], or because of auto merge when no line stops that. */
    private fun dependent(
        name: String,
        found: String,
        first: PartLine?,
    ) = off(name, found, "fix the ${first?.name ?: AUTO_MERGE} line first")

    /** `a`, `a and b`, or `a, b and c`. */
    private fun <T> List<T>.listed(text: (T) -> String = { it.toString() }): String =
        if (size < 2) joinToString(transform = text) else dropLast(1).joinToString(transform = text) + " and " + text(last())

    /** [text] of the workflow file as a short printable line. */
    private fun short(text: String): String {
        val line = PrintableText.oneLine(text.trim())
        val cut = PrintableText.cut(line, SHORT)
        return if (cut.length < line.length) cut.trimEnd() + "..." else line
    }

    companion object {
        /** The line above the parts. */
        const val TITLE = "What is on in this project:"

        /** The only line for a workflow that does not load. */
        val NOT_LOADED = PartLine(PartState.UNKNOWN, "All parts", "the workflow does not load", "fix the workflow line first")

        private const val SANDBOX = "Sandbox"
        private const val CHECKS = "Checks"
        private const val GUARDS_PART = "Test guards"
        private const val PULL_REQUEST = "Pull request"
        private const val RISK = "Merge risk"
        private const val CI = "CI wait"
        private const val AUTO_MERGE = "Auto merge"
        private const val RULES = "Branch rules"

        private const val MAC_ONLY = "The sandbox is macOS only for now"
        private const val APPROVE = "loop approve <issue>"
        private const val XCODEBUILD = "xcodebuild"
        private const val BUILD_ONLY = "build-for-testing"
        private const val SHORT = 80
    }
}
