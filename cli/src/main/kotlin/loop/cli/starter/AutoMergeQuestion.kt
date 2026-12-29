package loop.cli.starter

import loop.cli.InitCommand
import loop.cli.StarterRunner
import loop.cli.StarterTracker
import loop.core.workflow.AutoMergeConfig

/** What `loop init` says about the sandbox on macOS, before its first question. Each line must stay true for the profiles. */
internal val SANDBOX_TEXT =
    listOf(
        "Loop runs a coding agent on this Mac with nobody to approve its commands, so it runs the agent in a macOS sandbox.",
        "In it, the agent and your checks change files only in a copy of the repository, in temporary folders and in folders " +
            "set aside for their tools.",
        "They cannot read your home folder, except the folders that they need. They reach only the agent's model service and " +
            "the hosts that ${InitCommand.WORKFLOW} lists. The agent can ask you to open another host.",
        "The sandbox is not a virtual machine: they can read files outside your home folder and reach servers that run on this Mac.",
        "Code that you merge and then run yourself runs outside the sandbox.",
    )

/** The permissions of the one fine grained token that the tracker and the pull requests share. */
internal fun tokenPermissions(tracker: StarterTracker): String =
    (if (tracker == StarterTracker.GITHUB) "Issues, " else "") + "Contents and Pull requests read and write, and Actions read"

/**
 * The question of `loop init` on auto merge (macOS only), with the text that the user reads before it: what Loop does, each
 * condition, the risk and the way back. Each sentence must stay true for the engine, see `AutoMerge` and `MergeRisk`.
 */
