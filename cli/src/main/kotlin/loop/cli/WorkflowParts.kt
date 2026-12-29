package loop.cli

import loop.api.BranchName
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
import loop.core.workflow.untrustedAcceptanceCommands
import loop.core.workflow.untrustedTrackersOf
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
    /** The line, through [redact] before anything else, since a secret with a line ending in it matches only as it is. */
    fun render(redact: (String) -> String = { it }): String {
        val head = "$name: $found"
        // One line whatever the workflow file holds: a line ending or an escape in a value cannot make a line of its own.
        return state.word.padEnd(STATE_WIDTH) + PrintableText.oneLine(redact(if (fix == null) head else "$head. Fix: $fix."))
    }

    /** The line for a terminal, not redacted, which [TerminalText] does. */
    fun styled(): StateLine {
        val sign =
            when (state) {
                PartState.ON -> Sign.ON
                PartState.OFF -> Sign.OFF
                PartState.UNKNOWN -> Sign.UNKNOWN
            }
        return StateLine(sign, name, found, fix, oneLine = true)
    }

    private companion object {
        const val STATE_WIDTH = 9
    }
}

/**
 * What a `loop doctor` run gives `loop init`, which asks for the lines of the parts itself, after its next steps, so
 * they are the last lines of both commands.
 */
internal interface PartsReport {
    /** Set before the run, so that the doctor does not print the lines of the parts. */
    var partsHeld: Boolean

    /**
     * Prints the lines, on the terminal of the run. The doctor does it, since it alone knows each secret that it read. Prints
     * nothing before the run and with no workflow.
     */
    fun printParts()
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
    /** Why `loop run` refuses the sandbox settings, null when it does not. */
    val sandboxRefusal: String?,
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

    /** Whether the result goes on the issue. The loader refuses it with a pull request, so no fix may ask for one. */
    private val attach = delivery?.attach == true

    /** As the gate of an auto merge reads them, holdout checks included. */
    private val checks = kind?.let { it.checks + it.holdout }.orEmpty()
    private val deny = checks.filterIsInstance<CheckConfig.DiffPolicy>().flatMap { it.deny }.distinct()

    /** The trackers whose issues this kind can take and whose text runs no command. */
    private val untrusted = kind?.let { untrustedTrackersOf(it, workflow.trackers) }.orEmpty()
    private val criteriaDeclared = kind?.checks.orEmpty().any { it is CheckConfig.AcceptanceCommands }

    private val sandbox = sandboxLine()
    private val check = checkLine()
    private val guards = guardsLine()
    private val pull = pullRequestLine()
    private val unconfined = AutoMerge.hasUnconfinedSimulator(checks)

    /**
     * Whether no result is ever verified: no check at all, or a placeholder. The engine takes a kind whose only check is
     * `diff_policy`, or whose only checks are the holdout ones.
     */
    private val unverified = checks.isEmpty() || checks.any(::isPlaceholder)
    private val criteria = criteriaLine()

    /** The line of the settings with which `loop run` does not start, so nothing after it happens. */
    private val refused: PartLine? =
        when {
            facts.sandboxRefusal != null -> sandbox
            criteriaDeclared && untrusted.isNotEmpty() -> criteria
            // Another kind declares them. These lines are about the code kind, so the workflow line of the doctor tells it.
            untrustedAcceptanceCommands(workflow) != null -> off("workflow", "loop run refuses acceptance_commands")
            else -> null
        }

    /** The first line, in the order of the work, that keeps Loop from an auto merge whatever the policy is. */
    private val blocker: PartLine? =
        when {
            refused != null -> refused
            unverified -> check
            unconfined -> sandbox
            deny.isEmpty() -> guards
            pull.state == PartState.OFF -> pull
            else -> null
        }

    /** The first line to fix for a merge by Loop: under `policy: auto` with no `merge`, the engine reads no guard before that. */
    private val mergeBlocker: PartLine? =
        if (auto && merge == null && refused == null && !unverified) pull.takeIf { it.state == PartState.OFF } else blocker

