package loop.core.workflow

import kotlinx.coroutines.runBlocking
import loop.api.IssueTextTrust
import loop.api.TrackerProvider
import loop.core.template.TemplateEngine
import loop.core.trackers.NamespacedId
import loop.core.trackers.TrackerEntry
import loop.core.trackers.TrackersConfig
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * m2-09, m5-00: the commands of an issue's acceptance criteria run on the host with `sh -lc`, so `acceptance_commands`
 * runs only on a tracker whose plugin declares the issue text it hands over trusted. The core reads the declaration,
 * never the tracker's kind name. spec-core never sees a real plugin, so a [FakeTrackerProvider] declares here.
 */
class AcceptanceCommandsTrustTest {
    private val folder: Path = createTempDirectory("loop-trust").toRealPath()

    private fun parsed(
        trackerKind: String,
        checks: List<CheckConfig>,
        trust: IssueTextTrust = IssueTextTrust.UNDECLARED,
    ) = WorkflowFile(
        config = WorkflowConfig(kinds = KindsConfig(KindConfig(checks))),
        path = folder.resolve("WORKFLOW.md"),
        trackerKind = trackerKind,
        trackerDir = folder.resolve(".loop/issues"),
        activeStates = listOf("open"),
        terminalStates = listOf("closed"),
        requiredLabels = emptyList(),
        workspaceRoot = folder.resolve("workspaces"),
        runner = commandRunner("./agent.sh"),
        pollingIntervalMs = 1000,
        promptTemplate = "Work on {{ issue.identifier }}",
        trackerIssueTextTrust = trust,
    )

    @Test
    fun `acceptance_commands on a tracker other than files is an invalid config naming the check`() {
        // A workflow built by hand declares nothing, so its tracker is untrusted whatever its kind.
        val workflow = parsed("github", listOf(CheckConfig.Command("./gradlew build"), CheckConfig.AcceptanceCommands()))

        assertEquals(
            "kinds.code.verify.checks[1] acceptance_commands needs a tracker whose issue text is trusted, " +
                "and tracker \"default\" does not declare its issue text trusted",
            untrustedAcceptanceCommands(workflow),
        )
    }

    @Test
    fun `the files tracker, or a remote tracker without acceptance_commands, passes`() {
        assertNull(untrustedAcceptanceCommands(parsed("files", listOf(CheckConfig.AcceptanceCommands()), IssueTextTrust.Trusted)))
        assertNull(untrustedAcceptanceCommands(parsed("github", listOf(CheckConfig.Command("./gradlew build")))))
    }

    @Test
    fun `the untrusted trackers of a kind are known before the kind declares the check`() {
        val workflow = parsed("github", listOf(CheckConfig.Command("./gradlew build")))
        val code = workflow.config.kinds!!.code

        assertEquals(listOf("default"), untrustedTrackersOf(code, workflow.trackers).map { it.id })
        assertEquals(0, untrustedTrackersOf(code, workflow.copy(trackerIssueTextTrust = IssueTextTrust.Trusted).trackers).size)
        // A kind that takes its issues from another tracker does not read this one.
        assertEquals(0, untrustedTrackersOf(code.copy(match = KindMatch(tracker = "other")), workflow.trackers).size)
    }

    @Test
    fun `preflight lets acceptance_commands through on the files tracker`() {
        val path =
            folder.resolve("WORKFLOW.md").also {
                it.writeText(
                    """
                    |---
                    |tracker:
                    |  kind: files
                    |sandbox:
                    |  kind: none
                    |runner:
                    |  kind: command
                    |runners:
                    |  command:
                    |    command: ./agent.sh
                    |kinds:
                    |  code:
                    |    verify:
                    |      checks:
                    |        - { type: acceptance_commands }
                    |---
                    |Work on {{ issue.identifier }}
                    """.trimMargin(),
                )
            }

        val result = runBlocking { Preflight(WorkflowLoader(env = emptyMap()), path, TemplateEngine(), trackerCheck = { null }).check() }

        assertIs<PreflightResult.Ok>(result)
    }

    private val trusted = FakeTrackerProvider(kind = "local", trust = IssueTextTrust.Trusted)

    private val untrusted = FakeTrackerProvider(kind = "remote", trust = IssueTextTrust.Untrusted("trusts CONTRIBUTOR"))

    /** A `WORKFLOW.md` whose primary tracker `main` is of [kind], plus the [extra] front matter lines. */
    private fun workflowFile(
        kind: String,
        extra: String = "",
        kinds: String =
            "kinds:\n  code:\n    verify:\n      checks:\n        - { type: command, run: ./check.sh }\n" +
                "        - { type: acceptance_commands }\n",
    ): Path =
        folder.resolve("WORKFLOW.md").also {
            it.writeText(
                "---\ntracker:\n  kind: $kind\n  id: main\n$extra" +
                    "sandbox:\n  kind: none\nrunner:\n  kind: command\nrunners:\n  command:\n    command: ./agent.sh\n$kinds" +
                    "---\nWork on {{ issue.identifier }}\n",
            )
        }

