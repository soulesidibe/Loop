package loop.cli

import loop.api.IssueTextTrust
import loop.cli.starter.ActionsWorkflows
import loop.core.verify.TestCount
import loop.core.workflow.CheckConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.NamedTestLanguages
import loop.core.workflow.SandboxPreflight
import loop.core.workflow.TestLanguage
import loop.core.workflow.WorkflowFile
import loop.core.workflow.WorkspaceGitMode
import loop.tracker.github.BranchRules
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The line of each part of Loop, on or off, that ends `loop doctor` and `loop init`, for each state of a workflow file. */
class WorkflowPartsTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val deny = "[deleted_tests, added_skips, weaker_assertions]"

    private val criteria = "{ type: acceptance_commands }"

    private val placeholder = "{ type: command, run: \"echo 'set the check command' >&2; exit 1\" }"

    private val merge = "merge: { method: merge, ci: actions }"

    private val auto = "policy: auto\n      auto_merge: { enabled: true }\n      risk: { reviewer: claude-sonnet-5-5 }"

    private val ruled = BranchRules.Read(setOf("pull_request", "non_fast_forward", "deletion"))

    private fun ios(more: String = "") = "{ type: ios_ui_test, project: App.xcodeproj, scheme: App$more }"

    /** The parts of a workflow with these pieces: every part is on by default, on a Mac. */
    private fun parts(
        checks: List<String> = listOf("{ type: command, run: \"./gradlew check\" }", criteria),
        holdout: String? = null,
        guards: String? = deny,
        delivery: String = auto,
        pullRequest: String? = "repo: acme/widgets, token: \$PR_TOKEN, allow_classic_token: true, $merge",
        sandbox: String = "seatbelt",
        deliverable: Boolean = false,
        kinds: Boolean = true,
        trackers: String = "",
        mac: Boolean = true,
        counts: List<TestCount>? = listOf(count(TestLanguage.KOTLIN, 12)),
        unread: Boolean = false,
        remotes: Map<String, String>? = mapOf("origin" to "git@github.com:acme/widgets.git"),
        reviewer: ReviewerProblem? = null,
        workflows: ActionsWorkflows? = ActionsWorkflows(listOf("build.yml"), emptyList()),
        rules: BranchRules? = ruled,
        runnerSandbox: Boolean = true,
        /** The `provider` of a github tracker in place of the files one. */
        github: String? = null,
        edit: (WorkflowFile) -> WorkflowFile = { it },
    ): Map<String, String> {
        val block =
            buildString {
                appendLine("kinds:")
                appendLine("  code:")
                if (deliverable) appendLine("    deliverable: { files: [\"out/**\"] }")
                appendLine("    delivery:")
                appendLine("      $delivery")
                pullRequest?.let {
                    appendLine("      pull_request: { $it }")
                    if ("merge:" in it) appendLine("      on_delivered: { move_to: done }")
                }
                appendLine("    verify:")
                appendLine("      checks:${if (checks.isEmpty()) " []" else ""}")
                checks.forEach { appendLine("        - $it") }
                holdout?.let { appendLine("      holdout: [$it]") }
                guards?.let {
                    appendLine("      guards:")
                    appendLine("        protect: [WORKFLOW.md]")
                    if (it.isNotEmpty()) appendLine("        deny: $it")
                }
            }
        // A check that holds a resource needs its entry.
        val resources = if (checks.any { "ios-simulator" in it }) "resources:\n  - { kind: ios-simulator, id: sim }\n" else ""
        fixture.writeWorkflow(extra = if (kinds) trackers + resources + block else "", sandbox = sandbox, git = "clone")
        if (github != null) {
            val issues = "active_states: [open]\n  terminal_states: [closed]"
            val text =
                fixture.workflow.readText().replace(
                    "kind: files\n  active_states: [todo]",
                    "kind: github\n  provider: { $github }\n  $issues",
                )
            fixture.workflow.writeText(text.replace("move_to: done", "move_to: closed"))
        }
        val env = mapOf("LOOP_HOME" to fixture.loopHome.toString(), "HOME" to fixture.homeDir.toString(), "PATH" to "/usr/bin:/bin")
        val host = Host(env, launcherProperty = null, userHome = fixture.homeDir.toString())
        val workflow = edit(host.workflowLoader(deferSecrets = true).load(fixture.workflow).getOrThrow())
        val refusal = SandboxPreflight(if (mac) "Mac OS X" else "Linux") { runnerSandbox }.refusal(workflow)
        val facts = PartsFacts(mac, counts, unread, refusal, remotes, reviewer, workflows, rules)
        return WorkflowParts(workflow, facts).lines().associate { it.name to it.render() }
    }

    private fun count(
        language: TestLanguage,
        tests: Int,
        stopped: Boolean = false,
    ) = TestCount(
        language = language,
        files = 3,
        filesRead = 3,
        tests = tests,
        stoppedAfter = if (stopped) kotlin.time.Duration.parse("5s") else null,
    )

    private fun Map<String, String>.states(): Map<String, String> = mapValues { it.value.substringBefore(' ') }

    @Test
    fun `each part of a complete workflow is on, in the order of the work`() {
        assertEquals(
            listOf(
                "on       Issues: the issue files under ${fixture.issuesDir}, with the label ready-for-agent",
                "on       Sandbox: the agents and the checks run in the macOS sandbox",
                "on       Checks: ./gradlew check",
                "on       Issue criteria: Loop runs the command of each criterion that has one, and lists the others for you",
                "on       Test guards: a lost, skipped or weakened test is refused when Loop can read the change, 12 kotlin tests found",
                "on       Pull request: Loop opens it on acme/widgets, into main",
                "on       Merge risk: claude-sonnet-5-5 rates each change before an auto merge",
                "on       CI wait: a merge waits for the GitHub Actions runs, build.yml here",
                "on       Auto merge: Loop merges a low risk change into main by itself, any other result waits for loop approve <issue>",
                "on       Branch rules: main needs a pull request, and refuses a force push and a deletion",
            ),
            parts().values.toList(),
        )
    }

    // Notifications (Loop-641).

    private val app = "app_client_id: Iv23liExample, app_private_key: \$LOOP_GITHUB_APP_KEY"

    private val withToken = "token: \$GITHUB_TOKEN, allow_classic_token: true"

    private fun notifications(
        credential: String?,
        /** The trackers after the first, by id. */
        vararg more: Pair<String, String>,
        approvers: String? = "[alice, bob]",
        pullRequest: String = "repo: acme/widgets, $merge",
    ): String {
        val entries =
            more.joinToString("") { (id, provider) ->
                "  - { id: $id, kind: github, provider: { repo: acme/$id, $provider }, " +
                    "active_states: [open], terminal_states: [closed], required_labels: [ready-for-agent] }\n"
            }
        val trackers = if (more.isEmpty()) "" else "trackers:\n$entries"
        val channel = approvers?.let { "channel:\n  approvers: $it\n" }.orEmpty()
        val github = credential?.let { "repo: acme/widgets, $it" }
        return parts(trackers = trackers + channel, pullRequest = pullRequest, github = github).getValue("Notifications")
    }

    @Test
    fun `Loop-641 the notifications are on when every GitHub tracker posts as a GitHub App`() {
        assertEquals("on       Notifications: Loop posts as a GitHub App and mentions @alice and @bob", notifications(app))
        assertTrue(notifications(app, "tools" to app).startsWith("on "))
        // The last line, after the parts of the work.
        val names = parts(trackers = "channel:\n  approvers: [alice]\n", github = "repo: acme/widgets, $app").keys.toList()
        assertEquals(parts().keys.toList() + "Notifications", names)
    }

    @Test
    fun `Loop-641 the notifications are off with a token, with the trackers that use one`() {
        assertEquals(
            "off      Notifications: Loop posts with a token, and GitHub does not notify you of comments from your own account. " +
                "Fix: run loop github-app create, then write the lines that it prints.",
            notifications(withToken),
        )
        assertContains(notifications(app, "tools" to withToken), "off      Notifications: the tracker tools posts with a token")
        assertContains(notifications(withToken, "tools" to withToken), "the trackers default and tools post with a token")
        assertContains(
            notifications("$withToken, api_url: \"https://ghe.example.com/api/v3\""),
            "Fix: make a GitHub App by hand, see docs/github-app.md.",
        )
    }

    @Test
    fun `Loop-641 the notifications are off when the pull requests have a token of their own, or nobody is named`() {
        val own = "repo: acme/widgets, token: \$PR_TOKEN, allow_classic_token: true, $merge"
        val off = "off      Notifications: the pull requests still come from the account of kinds.code.delivery.pull_request.token"

        assertEquals("$off. Fix: remove this token, so that they come from the GitHub App.", notifications(app, pullRequest = own))
        // With the files tracker first, the pull request needs its token.
        assertEquals(off, notifications(null, "tools" to app, pullRequest = own.removeSuffix(", $merge")))
        assertContains(notifications(app, approvers = null), "channel.approvers is not set, so loop run does not start")
    }

    @Test
    fun `Loop-641 a files tracker alone has no notifications line`() {
        assertEquals(null, parts()["Notifications"])
    }

    // Sandbox.

    @Test
    fun `with no sandbox the line says what the agents can do, with the key on macOS and no fix elsewhere`() {
        val open = "off      Sandbox: sandbox.kind is none, so the agents and the checks run with the access of your user"

        assertEquals("$open. Fix: set sandbox.kind: seatbelt.", parts(sandbox = "none")["Sandbox"])
        assertEquals("$open. The sandbox is macOS only for now", parts(sandbox = "none", mac = false)["Sandbox"])
        // No condition of the engine needs the sandbox.
        assertEquals("on", parts(sandbox = "none").states()["Auto merge"])
    }

    @Test
    fun `with no sandbox and an unconfined simulator, the one fix covers both`() {
        assertContains(
            parts(sandbox = "none", checks = listOf(ios(", sandbox_mode: unconfined"))).getValue("Sandbox"),
            "Fix: set sandbox.kind: seatbelt, and set sandbox_mode: sandboxed on the ios_ui_test check.",
        )
    }

    @Test
    fun `an unconfined iOS test turns the sandbox off, and auto merge points to it`() {
        val lines = parts(checks = listOf(ios(", sandbox_mode: unconfined")))

        assertEquals(
            "off      Sandbox: the iOS tests run on a simulator outside the sandbox. " +
                "Fix: set sandbox_mode: sandboxed on the ios_ui_test check.",
            lines["Sandbox"],
        )
        assertEquals("on", lines.states()["Checks"])
        assertEquals("off      Auto merge: each result waits for you. Fix: fix the Sandbox line first.", lines["Auto merge"])
    }

    @Test
    fun `a command on an iOS simulator turns the sandbox off with a fix of its own`() {
        val lines = parts(checks = listOf("{ type: command, run: \"make ui\", resource: ios-simulator }"))

        assertEquals(
            "off      Sandbox: the check make ui uses an iOS simulator outside the sandbox. " +
                "Fix: replace the check make ui with an ios_ui_test check.",
            lines["Sandbox"],
        )
        assertEquals("off", lines.states()["Auto merge"])
    }

    @Test
    fun `a sandbox that loop run refuses is off with what to change, and auto merge points to it`() {
        val stopped = "off      Auto merge: loop run does not start. Fix: fix the Sandbox line first."
        val hooks = parts(edit = { it.copy(workspaceGit = WorkspaceGitMode.Hooks) })
        assertEquals(
            "off      Sandbox: loop run does not start, sandbox.kind is seatbelt, and workspace.git is hooks, whose workspaces keep " +
                "their git folder in the project. Fix: a sandbox needs workspace.git: clone.",
            hooks["Sandbox"],
        )
        assertEquals(stopped, hooks["Auto merge"])

        val runner = parts(runnerSandbox = false)
        assertContains(
            runner.getValue("Sandbox"),
            "runner cannot run in the sandbox. Fix: use a runner that can, or sandbox: { kind: none }.",
        )
        assertEquals(stopped, runner["Auto merge"])

        val linux = parts(mac = false, reviewer = ReviewerProblem("no sandbox", "fix the runner line first", known = false))
        assertEquals(
            "off      Sandbox: sandbox.kind is seatbelt, so loop run does not start. The sandbox is macOS only for now. " +
                "Fix: set sandbox.kind: none, with which the agents and the checks have the access of your user.",
            linux["Sandbox"],
        )
        assertEquals(stopped, linux["Auto merge"])
        val comments = { file: WorkflowFile -> file.copy(config = file.config.copy(channel = file.config.channel.copy(comments = true))) }
        assertContains(parts(mac = false, edit = comments).getValue("Sandbox"), "Fix: set channel.comments: false and sandbox.kind: none,")
        assertContains(
            parts(sandbox = "none", edit = comments).getValue("Sandbox"),
            "loop run refuses this with channel.comments on. Fix: ",
        )
    }

    // Checks.

    @Test
    fun `the placeholder is no check, and auto merge points to it`() {
        val lines = parts(checks = listOf(placeholder))

        assertEquals(
            "off      Checks: the check is a placeholder that fails. Fix: set the check command in kinds.code.verify.checks.",
            lines["Checks"],
        )
        assertEquals("off      Auto merge: each result waits for you. Fix: fix the Checks line first.", lines["Auto merge"])
    }

    @Test
    fun `no check that runs something is off, and stops an auto merge only when the engine verifies nothing`() {
        val off = "off      Checks: no check builds or tests the project. Fix: add the check command to kinds.code.verify.checks."
        val none = parts(checks = emptyList())
        val guardsAlone = parts(checks = listOf("{ type: diff_policy }"))

        assertEquals(off, none["Checks"])
        assertEquals("off      Auto merge: each result waits for you. Fix: fix the Checks line first.", none["Auto merge"])
        // The engine takes diff_policy alone as proof, and merges.
        assertEquals(off, guardsAlone["Checks"])
        assertEquals("on", guardsAlone.states()["Auto merge"])
    }

    @Test
    fun `holdout checks alone are named, without their content`() {
        val lines = parts(checks = listOf("{ type: diff_policy }"), holdout = "{ type: command, run: \"make secret\" }")

        assertEquals("on       Checks: only the holdout checks", lines["Checks"])
        assertEquals("on", lines.states()["Auto merge"])
    }

    @Test
    fun `more checks are counted, and the commands of the criteria are named`() {
        val checks = listOf("{ type: command, run: \"make\" }", "{ type: command, run: \"make test\" }", "{ type: acceptance_commands }")

        assertEquals("on       Checks: make, and 1 more check", parts(checks = checks)["Checks"])
        assertEquals(
            "on       Checks: only the command of each acceptance criterion",
            parts(checks = checks.takeLast(1))["Checks"],
        )
    }

    // Issue criteria.

    @Test
    fun `the commands of the criteria that loop run refuses are no check, and auto merge points to their line`() {
        val open = gitHub("gh" to "OWNER, CONTRIBUTOR")
        val stopped = "off      Auto merge: loop run does not start. Fix: fix the Issue criteria line first."
        // With no merge, since its terminal state differs for each tracker.
        val request = "repo: acme/widgets, token: \$PR_TOKEN"
        val alone = parts(checks = listOf(criteria), trackers = open, pullRequest = request)

        assertEquals(
            "off      Checks: the only check is the command of each acceptance criterion, and Loop runs none from these issues. " +
                "Fix: fix the Issue criteria line first.",
            alone["Checks"],
        )
        assertEquals(stopped, alone["Auto merge"])

        val more = parts(trackers = open, pullRequest = request)
        assertEquals("on       Checks: ./gradlew check", more["Checks"])
        assertEquals(stopped, more["Auto merge"])
        // Another kind can declare the check too.
        val docs = { file: WorkflowFile ->
            val kinds = file.config.kinds!!
            val other = kinds.code.copy(checks = listOf(CheckConfig.AcceptanceCommands(1_000)))
            file.copy(config = file.config.copy(kinds = KindsConfig(kinds.named + ("docs" to other))))
        }
        val shell = "{ type: command, run: make }"
        val elsewhere = parts(checks = listOf(shell), trackers = open, pullRequest = request, edit = docs)
        assertEquals("off      Auto merge: loop run does not start. Fix: fix the workflow line first.", elsewhere["Auto merge"])
        // Without the check there is nothing to refuse.
        val none = parts(checks = listOf("{ type: command, run: make }"), trackers = open, pullRequest = request)
        assertContains(none.getValue("Auto merge"), "Loop opens the pull request of each verified result")
    }

    /** GitHub trackers next to the files one, each by its id with the associations that it trusts. */
    private fun gitHub(vararg trackers: Pair<String, String>) =
        "trackers:\n" +
            trackers.joinToString("") { (id, associations) ->
                "  - id: $id\n    kind: github\n    provider:\n      repo: acme/$id\n      token: \$GH_TOKEN\n" +
                    "      trusted_associations: [$associations]\n"
            }

    /** The line of the criteria without a merge, since the terminal states of the two tracker kinds differ. */
    private fun criteriaLine(
        trackers: String,
        vararg checks: String,
    ) = parts(checks.toList(), delivery = "policy: human", pullRequest = null, trackers = trackers).getValue("Issue criteria")

    @Test
    fun `without the check of the criteria the line has the check to add, and auto merge stays on`() {
        val lines = parts(checks = listOf("{ type: command, run: make }"))

        assertEquals(
            "off      Issue criteria: Loop does not check the acceptance criteria of an issue. " +
                "Fix: add { type: acceptance_commands } to kinds.code.verify.checks.",
            lines["Issue criteria"],
        )
        assertEquals("on", lines.states()["Auto merge"])
    }

    @Test
    fun `a tracker with untrusted issue text turns the criteria off, and the fix comes before the check`() {
        val head =
            "off      Issue criteria: tracker gh trusts CONTRIBUTOR, so Loop runs no command from its issues. " +
                "Fix: use only OWNER, MEMBER or COLLABORATOR in trackers[0].provider.trusted_associations, "
        val contributors = gitHub("gh" to "OWNER, CONTRIBUTOR")

        assertEquals("${head}then restart loop run.", criteriaLine(contributors, criteria))
        assertEquals(
            "${head}add { type: acceptance_commands } to kinds.code.verify.checks, then restart loop run.",
            criteriaLine(contributors, "{ type: command, run: make }"),
        )
        // The file with the fix applied.
        assertEquals(
            "on       Issue criteria: Loop runs the command of each criterion that has one, and lists the others for you",
            criteriaLine(gitHub("gh" to "OWNER, MEMBER, COLLABORATOR"), criteria),
        )
    }

    @Test
    fun `each tracker with untrusted issue text is named, since one of them stops the check`() {
        assertEquals(
            "off      Issue criteria: tracker gh trusts CONTRIBUTOR and tracker gh2 trusts NONE, so Loop runs no command from " +
                "their issues. Fix: use only OWNER, MEMBER or COLLABORATOR in trackers[0].provider.trusted_associations and " +
                "trackers[2].provider.trusted_associations, then restart loop run.",
            criteriaLine(gitHub("gh" to "OWNER, CONTRIBUTOR", "ok" to "OWNER", "gh2" to "NONE"), criteria),
        )
    }

    @Test
    fun `the fix names the key of the primary tracker, whose id is not in the file`() {
        val untrusted = IssueTextTrust.Untrusted("trusts CONTRIBUTOR")

        assertContains(
            parts(edit = { it.copy(trackerKind = "github", trackerIssueTextTrust = untrusted) }).getValue("Issue criteria"),
            "Fix: use only OWNER, MEMBER or COLLABORATOR in tracker.provider.trusted_associations, then restart loop run.",
        )
    }

    @Test
    fun `a tracker of another kind that does not declare its trust has no trust to change, also next to a GitHub one`() {
        val undeclared = { file: WorkflowFile -> file.copy(trackerIssueTextTrust = IssueTextTrust.UNDECLARED) }
        val lines = parts(edit = undeclared)
        val command = listOf("{ type: command, run: make }")
        val both =
            parts(command, delivery = "policy: human", pullRequest = null, trackers = gitHub("gh" to "CONTRIBUTOR"), edit = undeclared)

        assertEquals(
            "off      Issue criteria: tracker default does not declare its issue text trusted, so Loop runs no command from its issues. " +
                "Fix: take acceptance_commands out of kinds.code.verify.checks.",
            lines["Issue criteria"],
        )
        assertTrue(both.getValue("Issue criteria").endsWith("and tracker gh trusts CONTRIBUTOR, so Loop runs no command from their issues"))
    }

    @Test
    fun `a placeholder check stops the criteria too, and their line points to it`() {
        assertEquals(
            "off      Issue criteria: Loop verifies no result. Fix: fix the Checks line first.",
            parts(checks = listOf("{ type: diff_policy }", placeholder, criteria))["Issue criteria"],
        )
    }

    // iOS.

    @Test
    fun `a sandboxed iOS test has each part on`() {
        val lines = parts(checks = listOf(ios(), criteria))

        assertEquals("on       Checks: the iOS tests of the scheme App", lines["Checks"])
        assertEquals(setOf("on"), lines.states().values.toSet())
    }

    @Test
    fun `an iOS check of some tests says that the others are not run, and names its test plan`() {
        val lines = parts(checks = listOf(ios(", only_testing: [AppTests]")))

        assertEquals(
            "on       Checks: the iOS tests AppTests of the scheme App. The other tests are not run",
            lines["Checks"],
        )
        assertEquals(
            "on       Checks: the iOS tests of the test plan Smoke of the scheme App",
            parts(checks = listOf(ios(", test_plan: Smoke")))["Checks"],
        )
        assertEquals(
            "on       Checks: the iOS tests AppTests of the test plan Smoke of the scheme App. The other tests are not run",
            parts(checks = listOf(ios(", test_plan: Smoke, only_testing: [AppTests]")))["Checks"],
        )
        assertEquals("on", lines.states()["Auto merge"])
    }

    @Test
    fun `an iOS check that only builds says so, with no auto merge`() {
        val build = listOf("{ type: command, run: \"xcodebuild build-for-testing -project App.xcodeproj -scheme App\" }")
        val lines = parts(checks = build, delivery = "policy: human", pullRequest = "repo: acme/widgets, token: \$PR_TOKEN")

        assertEquals("on       Checks: builds the app, runs no test", lines["Checks"])
        assertEquals(
            "off      Auto merge: the check runs no test, so each verified result waits for loop approve <issue>. " +
                "Fix: add a test target, then run loop init --force, which replaces WORKFLOW.md.",
            lines["Auto merge"],
        )
    }

    @Test
    fun `an iOS check that only builds beside an iOS test check does not say that no test runs`() {
        val build = "{ type: command, run: \"env CFFIXED_USER_HOME=x xcodebuild build-for-testing -scheme App\" }"
        val request = "repo: acme/widgets, token: \$PR_TOKEN"
        val both = parts(checks = listOf(ios(), build), delivery = "policy: human", pullRequest = request)

        assertEquals("on       Checks: the iOS tests of the scheme App, and 1 more check", both["Checks"])
        assertContains(both.getValue("Auto merge"), "off      Auto merge: policy is human, so each verified result waits")
        assertFalse("in place of the xcodebuild command" in both.getValue("Auto merge"))

        assertEquals("on       Checks: builds the app, runs no test", parts(checks = listOf(build))["Checks"])
        val linux = parts(checks = listOf(build), delivery = "policy: human", pullRequest = request, mac = false, sandbox = "none")
        assertContains(linux.getValue("Auto merge"), "Fix: add a test target, then a check that runs its tests.")
    }

    @Test
    fun `a typed xcodebuild command gets no advice to turn auto merge on as it is`() {
        val test = listOf("{ type: command, run: \"xcodebuild test -scheme App\" }")
        val lines = parts(checks = test, delivery = "policy: human", pullRequest = "repo: acme/widgets, token: \$PR_TOKEN")

        assertContains(lines.getValue("Auto merge"), "Fix: use an ios_ui_test check in place of the xcodebuild command")
    }

    // Test guards.

    @Test
    fun `guards with no deny list are off, and auto merge points to them`() {
        for (guards in listOf("", null)) {
            val lines = parts(guards = guards)
            assertEquals(
                "off      Test guards: guards.deny is not set, so Loop does not see a lost test. Fix: set kinds.code.verify.guards.deny, " +
                    "and name the language of your tests in guards.languages.",
                lines["Test guards"],
            )
            assertEquals("off      Auto merge: each result waits for you. Fix: fix the Test guards line first.", lines["Auto merge"])
        }
    }

    @Test
    fun `guards that find no test are off, which no condition of an auto merge reads`() {
        val lines = parts(counts = listOf(count(TestLanguage.KOTLIN, 0), count(TestLanguage.SWIFT, 0)))

        assertEquals(
            "off      Test guards: Loop finds no test that it can read. Fix: name the language of your tests in " +
                "kinds.code.verify.guards.languages.",
            lines["Test guards"],
        )
        assertEquals("on", lines.states()["Auto merge"])
    }

    @Test
    fun `guards whose tests were not counted, or not all, are never off`() {
        assertEquals("unknown", parts(counts = null).states()["Test guards"])
        assertEquals("unknown", parts(counts = listOf(count(TestLanguage.KOTLIN, 0, stopped = true))).states()["Test guards"])
        assertContains(
            parts(counts = listOf(count(TestLanguage.KOTLIN, 7, stopped = true)))["Test guards"]!!,
            "at least 7 kotlin tests found",
        )
    }

    @Test
    fun `the languages are named, with those that the guards do not read`() {
        val python = NamedTestLanguages.ALL.first { it.name == "python" }

        assertEquals(
            "on       Test guards: a lost, skipped or weakened test is refused when Loop can read the change, " +
                "1 kotlin test and 2 python tests found. Other tests are not read, see the guards line",
            parts(counts = listOf(count(TestLanguage.KOTLIN, 1), count(python, 2)), unread = true)["Test guards"],
        )
    }

    @Test
    fun `a deny list with a missing guard is on, but stops an auto merge`() {
        val lines = parts(guards = "[deleted_tests]")

        assertEquals("on       Test guards: only deleted_tests is refused, 12 kotlin tests found", lines["Test guards"])
        assertEquals(
            "off      Auto merge: guards.deny leaves out added_skips and weaker_assertions, so each result waits for you. " +
                "Fix: add them to kinds.code.verify.guards.deny.",
            lines["Auto merge"],
        )
    }

    // Pull request.

    @Test
    fun `with no pull request the parts after it point to it`() {
        val lines = parts(pullRequest = null, delivery = "policy: human", remotes = emptyMap(), rules = null)

        assertEquals(
            "off      Pull request: this repository has no GitHub remote. " +
                "Fix: add a GitHub remote, then run loop init --force, which replaces WORKFLOW.md.",
            lines["Pull request"],
        )
        assertEquals("off      Merge risk: only an auto merge needs it. Fix: fix the Pull request line first.", lines["Merge risk"])
        assertEquals("off      CI wait: Loop opens no pull request. Fix: fix the Pull request line first.", lines["CI wait"])
        assertEquals("off      Auto merge: each result waits for you. Fix: fix the Pull request line first.", lines["Auto merge"])
        assertEquals("unknown  Branch rules: Loop opens no pull request. Fix: fix the Pull request line first.", lines["Branch rules"])
    }

    @Test
    fun `a GitHub remote with no pull request, or a git that cannot tell, asks for the key alone`() {
        for (remotes in listOf(mapOf("origin" to "https://github.com/acme/widgets"), null)) {
            val line = parts(pullRequest = null, delivery = "policy: human", remotes = remotes)["Pull request"]
            assertEquals(
                "off      Pull request: kinds.code.delivery.pull_request is not set. " +
                    "Fix: run loop init --force, which replaces WORKFLOW.md, or set this key.",
                line,
            )
        }
        val linux = parts(pullRequest = null, delivery = "policy: human", mac = false, sandbox = "none")["Pull request"]
        assertContains(linux!!, "Fix: set this key.")
    }

    @Test
    fun `a pull request whose git remote is missing is off, and a git that cannot tell never says so`() {
        assertEquals(
            "off      Pull request: this repository has no git remote origin. Fix: add it, or name yours in " +
                "kinds.code.delivery.pull_request.remote.",
            parts(remotes = mapOf("upstream" to "https://github.com/acme/widgets"))["Pull request"],
        )
        val unknown = parts(remotes = null)
        assertEquals("unknown  Pull request: git cannot list the remotes of this folder", unknown["Pull request"])
        assertEquals("unknown  Auto merge: it depends on the Pull request line", unknown["Auto merge"])
    }

    @Test
    fun `a base that is no branch name is off, on one line whatever it holds`() {
        val forged = parts(pullRequest = "repo: acme/widgets, token: \$PR_TOKEN, base: \"main\\non       Auto merge: x\\e[2J\", $merge")

        assertContains(forged.getValue("Pull request"), "is not a branch name. Fix: set kinds.code.delivery.pull_request.base")
        assertContains(forged.getValue("Auto merge"), "Fix: fix the Pull request line first.")
        for (line in forged.values) assertFalse(line.any { it.isISOControl() }, line)
    }

    @Test
    fun `under policy auto with no pull request nothing waits, and the line says so`() {
        for (checks in listOf(listOf("{ type: command, run: make }"), listOf(ios(", sandbox_mode: unconfined")))) {
            assertEquals(
                "off      Auto merge: policy is auto with nothing to merge, so Loop hands over each verified result with no approval. " +
                    "Fix: fix the Pull request line first.",
                parts(pullRequest = null, checks = checks)["Auto merge"],
            )
        }
    }

    @Test
    fun `an attached result under policy auto waits for nobody either`() {
        val attach = "policy: auto\n      attach: true\n      attach_auto: { enabled: true }"

        val lines = parts(pullRequest = null, delivery = attach, deliverable = true)
        assertEquals(
            "off      Auto merge: there is nothing to merge, Loop attaches each verified result to its issue with no approval, " +
                "but for one with a file that the comment cannot hold",
            lines["Auto merge"],
        )
        val waits = parts(pullRequest = null, delivery = "policy: human\n      attach: true", deliverable = true)
        assertEquals("off      Auto merge: each result waits for you", waits["Auto merge"])
        // The loader refuses a pull request beside attach, so no line asks for one.
        for (part in listOf(lines, waits)) {
            assertEquals("off      Pull request: Loop attaches the result to its issue in place of a pull request", part["Pull request"])
            assertFalse(part.values.any { "Pull request line" in it }, part.toString())
        }
    }

    @Test
    fun `policy auto with a pull request that cannot open points to it`() {
        val lines = parts(pullRequest = "repo: acme/widgets, token: \$PR_TOKEN, base: my branch")

        assertEquals("off      Auto merge: each result waits for you. Fix: fix the Pull request line first.", lines["Auto merge"])
    }

    @Test
    fun `a line is redacted before its line endings go`() {
        val line = PartLine(PartState.ON, "Checks", "run KEY\nBODY")

        assertEquals("on       Checks: run [hidden]", line.render { it.replace("KEY\nBODY", "[hidden]") })
    }

    // Merge risk and auto merge.

    @Test
    fun `a reviewer that cannot run stops the auto merge`() {
        val lines = parts(reviewer = ReviewerProblem("its command claude cannot be found", "install Claude Code"))

        assertEquals("off      Merge risk: its command claude cannot be found. Fix: install Claude Code.", lines["Merge risk"])
        assertEquals("off      Auto merge: each result waits for you. Fix: fix the Merge risk line first.", lines["Auto merge"])
    }

    @Test
    fun `policy human turns off the parts of an auto merge, with the way to turn it on`() {
        val pullRequest = "repo: acme/widgets, token: \$PR_TOKEN"
        val lines = parts(delivery = "policy: human", pullRequest = pullRequest)

        val held =
            "off      Auto merge: policy is human, so each verified result waits for loop approve <issue>, and you merge it on GitHub"
        val keys =
            "policy: auto, auto_merge.enabled, risk.reviewer, on_delivered.move_to and pull_request.merge with its ci " +
                "under kinds.code.delivery"
        assertEquals("$held. Fix: run loop init --force and answer yes, which replaces WORKFLOW.md, or set $keys.", lines["Auto merge"])
        assertEquals("off", lines.states()["Merge risk"])
        assertEquals("off      CI wait: Loop does not merge the pull request. Fix: fix the Auto merge line first.", lines["CI wait"])
        assertEquals("on", lines.states()["Pull request"])
        assertEquals(
            "$held. Fix: set $keys.",
            parts(delivery = "policy: human", pullRequest = pullRequest, mac = false, sandbox = "none")["Auto merge"],
        )
    }

    @Test
    fun `policy human with a merge says that Loop merges after the approval, and its CI wait is on`() {
        val lines = parts(delivery = "policy: human")

        assertContains(lines.getValue("Auto merge"), "policy is human, so Loop merges only after loop approve <issue>")
        assertEquals("on", lines.states()["CI wait"])
    }

    @Test
    fun `policy auto with no merge opens the pull request alone`() {
        val lines = parts(pullRequest = "repo: acme/widgets, token: \$PR_TOKEN")

        assertEquals(
            "off      Auto merge: Loop opens the pull request of each verified result with no approval, and you merge it on GitHub. " +
                "Fix: set merge with its ci under kinds.code.delivery.pull_request, and risk.reviewer and on_delivered.move_to " +
                "under kinds.code.delivery.",
            lines["Auto merge"],
        )
    }

    @Test
    fun `with judgment calls that wait, the line says that a criterion with no command waits`() {
        val waits = auto.replace("enabled: true", "enabled: true, judgment_calls: wait")
        val checks = listOf("{ type: command, run: \"make\" }", "{ type: acceptance_commands }")

        assertEquals(
            "on       Auto merge: Loop merges a low risk change into main by itself, any other result waits for loop approve <issue>, " +
                "also one with a criterion that has no command",
            parts(delivery = waits, checks = checks)["Auto merge"],
        )
    }

    @Test
    fun `a language with no test pattern counts by its files, and a file that cannot be read is no missing test`() {
        val whole = TestLanguage("notebooks", listOf("**/*.ipynb"), test = null, skip = "skip", assertion = null)
        assertEquals(
            "on       Test guards: a lost, skipped or weakened test is refused when Loop can read the change, " +
                "3 notebooks files with no test pattern found",
            parts(counts = listOf(count(TestLanguage.KOTLIN, 0), count(whole, 0)))["Test guards"],
        )

        // Only deleted_tests refuses a lost file.
        assertContains(
            parts(guards = "[added_skips]", counts = listOf(count(whole, 0))).getValue("Test guards"),
            "off      Test guards: Loop finds no test that it can read",
        )

        val unreadable = count(TestLanguage.KOTLIN, 0).copy(filesRead = 0, unread = listOf("a.kt", "b.kt", "c.kt"))
        assertEquals(
            "unknown  Test guards: the tests are not all counted, see the guards line",
            parts(counts = listOf(unreadable))["Test guards"],
        )
        val some = count(TestLanguage.KOTLIN, 5).copy(filesRead = 2, unread = listOf("a.kt"))
        assertContains(parts(counts = listOf(some)).getValue("Test guards"), "at least 5 kotlin tests found")
    }

    @Test
    fun `guards with an empty list of checks do not run, and the line does not say that they are not set`() {
        val lines = parts(checks = emptyList(), holdout = "{ type: command, run: \"make secret\" }")

        assertEquals(
            "off      Test guards: kinds.code.verify.checks is empty, so Loop does not run the guards. " +
                "Fix: add a check to kinds.code.verify.checks.",
            lines["Test guards"],
        )
    }

    @Test
    fun `with no merge set, the lines of a merge point to auto merge and not to guards that it does not read yet`() {
        val lines = parts(guards = "", pullRequest = "repo: acme/widgets, token: \$PR_TOKEN")

        assertContains(lines.getValue("Auto merge"), "Fix: set merge with its ci under kinds.code.delivery.pull_request")
        assertContains(lines.getValue("Merge risk"), "Fix: fix the Auto merge line first.")
        assertContains(lines.getValue("CI wait"), "Fix: fix the Auto merge line first.")
    }

    // CI wait.

    @Test
    fun `outside a git repository the line does not blame the branch`() {
        val lines = parts(pullRequest = mergeWith("ci: actions, ci_no_run: pass"), workflows = null, remotes = null)

        assertEquals("unknown  CI wait: git cannot read this folder, so Loop cannot tell which workflow runs", lines["CI wait"])
    }

    private fun mergeWith(ci: String) = "repo: acme/widgets, token: \$PR_TOKEN, merge: { method: merge, $ci }"

    private val noWorkflow = ActionsWorkflows(emptyList(), emptyList())

    @Test
    fun `ci none waits for nothing, and does not stop an auto merge`() {
        val lines = parts(pullRequest = mergeWith("ci: none"), workflows = noWorkflow)

        assertEquals(
            "off      CI wait: ci is none, so a merge waits for no run. " +
                "Fix: add a GitHub Actions workflow for pull requests, then set ci: actions.",
            lines["CI wait"],
        )
        assertEquals("on", lines.states()["Auto merge"])
        assertEquals(
            "off      CI wait: ci is none, so a merge waits for no run. Fix: set ci: actions.",
            parts(pullRequest = mergeWith("ci: none"))["CI wait"],
        )
    }

    @Test
    fun `ci_no_run pass with no workflow is off, and with one it is on`() {
        val pass = mergeWith("ci: actions, ci_no_run: pass")
        val lines = parts(pullRequest = pass, workflows = noWorkflow)

        assertEquals(
            "off      CI wait: Loop finds no workflow file that runs for a pull request, so a merge goes on when no run starts, " +
                "unless the workspace holds an unknown file that git ignores. " +
                "Fix: add a GitHub Actions workflow for pull requests, then remove ci_no_run.",
            lines["CI wait"],
        )
        assertEquals("on", lines.states()["Auto merge"])
        assertEquals("on", parts(pullRequest = pass).states()["CI wait"])
    }

    @Test
    fun `with no workflow file and no ci_no_run, a merge waits for a run that Loop cannot promise`() {
        val lines = parts(workflows = noWorkflow)

        assertEquals(
            "unknown  CI wait: Loop finds no workflow file that runs for a pull request, and a merge with no run waits for you. " +
                "Fix: add a GitHub Actions workflow for pull requests, or set ci_no_run: pass.",
            lines["CI wait"],
        )
        assertEquals("unknown  Auto merge: it depends on the CI wait line", lines["Auto merge"])
    }

    @Test
    fun `workflow files that Loop could not read here give no false off`() {
        val line = parts(pullRequest = mergeWith("ci: actions, ci_no_run: pass"), workflows = null)["CI wait"]

        assertEquals("unknown  CI wait: main is not checked out here, so Loop cannot tell which workflow runs", line)
        assertEquals("on", parts(workflows = null).states()["Auto merge"])
    }

    // Branch rules.

    @Test
    fun `a base with no rules is off, with what is missing and a fix that keeps auto merge`() {
        assertEquals(
            "off      Branch rules: no ruleset on GitHub makes main need a pull request, refuse a force push and refuse a deletion. " +
                "Loop does not read classic branch protection. Fix: add a ruleset for main on GitHub that does, with 0 required " +
                "approvals, since a required review stops an auto merge.",
            parts(rules = BranchRules.Read(emptySet()))["Branch rules"],
        )
        val some = parts(rules = BranchRules.Read(setOf("pull_request", "deletion")))["Branch rules"]
        assertContains(some!!, "no ruleset on GitHub makes main refuse a force push. ")
    }

    @Test
    fun `rules that need an approval on GitHub stop the auto merge, not the branch rules`() {
        val lines = parts(rules = ruled.copy(approvals = 2))

        assertEquals("on", lines.states()["Branch rules"])
        assertEquals(
            "off      Auto merge: the rules of main on GitHub need 2 approvals, so each result waits for you. " +
                "Fix: set the required approvals of main to 0 on GitHub.",
            lines["Auto merge"],
        )
    }

    @Test
    fun `rules that cannot be read are unknown, never off, and a plan without rulesets gets no fix`() {
        assertEquals(
            "unknown  Branch rules: GitHub cannot be reached",
            parts(rules = BranchRules.Unreadable("GitHub cannot be reached"))["Branch rules"],
        )
        assertEquals(
            "off      Branch rules: the GitHub plan of acme/widgets has no rulesets",
            parts(rules = BranchRules.NotOnPlan)["Branch rules"],
        )
    }

    // The whole.

    @Test
    fun `a workflow with no kinds verifies nothing, and each later part points to it`() {
        val lines = parts(kinds = false)

        assertEquals(
            "off      Checks: the workflow has no kinds, so Loop verifies nothing. Fix: add kinds.code, as loop init writes it.",
            lines["Checks"],
        )
        for (name in listOf("Issue criteria", "Test guards", "Pull request", "Merge risk", "CI wait", "Auto merge")) {
            assertTrue(lines.getValue(name).startsWith("off "), lines[name])
            assertTrue(lines.getValue(name).endsWith("Fix: fix the Checks line first."), lines[name])
        }
    }

    @Test
    fun `the files tracker keeps every other part, and each tracker is named`() {
        assertEquals("on", parts().states()["Auto merge"])
        assertFalse(parts().values.any { "GitHub issues" in it })
    }
}