    fun lines(): List<PartLine> {
        val risk = riskLine()
        val ci = ciLine()
        val parts = listOf(issuesLine(), sandbox, check, criteria, guards, pull, risk, ci, autoMergeLine(risk, ci), rulesLine())
        return parts + listOfNotNull(notificationsLine())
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
        val refusal = facts.sandboxRefusal
        return when {
            config == null -> off(SANDBOX, "the workflow has no sandbox block", "fix the workflow line first")
            config.none -> {
                val comments = if (refusal == null) "" else ". loop run refuses this with $COMMENTS on"
                val found = "sandbox.kind is ${SandboxConfig.NONE}, so the agents and the checks run with the access of your user$comments"
                val more = simulator?.let { ", and ${simulatorFix(it)}" }.orEmpty()
                if (facts.mac) {
                    off(SANDBOX, found, "set sandbox.kind: ${SandboxPreflight.SEATBELT}$more")
                } else {
                    off(SANDBOX, "$found. $MAC_ONLY", "set $COMMENTS: false".takeIf { refusal != null })
                }
            }
            config.kind == SandboxPreflight.SEATBELT && !facts.mac -> {
                val comments = if (workflow.config.channel.comments) "$COMMENTS: false and " else ""
                off(
                    SANDBOX,
                    "sandbox.kind is ${config.kind}, so loop run does not start. $MAC_ONLY",
                    "set ${comments}sandbox.kind: ${SandboxConfig.NONE}, with which the agents and the checks have the access of your user",
                )
            }
            // The refusal ends with what to change.
            refusal != null ->
                off(SANDBOX, "loop run does not start, ${refusal.substringBefore("; ")}", refusal.substringAfter("; ", "").ifEmpty { null })
            simulator is CheckConfig.IosUiTest ->
                off(SANDBOX, "the iOS tests run on a simulator outside the sandbox", simulatorFix(simulator))
            simulator != null ->
                off(SANDBOX, "the check ${short(simulator.label)} uses an iOS simulator outside the sandbox", simulatorFix(simulator))
            config.kind == SandboxPreflight.SEATBELT -> on(SANDBOX, "the agents and the checks run in the macOS sandbox")
            else -> on(SANDBOX, "the agents and the checks run in the sandbox ${config.kind}")
        }
    }

    /** How to keep the simulator of [check] in the sandbox. */
    private fun simulatorFix(check: CheckConfig): String =
        if (check is CheckConfig.IosUiTest) {
            "set sandbox_mode: ${IosSandboxMode.Sandboxed.wire} on the ios_ui_test check"
        } else {
            "replace the check ${short(check.label)} with an ios_ui_test check"
        }

    private fun isPlaceholder(check: CheckConfig): Boolean = check is CheckConfig.Command && check.run.trim() == PLACEHOLDER_CHECK