    private fun preflight(
        path: Path,
        vararg providers: TrackerProvider,
    ): PreflightResult =
        runBlocking {
            Preflight(WorkflowLoader(env = emptyMap(), trackerCheck = TrackerCheck.of(providers.toList())), path, TemplateEngine()) {
                null
            }.check()
        }.let { if (it is PreflightResult.Failed) it.copy(source = null) else it }

    @Test
    fun `a tracker plugin that declares its issue text trusted passes preflight`() {
        val result = preflight(workflowFile("local"), trusted, untrusted)

        assertIs<PreflightResult.Ok>(result, result.toString())
    }

    @Test
    fun `a tracker plugin that declares its issue text untrusted fails preflight with invalid_config naming the tracker`() {
        val result = preflight(workflowFile("remote"), trusted, untrusted)

        assertEquals(
            PreflightResult.Failed(
                "invalid_config",
                "kinds.code.verify.checks[1] acceptance_commands needs a tracker whose issue text is trusted, " +
                    "and tracker \"main\" trusts CONTRIBUTOR",
            ),
            result,
        )
    }

    @Test
    fun `a kind matched to the trusted tracker alone passes beside an untrusted extra tracker`() {
        val extra = "trackers:\n  - id: gh\n    kind: remote\n"
        val kinds =
            "kinds:\n" +
                "  code:\n    match: { tracker: main }\n    verify:\n      checks:\n        - { type: acceptance_commands }\n" +
                "  remote:\n    match: { default: true }\n    verify:\n      checks:\n        - { type: command, run: ./check.sh }\n"

        val matched = preflight(workflowFile("local", extra, kinds), trusted, untrusted)

        assertIs<PreflightResult.Ok>(matched, matched.toString())
        // The default kind takes the issues of every tracker, so with acceptance_commands it is refused for gh.
        val everyTracker =
            "kinds:\n" +
                "  code:\n    match: { tracker: main }\n    verify:\n      checks:\n        - { type: command, run: ./check.sh }\n" +
                "  remote:\n    match: { default: true }\n    verify:\n      checks:\n        - { type: acceptance_commands }\n"
        assertEquals(
            PreflightResult.Failed(
                "invalid_config",
                "kinds.remote.verify.checks[0] acceptance_commands needs a tracker whose issue text is trusted, " +
                    "and tracker \"gh\" trusts CONTRIBUTOR",
            ),
            preflight(workflowFile("local", extra, everyTracker), trusted, untrusted),
        )
    }

    @Test
    fun `a tracker plugin that declares nothing counts as untrusted`() {
        val silent = FakeTrackerProvider(kind = "silent")

        val result = preflight(workflowFile("silent"), silent)

        assertEquals(
            PreflightResult.Failed(
                "invalid_config",
                "kinds.code.verify.checks[1] acceptance_commands needs a tracker whose issue text is trusted, " +
                    "and tracker \"main\" does not declare its issue text trusted",
            ),
            result,
        )
    }

    private fun entry(
        id: String,
        trust: IssueTextTrust,
    ) = TrackerEntry(id, "fake", folder, null, listOf("open"), listOf("closed"), emptyList(), issueTextTrust = trust)

    @Test
    fun `the trust of an issue is its own tracker's, an id naming a tracker outside the workflow is refused`() {
        val trackers = TrackersConfig(entry("main", IssueTextTrust.Trusted), listOf(entry("gh", IssueTextTrust.Untrusted("trusts NONE"))))

        assertEquals(IssueTextTrust.Trusted, issueTextTrustOf(trackers, "main:26"))
        assertEquals(IssueTextTrust.Trusted, issueTextTrustOf(trackers, "26"), "a bare id is the primary's (m4-12)")
        assertEquals(IssueTextTrust.Untrusted("trusts NONE"), issueTextTrustOf(trackers, "gh:26"))
        assertEquals(
            IssueTextTrust.Untrusted("is not a tracker of the workflow"),
            issueTextTrustOf(trackers, "gone:26"),
            "never taken as the primary's",
        )
        assertEquals(
            IssueTextTrust.Untrusted("is not a tracker of the workflow"),
            issueTextTrustOf(TrackersConfig(entry("main", IssueTextTrust.Trusted)), "gh:26"),
            "with no extra tracker left either, never taken as the primary's",
        )
        assertEquals(
            "acceptance_commands needs a tracker whose issue text is trusted, and tracker \"gone\" is not a tracker of the workflow",
            acceptanceCommandsUntrusted(trackers, "gone:26", LiveTrackers.of(trackers)),
        )
        assertEquals(
            "acceptance_commands needs a tracker whose issue text is trusted, and tracker \"gh\" trusts NONE",
            acceptanceCommandsUntrusted(trackers, "gh:26", LiveTrackers.of(trackers)),
        )
        assertNull(acceptanceCommandsUntrusted(trackers, "main:26", LiveTrackers.of(trackers)))
    }