internal class AutoMergeQuestion(
    private val repo: String,
    private val base: String,
    private val tracker: StarterTracker,
    private val runner: StarterRunner,
    private val check: StarterCheck,
    private val tests: ProjectTests,
    private val workflows: ActionsWorkflows,
) {
    val question = "Let Loop merge low risk changes into $base by itself, yes or no"

    fun text(): List<String> =
        listOf(
            "Auto merge: Loop can merge into $base of $repo with nobody looking at the change.",
            "It does that only when all of this holds:",
        ) + conditions().map { "  - $it" } +
            listOf(
                "If your check or the command of a criterion fails, or a test is lost, the work goes back to the agent. Any other " +
                    "result waits for you, with the reason on the issue.",
                RISK + "a wrong change can pass all of this, above all when your tests are weak. A change with no new test can " +
                    "be rated low.",
                "A merge also starts what your repository runs on a push to $base, such as a deployment.",
                when (tracker) {
                    StarterTracker.GITHUB ->
                        "Anyone whose issues Loop accepts (owner, members, collaborators) can start such a merge once the issue " +
                            "has the label ready-for-agent."
                    StarterTracker.FILES ->
                        "Any issue file under ${InitCommand.ISSUES_DIR} can start such a merge once it has the label ready-for-agent."
                },
                "To turn it off later, set policy: human in ${InitCommand.WORKFLOW}.",
            )

    private fun conditions(): List<String> {
        val placeholder = if (!check.hasCheck) ", a placeholder that fails until you set it," else ","
        return listOf(
            "your check passes$placeholder and so does the command of each acceptance criterion",
            "no test was deleted, skipped or weakened, as far as Loop can read your tests (${testsFound()})",
            if (workflows.run) {
                "the GitHub Actions runs of the change pass"
            } else {
                // Not "no CI": an app or a workflow that an organization requires has no file here.
                "GitHub shows no failed check. Loop found no workflow file here that runs for a pull request, so mostly your " +
                    "check on this Mac judges the change"
            },
            protectedFiles(),
            "a second agent session (${runner.reviewer}) rates the risk as low",
        )
    }

    /** With a tool that no type knows, a build file that Loop does not know can change with nobody looking at it. */
    private fun protectedFiles(): String {
        val (example, unknown) =
            when {
                !check.custom -> "a build file" to ""
                check.typeFiles ->
                    "a build file that Loop knows" to
                        ". If your check reads other build files, a change to one can merge until you add it to extra_protected_paths"
                else ->
                    "a Makefile" to
                        ". Loop does not know the other build files of this project: a change to one can merge until you add it to " +
                        "extra_protected_paths"
            }
        return "no protected file changed, such as $example, and at most ${AutoMergeConfig.DEFAULT_MAX_DIFF_LINES} lines changed " +
            "outside tests and docs$unknown"
    }

    private fun testsFound(): String =
        tests.languages
            .map { language ->
                val count = if (language.stopped) "at least ${language.tests}" else "${language.tests}"
                "$count ${language.name} ${if (language.tests == 1) "test" else "tests"}"
            }.ifEmpty { listOf("none found, so each result waits for you until Loop can read some") }
            .joinedWith("and")

    companion object {
        /** After a yes, when Loop reads no test: `AutoMerge` then fails `no_lost_tests` on each result. */
        val HELD =
            listOf(
                "Loop found no test that it can read in this project, so it cannot tell when a change deletes one.",
                "Auto merge is held: each result waits for you until guards.deny is on in ${InitCommand.WORKFLOW}. The file says how.",
            )

        /**
         * The line on each guess of `loop init`, none when it made no guess: the other [types] of project in the folder,
         * which the check does not test, see [typesWithNoCheck], and a [guessedBase] that git has no record of as the default
         * branch of [remote]. After a guess, `--yes` is no yes, and no is the default answer of the question.
         */
        fun guesses(
            types: List<String>,
            guessedBase: String?,
            remote: String?,
            yes: Boolean,
        ): List<String> {
            val start = if (yes) "Auto merge is off: " else "The default answer is no: "
            val them = if (types.size == 1) "it" else "them"
            return listOfNotNull(
                (
                    "this folder also has ${types.map { "a $it project" }.joinedWith("and")}, and the check does not test $them. " +
                        "To turn auto merge on, run loop init --force, type a check command that also tests $them, and answer yes."
                ).takeIf { types.isNotEmpty() },
                guessedBase?.let {
                    "git has no record of the default branch of $remote, so Loop took $it by its name. " +
                        "To confirm the branch, run git remote set-head $remote --auto, then loop init --force."
                },
            ).map { start + it }
        }

        /** How the line on the risk starts. */
        const val RISK = "The risk: "

        /** After a yes, the line on the build files that Loop does not know, or none for a [check] whose tool it knows. */
        fun unknownFiles(check: StarterCheck): List<String> =
            when {
                !check.custom -> emptyList()
                check.typeFiles ->
                    listOf(
                        "If your check reads build files that Loop does not know, add them to extra_protected_paths in " +
                            "${InitCommand.WORKFLOW}. Until then, auto merge does not protect them.",
                    )
                else ->
                    listOf(
                        "Loop does not know the other build files of this project, so auto merge does not protect them. " +
                            "Add them, such as build.zig, to extra_protected_paths in ${InitCommand.WORKFLOW}.",
                    )
            }

        /**
         * What [line] answers, null at the end of the input. Return takes the yes that the prompt shows only when a person
         * [typed] it: a script that pipes empty lines read nothing.
         */
        fun answer(
            line: String?,
            typed: Boolean,
        ): AutoMergeAnswer =
            when (line?.lowercase()) {
                null -> AutoMergeAnswer.No("No answer, so auto merge stays off.")
                "" -> if (typed) AutoMergeAnswer.Yes else AutoMergeAnswer.No("No clear yes, so auto merge stays off.")
                "yes", "y" -> AutoMergeAnswer.Yes
                "no", "n" -> AutoMergeAnswer.No()
                else -> AutoMergeAnswer.Unclear
            }
    }
}

internal sealed interface AutoMergeAnswer {
    data object Yes : AutoMergeAnswer

    /** Auto merge stays off, for a [reason] to print when the user did not say so. */
    class No(
        val reason: String? = null,
    ) : AutoMergeAnswer

    data object Unclear : AutoMergeAnswer
}