    private fun checkLine(): PartLine {
        if (kind == null) {
            return off(CHECKS, "the workflow has no kinds, so Loop verifies nothing", "add kinds.code, as loop init writes it")
        }
        val run = running(kind)
        return when {
            checks.any(::isPlaceholder) ->
                off(CHECKS, "the check is a placeholder that fails", "set the check command in kinds.code.verify.checks")
            run.isEmpty() && criteriaDeclared && untrusted.isNotEmpty() ->
                off(
                    CHECKS,
                    "the only check is the command of each acceptance criterion, and Loop runs none from these issues",
                    "fix the $CRITERIA line first",
                )
            run.isEmpty() && criteriaDeclared ->
                on(CHECKS, "only the command of each acceptance criterion")
            run.isEmpty() && kind.holdout.any { it !is CheckConfig.DiffPolicy } -> on(CHECKS, "only the holdout checks")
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

    /** The checks of [kind] that run something of the project. */
    private fun running(kind: KindConfig): List<CheckConfig> =
        kind.checks.filterNot { it is CheckConfig.DiffPolicy || it is CheckConfig.AcceptanceCommands }

    private fun described(
        check: CheckConfig,
        others: String,
    ): String =
        when {
            check !is CheckConfig.IosUiTest -> short(check.label) + others
            check.onlyTesting.isEmpty() -> "the iOS tests of ${tested(check)}$others"
            else -> "the iOS tests ${short(check.onlyTesting.listed())} of ${tested(check)}$others. The other tests are not run"
        }

    /** What the iOS [check] tests: its test plan when it names one, and its scheme. */
    private fun tested(check: CheckConfig.IosUiTest): String =
        check.testPlan?.let { "the test plan ${short(it)} of " }.orEmpty() + "the scheme ${short(check.scheme)}"

    /** Whether every one of the checks [run] is the `xcodebuild` command that `loop init` writes for an app with no test. */
    private fun onlyBuilds(run: List<CheckConfig>): Boolean =
        run.isNotEmpty() &&
            run.all { it is CheckConfig.Command && XCODEBUILD in it.run && BUILD_ONLY in it.run && "test-without-building" !in it.run }

    /**
     * Whether Loop reads the acceptance criteria of an issue. No other line depends on it, since the engine verifies and
     * merges without it.
     */
    private fun criteriaLine(): PartLine {
        if (kind == null) return dependent(CRITERIA, "Loop verifies nothing", check)
        val add = "add { type: acceptance_commands } to kinds.code.verify.checks"
        return when {
            // With such a tracker loop run refuses the check, so to add it alone would stop the workflow.
            untrusted.isNotEmpty() -> {
                val trust = "use only OWNER, MEMBER or COLLABORATOR in ${untrusted.listed { associationsKey(it.id) }}"
                // The adapters of a running loop run keep the associations they started with.
                val fix = listOfNotNull(trust, add.takeIf { !criteriaDeclared }, "then restart loop run").joinToString(", ")
                off(
                    CRITERIA,
                    "${untrusted.listed { "tracker ${it.id} ${it.trust.reason}" }}, so Loop runs no command from " +
                        if (untrusted.size == 1) "its issues" else "their issues",
                    if (untrusted.all { it.kind == "github" }) {
                        fix
                    } else {
                        "take acceptance_commands out of kinds.code.verify.checks".takeIf { criteriaDeclared }
                    },
                )
            }
            criteriaDeclared && unverified -> dependent(CRITERIA, "Loop verifies no result", check)
            criteriaDeclared -> on(CRITERIA, "Loop runs the command of each criterion that has one, and lists the others for you")
            else -> off(CRITERIA, "Loop does not check the acceptance criteria of an issue", add)
        }
    }

    /** The key of the tracker [id] as the file has it, since a tracker with no id in the file is `default`. */
    private fun associationsKey(id: String): String {
        val index = workflow.trackers.ids.indexOf(id)
        val section = if (index == 0) "tracker" else "trackers[${index - 1}]"
        return "$section.provider.trusted_associations"
    }

    private fun guardsLine(): PartLine {
        val key = "kinds.code.verify.guards"
        if (kind == null) return dependent(GUARDS_PART, "Loop verifies nothing", check)
        if (deny.isEmpty() && !kind.guards?.deny.isNullOrEmpty()) {
            // The loader adds the guards to a list of checks, never to an empty one.
            return off(
                GUARDS_PART,
                "kinds.code.verify.checks is empty, so Loop does not run the guards",
                "add a check to kinds.code.verify.checks",
            )
        }
        if (deny.isEmpty()) {
            return off(
                GUARDS_PART,
                "guards.deny is not set, so Loop does not see a lost test",
                "set $key.deny, and name the language of your tests in guards.languages",
            )
        }
        val counts = facts.counts
        // A language with no test pattern has no test to count, but deleted_tests refuses its lost files.
        val lostFiles = DenyGuard.DELETED_TESTS in deny
        val seen = counts.orEmpty().filter { it.tests > 0 || (lostFiles && it.language.test == null && it.files > 0) }
        val partial = counts == null || counts.any { it.stoppedAfter != null || it.failure != null || it.unread.isNotEmpty() }
        if (seen.isEmpty() && partial) {
            return PartLine(PartState.UNKNOWN, GUARDS_PART, "the tests are not all counted, see the guards line")
        }
        if (seen.isEmpty()) {
            return off(
                GUARDS_PART,
                "Loop finds no test that it can read",
                "name the language of your tests in $key.languages",
            )
        }
        val refused =
            if (missingDeny().isEmpty()) {
                "a lost, skipped or weakened test is refused when Loop can read the change"
            } else {
                "only ${deny.listed { it.key }} ${if (deny.size == 1) "is" else "are"} refused"
            }
        val found =
            seen.listed {
                val whole = it.language.test == null
                val (number, noun) = if (whole) it.files to "file" else it.tests to "test"
                "$number ${it.language.name} $noun${if (number == 1) "" else "s"}${if (whole) " with no test pattern" else ""}"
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
            attach -> off(PULL_REQUEST, "Loop attaches the result to its issue in place of a pull request")
            pullRequest == null && remotes != null && remotes.values.none { StarterFound.gitHubRepoOf(it) != null } ->
                off(
                    PULL_REQUEST,
                    "this repository has no GitHub remote",
                    "add a GitHub remote, then ${if (facts.mac) init else "set $PULL_REQUEST_KEY"}",
                )
            pullRequest == null ->
                off(PULL_REQUEST, "$PULL_REQUEST_KEY is not set", if (facts.mac) "$init, or set this key" else "set this key")
            !BranchName.isBase(base) ->
                off(
                    PULL_REQUEST,
                    "the base ${short(base)} is not a branch name",
                    "set $PULL_REQUEST_KEY.base to a branch",
                )
            remotes == null -> PartLine(PartState.UNKNOWN, PULL_REQUEST, "git cannot list the remotes of this folder")
            pullRequest.remote !in remotes ->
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
            attach -> off(RISK, "only an auto merge needs it")
            !auto || merge == null || reviewer == null -> dependent(RISK, "only an auto merge needs it", mergeBlocker)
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
            merge == null -> dependent(CI, "Loop does not merge the pull request", mergeBlocker)
            merge.ci == CiMode.None ->
                off(
                    CI,
                    "ci is none, so a merge waits for no run",
                    if (workflows?.run == true) "set ci: actions" else "$add, then set ci: actions",
                )
            workflows == null && merge.ciNoRun == CiNoRun.Pass && facts.remotes == null ->
                PartLine(PartState.UNKNOWN, CI, "git cannot read this folder, so Loop cannot tell which workflow runs")
            workflows == null && merge.ciNoRun == CiNoRun.Pass ->
                PartLine(PartState.UNKNOWN, CI, "$base is not checked out here, so Loop cannot tell which workflow runs")
            workflows == null -> on(CI, "a merge waits for the GitHub Actions runs")
            workflows.run -> on(CI, "a merge waits for the GitHub Actions runs, ${short(workflows.files.listed())} here")
            merge.ciNoRun == CiNoRun.Pass ->
                off(
                    CI,
                    "$noFile, so a merge goes on when no run starts, unless the workspace holds an unknown file that git ignores",
                    "$add, then remove ci_no_run",
                )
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
        val approvals = (facts.rules as? BranchRules.Read)?.approvals ?: 0
        return when {
            kind == null -> dependent(AUTO_MERGE, "Loop merges nothing", check)
            refused != null -> dependent(AUTO_MERGE, "loop run does not start", refused)
            unverified -> dependent(AUTO_MERGE, waits, check)
            // The engine delivers these with no approval, so no line may say that they wait.
            auto && attach ->
                off(
                    AUTO_MERGE,
                    "there is nothing to merge, Loop attaches each verified result to its issue with no approval, " +
                        "but for one with a file that the comment cannot hold",
                )
            auto && pullRequest == null ->
                dependent(
                    AUTO_MERGE,
                    "policy is auto with nothing to merge, so Loop hands over each verified result with no approval",
                    pull,
                )
            auto && merge == null && pull.state == PartState.OFF -> dependent(AUTO_MERGE, waits, pull)
            auto && merge == null ->
                off(
                    AUTO_MERGE,
                    "Loop opens the pull request of each verified result with no approval, and you merge it on GitHub",
                    "set merge with its ci under $PULL_REQUEST_KEY, and risk.reviewer and on_delivered.move_to under $DELIVERY",
                )
            blocker != null -> dependent(AUTO_MERGE, waits, blocker)
            !auto -> humanLine()
            missing.isNotEmpty() ->
                off(
                    AUTO_MERGE,
                    "guards.deny leaves out ${missing.listed { it.key }}, so $waits",
                    "add ${if (missing.size == 1) "it" else "them"} to kinds.code.verify.guards.deny",
                )
            risk.state == PartState.OFF -> dependent(AUTO_MERGE, waits, risk)
            approvals > 0 ->
                off(
                    AUTO_MERGE,
                    "the rules of $base on GitHub need $approvals ${if (approvals == 1) "approval" else "approvals"}, so $waits",
                    "set the required approvals of $base to 0 on GitHub",
                )
            pull.state == PartState.UNKNOWN -> PartLine(PartState.UNKNOWN, AUTO_MERGE, "it depends on the $PULL_REQUEST line")
            risk.state == PartState.UNKNOWN -> PartLine(PartState.UNKNOWN, AUTO_MERGE, "it depends on the $RISK line")
            // A merge with no run waits for the user, and no workflow file is here to start one.
            ci.state == PartState.UNKNOWN && ci.fix != null ->
                PartLine(PartState.UNKNOWN, AUTO_MERGE, "it depends on the $CI line")
            else -> {
                val judged =
                    delivery?.autoMerge?.judgmentCalls == JudgmentCallsMode.Wait && criteriaDeclared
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
        val run = kind?.let(::running).orEmpty()
        val init = "run loop init --force"
        val keys =
            "set policy: auto, auto_merge.enabled, risk.reviewer, on_delivered.move_to and pull_request.merge with its ci under $DELIVERY"
        return when {
            onlyBuilds(run) ->
                off(
                    AUTO_MERGE,
                    "the check runs no test, so each verified result waits for $APPROVE",
                    "add a test target, then ${if (facts.mac) "$init, which replaces WORKFLOW.md" else "a check that runs its tests"}",
                )
            run.none { it is CheckConfig.IosUiTest } && run.any { it is CheckConfig.Command && XCODEBUILD in it.run } ->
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
            return PartLine(PartState.UNKNOWN, RULES, "Loop opens no pull request", firstFix(first))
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

    /**
     * Loop-641: whether GitHub notifies the user of what Loop writes, null with no GitHub tracker. GitHub notifies nobody of
     * their own comments, so that needs a GitHub App. The merge does not depend on it, so no other line points here.
     */
    private fun notificationsLine(): PartLine? {
        val trackers = workflow.trackers.all.filter { it.kind == "github" }
        if (trackers.isEmpty()) return null
        val withToken = trackers.filter { it.provider[GitHubTrackerSettings.APP_CLIENT_ID] == null }
        val approvers = workflow.config.channel.approvers
        val ownToken = pullRequest != null && (pullRequest.tokenEnvName != null || pullRequest.tokenKeychainService != null)
        return when {
            withToken.isNotEmpty() -> {
                val who =
                    if (trackers.size == 1) {
                        "Loop posts with a token"
                    } else {
                        "the ${if (withToken.size == 1) "tracker" else "trackers"} ${withToken.listed { it.id }} " +
                            "${if (withToken.size == 1) "posts" else "post"} with a token"
                    }
                // From the file, since the settings are not there while the token is missing.
                val enterprise =
                    withToken.any { entry ->
                        (entry.provider["api_url"] as? ConfigValue.Str)?.value?.let(WorkflowGitHubApps::enterprise) ?: false
                    }
                off(
                    NOTIFICATIONS,
                    "$who, and GitHub does not notify you of comments from your own account",
                    if (enterprise) {
                        "make a GitHub App by hand, see docs/github-app.md"
                    } else {
                        "run loop github-app create, then write the lines that it prints"
                    },
                )
            }
            approvers == null ->
                off(
                    NOTIFICATIONS,
                    "channel.approvers is not set, so loop run does not start",
                    "list your GitHub login in channel.approvers",
                )
            ownToken ->
                off(
                    NOTIFICATIONS,
                    "the pull requests still come from the account of $PULL_REQUEST_KEY.token",
                    // The loader wants this token when the first tracker is of issue files.
                    "remove this token, so that they come from the GitHub App".takeIf {
                        workflow.trackers.all
                            .first()
                            .kind == "github"
                    },
                )
            else -> on(NOTIFICATIONS, "Loop posts as a GitHub App and mentions ${approvers.listed { "@$it" }}")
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
    ) = off(name, found, firstFix(first))

    /** The fix that points to the line [first], null for the pull request that an attached result does not have. */
    private fun firstFix(first: PartLine?): String? =
        if (attach && first === pull) null else "fix the ${first?.name ?: AUTO_MERGE} line first"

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

        /** The only line when reading the parts failed with [error]. */
        fun notRead(error: Exception) = PartLine(PartState.UNKNOWN, "All parts", "Loop could not read them, ${error.javaClass.simpleName}")

        private const val SANDBOX = "Sandbox"
        private const val CHECKS = "Checks"
        private const val CRITERIA = "Issue criteria"
        private const val GUARDS_PART = "Test guards"
        private const val PULL_REQUEST = "Pull request"
        private const val RISK = "Merge risk"
        private const val CI = "CI wait"
        private const val AUTO_MERGE = "Auto merge"
        private const val RULES = "Branch rules"
        private const val NOTIFICATIONS = "Notifications"

        private const val MAC_ONLY = "The sandbox is macOS only for now"
        private const val APPROVE = "loop approve <issue>"
        private const val COMMENTS = "channel.comments"
        private const val DELIVERY = "kinds.code.delivery"
        private const val XCODEBUILD = "xcodebuild"
        private const val BUILD_ONLY = "build-for-testing"
        private const val SHORT = 80
    }
}