    @Test
    fun `m5-00 an issue blocked for its author is refused, whatever its tracker declares`() {
        val trackers = TrackersConfig(entry("main", IssueTextTrust.Trusted))

        assertEquals(
            "acceptance_commands needs an issue by a trusted author, and the issue is blocked untrusted_author (CONTRIBUTOR)",
            acceptanceCommandsUntrusted(trackers, "main:26", LiveTrackers.of(trackers), "untrusted_author (CONTRIBUTOR)"),
        )
        assertNull(
            acceptanceCommandsUntrusted(trackers, "main:26", LiveTrackers.of(trackers), "blocked_by main:25 (todo)"),
            "another blocker is not about trust",
        )
    }

    @Test
    fun `m5-00 an issue read by an adapter is trusted only as far as the startup entry of that adapter declares`() {
        val startup =
            TrackersConfig(entry("main", IssueTextTrust.Trusted), listOf(entry("pub", IssueTextTrust.Untrusted("trusts CONTRIBUTOR"))))
        // TrackerPoll.trackerOf: its own adapter for each id of a startup tracker, the primary's for any other.
        val live = LiveTrackers(startup) { id -> NamespacedId.read(id, "main").tracker.takeIf { startup.entry(it) != null } ?: "main" }
        val reloaded = TrackersConfig(entry("main", IssueTextTrust.Trusted), listOf(entry("pub", IssueTextTrust.Trusted)))

        assertNull(acceptanceCommandsUntrusted(reloaded, "main:26", live))
        assertEquals(
            "acceptance_commands needs a tracker whose issue text is trusted, and tracker \"pub\" trusts CONTRIBUTOR " +
                "since loop run started, restart loop run to trust its issue text",
            acceptanceCommandsUntrusted(reloaded, "pub:26", live),
        )
        assertEquals(
            "acceptance_commands needs a tracker whose issue text is trusted, and tracker \"new\" is read by the adapter " +
                "of tracker \"main\" in loop run, restart loop run to trust its issue text",
            acceptanceCommandsUntrusted(
                TrackersConfig(entry("main", IssueTextTrust.Trusted), listOf(entry("new", IssueTextTrust.Trusted))),
                "new:26",
                live,
            ),
        )
        assertEquals(
            "acceptance_commands needs a tracker whose issue text is trusted, and tracker \"pub\" is not a tracker of the workflow",
            acceptanceCommandsUntrusted(TrackersConfig(entry("main", IssueTextTrust.Trusted)), "pub:26", live),
            "a reload that removes every extra tracker never makes pub's issue the primary's",
        )
    }

    @Test
    fun `m5-00 a reloaded tracker is trusted only when the startup tracker of its id was, the one its adapter was built from`() {
        val startup =
            TrackersConfig(entry("default", IssueTextTrust.Untrusted("trusts CONTRIBUTOR")), listOf(entry("gh", IssueTextTrust.Trusted)))
        val reloaded =
            parsed("github", listOf(CheckConfig.AcceptanceCommands()), IssueTextTrust.Trusted).copy(
                extraTrackers =
                    listOf(
                        entry("gh", IssueTextTrust.Trusted),
                        entry("new", IssueTextTrust.Trusted),
                        entry("off", NOT_DECLARED),
                    ),
            )

        val bound = reloaded.withIssueTextTrustBoundBy(startup).trackers

        assertEquals(
            IssueTextTrust.Untrusted("trusts CONTRIBUTOR since loop run started, restart loop run to trust its issue text"),
            bound.primary.issueTextTrust,
        )
        assertEquals(IssueTextTrust.Trusted, bound.entry("gh")?.issueTextTrust)
        assertEquals(
            IssueTextTrust.Untrusted("was not a tracker when loop run started, restart loop run to trust its issue text"),
            bound.entry("new")?.issueTextTrust,
        )
        assertEquals(NOT_DECLARED, bound.entry("off")?.issueTextTrust, "an untrusted reload stays untrusted")
    }

    private companion object {
        val NOT_DECLARED: IssueTextTrust = IssueTextTrust.UNDECLARED
    }
}