/** The `delivery:` block that `loop init` writes on macOS, for each answer on auto merge. */
internal class DeliveryBlock(
    private val tracker: StarterTracker,
    private val runner: StarterRunner,
    private val check: StarterCheck,
    private val workflows: ActionsWorkflows,
    /** `owner/name`, or null with no GitHub remote. */
    private val repo: String?,
    private val base: String?,
    /** The name of the git remote of [repo]. */
    private val remote: String?,
    /** The reference to the token, null when Loop posts as a GitHub App, and the comment on where Loop reads it. */
    private val token: String?,
    private val tokenHelp: String,
) {
    /** The block of a yes: Loop merges. */
    fun auto(): String =
        """
        |      # auto: Loop merges by itself when every condition of auto merge holds and the risk is low. Else the result waits
        |      # for loop approve <issue>. You agreed to this in loop init. To turn it off, write policy: human. Loop then merges
        |      # only after loop approve <issue>.
        |      policy: auto
        |      auto_merge:
        |        enabled: true
        |        # A result waits for you when a criterion of its issue has no command. allow leaves it to the reviewer.
        |        judgment_calls: wait
        |        # A change to one of these waits for you, beside Loop's own list, which has .github/ and CLAUDE.md. Add each file
        |        # that decides what your build or your tests do.
        |
        """.trimMargin() + protectedPaths() +
            """
            |      risk:
            |        # The model that rates the risk of a merge, in a session of its own that only reads.
            |        reviewer: ${runner.reviewer}
            |
            """.trimMargin() + pullRequest(", and Loop merges into") + merge()

    /** The block of a no: each result waits, and with a GitHub remote the user merges the pull request there. */
    fun human(): String {
        if (repo == null) return "      # human: a verified result waits for loop approve <issue>.\n      policy: human\n"
        val again = "      # For auto merge, run loop init --force and answer yes.\n".takeIf { canAsk() }.orEmpty()
        val human = "# human: a verified result waits for loop approve <issue>. Loop then opens the pull request, and you merge it."
        return "      $human\n" + again + "      policy: human\n" + pullRequest()
    }

    /** Whether a new `loop init` in this project asks about auto merge. */
    private fun canAsk(): Boolean = base != null && check.noAutoMerge == null

    private fun protectedPaths(): String {
        val unknown =
            if (check.typeFiles) {
                "# If your check reads build files that Loop does not know, add each one."
            } else {
                "# Loop does not know the build tool of this project. Add each file that steers its build, such as build.zig."
            }
        return "        $unknown\n".takeIf { check.custom }.orEmpty() + "        extra_protected_paths:\n" +
            check.protectedPaths.joinToString("") { "          - ${yamlQuoted(it)}\n" }
    }

    private fun pullRequest(target: String = ""): String {
        val lines = mutableListOf("pull_request:", "  repo: $repo")
        // With the github tracker, its token has this comment.
        if (tracker == StarterTracker.FILES) {
            lines += "  # A fine grained token limited to this repository, with ${tokenPermissions(tracker)}."
            lines += "  # $tokenHelp"
        }
        if (token != null) lines += "  token: $token"
        if (base != null) {
            lines += "  # The branch the pull request targets$target."
            lines += "  base: ${yamlWord(base)}"
        } else {
            lines += "  # Loop could not tell which branch to target, and takes main. For another one, name it here."
            lines += "  #base: main"
        }
        // Without it, Loop looks for origin and does not start.
        if (remote != null && remote != "origin") {
            lines += "  # The git remote of this repository on GitHub."
            lines += "  remote: ${yamlWord(remote)}"
        }
        return lines.joinToString("") { "      $it\n" }
    }

    /** Never `ci: none`: it accepts a failed check of another service. */
    private fun merge(): String {
        val ci =
            if (workflows.run) {
                listOf(
                    "# The merge waits for the GitHub Actions runs of the change. A change that starts no run, as a paths filter can",
                    "# cause, waits for you after 5 minutes. If that is normal here, add ci_no_run: pass",
                    "ci: actions",
                )
            } else {
                listOf(
                    "# Loop found no workflow file that runs for a pull request, so a merge waits 5 minutes for a run, then goes on.",
                    "# It waits for you when git ignores a file there that Loop does not know, such as .env or dist/.",
                    "# When you add such a workflow, remove ci_no_run.",
                    "ci: actions",
                    "ci_no_run: pass",
                )
            }
        val method = listOf("# squash when the repository allows only squash merges.", "method: merge")
        return "        merge:\n" + (method + ci).joinToString("") { "          $it\n" } +
            "      on_delivered: { move_to: ${tracker.mergedState} }\n"
    }
}
