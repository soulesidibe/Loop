package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.FrozenCommands
import loop.api.ParkReason
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.Redactor
import loop.core.events.IssueParked
import loop.core.verify.AcceptanceCriteria
import loop.store.SqliteEventStore
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** `loop resume` and parking across processes, end to end through the installed launcher (m1-07). */
class ResumeCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** A failing agent and `retries.max_attempts: 1`, so the first failure parks the issue. */
    private fun parkOnFirstFailure(activeStates: List<String> = listOf("todo")) {
        fixture.useFailingAgent()
        fixture.writeWorkflow(activeStates = activeStates, extra = "retries:\n  max_attempts: 1")
        fixture.issue("t-1")
    }

    private fun runOnce(): LoopResult {
        val run = fixture.loop("run", fixture.workflow.toString(), "--once")
        assertEquals(0, run.exitCode, run.toString())
        return run
    }

    private fun touchedLines(): List<String> =
        fixture
            .workspace("t-1")
            .resolve("touched.log")
            .readText()
            .lines()
            .filter { it.isNotBlank() }

    @Test
    fun `a parked issue is not dispatched by a new process until loop resume`() {
        parkOnFirstFailure()
        runOnce()
        assertEquals(1, fixture.agentCalls())
        assertEquals(1, fixture.query("SELECT issue_id FROM parked_issues").size)

        val second = runOnce()

        assertEquals(1, fixture.agentCalls(), second.toString())
        assertEquals(1, touchedLines().size)
        assertContains(second.stdout, "No eligible issue: the tracker returned 1 issue in its active states, left out: 1 parked.")

        val parkedAt =
            fixture
                .query("SELECT parked_at FROM parked_issues WHERE issue_id = 'default:t-1'")
                .single()["parked_at"]!!
                .take(SECONDS_PREFIX) + "Z"
        val resume = fixture.loop("resume", "t-1", cwd = fixture.projectDir)

        assertEquals(0, resume.exitCode, resume.toString())
        assertEquals(
            "Resumed t-1, parked since $parkedAt (max_attempts). $STARTABLE",
            resume.stdout.trim(),
        )
        assertTrue(Regex("""parked since \d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z """).containsMatchIn(resume.stdout), resume.stdout)
        assertEquals(emptyList(), fixture.query("SELECT issue_id FROM parked_issues"))

        runOnce()

        assertEquals(2, fixture.agentCalls())
    }

    @Test
    fun `resume records issue unparked with reason resume and no attempt id`() {
        parkOnFirstFailure()
        runOnce()

        val resume = fixture.inProcess("resume", "t-1", cwd = fixture.projectDir)
        assertEquals(0, resume.exitCode, resume.toString())

        val row =
            fixture
                .query("SELECT issue_id, project_id, attempt_id, data FROM events WHERE kind = 'issue_unparked'")
                .single()
        assertEquals("default:t-1", row["issue_id"])
        assertEquals(fixture.projectId(), row["project_id"])
        assertNull(row["attempt_id"])
        assertEquals("""{"reason":"resume"}""", row["data"])
    }

    @Test
    fun `a resume is a human touch, counted by the next attempt row of the ledger`() {
        parkOnFirstFailure()
        runOnce()

        val resume = fixture.inProcess("resume", "t-1", cwd = fixture.projectDir)
        assertEquals(0, resume.exitCode, resume.toString())
        val touch = fixture.query("SELECT issue_id, attempt_id, data FROM events WHERE kind = 'human_touch'").single()
        assertEquals("default:t-1", touch["issue_id"])
        assertNull(touch["attempt_id"])
        assertEquals("""{"touch":"resume"}""", touch["data"])

        runOnce()

        val rows =
            fixture.query(
                "SELECT attempt_number, human_touches, outcome, runner, tokens, cost_usd, model FROM attempts ORDER BY seq",
            )
        assertEquals(listOf("1", "2"), rows.map { it["attempt_number"] })
        assertEquals(listOf("0", "1"), rows.map { it["human_touches"] })
        assertEquals(listOf("failed", "failed"), rows.map { it["outcome"] })
        assertEquals(listOf("command", "command"), rows.map { it["runner"] })
        // The command runner reports no usage, no cost and no model: null, never zero.
        assertTrue(rows.all { it["tokens"] == null && it["cost_usd"] == null && it["model"] == null }, rows.toString())
        val ledger = fixture.loopHome.resolve("ledger").resolve("${fixture.projectId()}.jsonl")
        val lines = ledger.readText().lines().filter { it.isNotBlank() }
        assertEquals(2, lines.size, lines.toString())
        assertTrue(lines.all { "\"issue_identifier\":\"t-1\"" in it && "\"tokens\":null" in it }, lines.toString())
    }

    @Test
    fun `resume refuses to run inside an attempt and changes nothing in the store`() {
        parkOnFirstFailure()
        runOnce()
        val parked = fixture.query("SELECT issue_id, reason, parked_at FROM parked_issues")
        val events = fixture.query("SELECT seq FROM events").size

        val refused = fixture.inProcess("resume", "t-1", cwd = fixture.projectDir, env = mapOf("LOOP_ATTEMPT_ID" to "attempt-1"))

        assertEquals(5, refused.exitCode, refused.toString())
        assertEquals(
            "loop resume: refused inside a Loop attempt, only an operator resumes a parked issue. Nothing changed.",
            refused.stderr.trim(),
        )
        assertEquals("", refused.stdout.trim())
        assertEquals(parked, fixture.query("SELECT issue_id, reason, parked_at FROM parked_issues"))
        assertEquals(events, fixture.query("SELECT seq FROM events").size)

        // The same command from an operator shell, without the variable, still resumes.
        assertEquals(0, fixture.inProcess("resume", "t-1", cwd = fixture.projectDir).exitCode)
    }

    @Test
    fun `resuming an issue that is not parked changes nothing and exits 4`() {
        fixture.issue("t-1")

        val result = fixture.inProcess("resume", "t-1", cwd = fixture.projectDir)

        assertEquals(4, result.exitCode, result.toString())
        assertEquals("loop resume: t-1 is not parked. Nothing changed.", result.stderr.trim())
        assertEquals("", result.stdout.trim())
    }

    @Test
    fun `resuming an unknown issue exits 2`() {
        fixture.issue("t-1")

        val result = fixture.inProcess("resume", "t-9", cwd = fixture.projectDir)

        assertEquals(2, result.exitCode, result.toString())
        assertEquals("loop resume: no issue \"t-9\" in the tracker at ${fixture.issuesDir.toRealPath()}.", result.stderr.trim())
        assertEquals("", result.stdout.trim())
    }

    @Test
    fun `a state change in the tracker file unparks the issue for the next run`() {
        parkOnFirstFailure(activeStates = listOf("todo", "in_progress"))
        runOnce()
        assertEquals(1, fixture.agentCalls())

        fixture.issue("t-1", state = "in_progress")
        runOnce()

        assertEquals(2, fixture.agentCalls())
        val data = fixture.query("SELECT data FROM events WHERE kind = 'issue_unparked'").single()["data"]!!
        assertContains(data, "\"reason\":\"tracker_changed\"")
        assertContains(data, "\"from_state\":\"todo\"")
        assertContains(data, "\"to_state\":\"in_progress\"")
    }

    @Test
    fun `resume unparks an issue parked with max_continuations`() {
        // An agent that exits 0 without moving the issue, and a cap of one normal exit without progress.
        // One turn per attempt: the command runner keeps an eligible issue in further turns up to max_turns.
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |echo "${'$'}LOOP_ATTEMPT_ID" >> "${fixture.agentCallsFile}"
            |exit 0
            |
            """.trimMargin(),
        )
        fixture.agentScript.makeExecutable()
        fixture.writeWorkflow(extra = "agent:\n  max_turns: 1\nretries:\n  max_continuations: 1")
        fixture.issue("t-1")
        runOnce()
        assertEquals(1, fixture.agentCalls())
        assertEquals(
            "max_continuations",
            fixture.query("SELECT reason FROM parked_issues WHERE issue_id = 'default:t-1'").single()["reason"],
        )
        runOnce()
        assertEquals(1, fixture.agentCalls())

        val resume = fixture.inProcess("resume", "t-1", cwd = fixture.projectDir)

        assertEquals(0, resume.exitCode, resume.toString())
        assertContains(resume.stdout, "(max_continuations). $STARTABLE")
        assertEquals(emptyList(), fixture.query("SELECT issue_id FROM parked_issues"))

        runOnce()

        assertEquals(2, fixture.agentCalls())
    }

    @Test
    fun `resume clears an unverified park like any other (m2-08)`() {
        UnixSockets.assumeConnect()
        // The default agent submits its result; a kind with no check cannot verify it.
        fixture.writeWorkflow(extra = "agent:\n  max_turns: 1\nkinds:\n  code:\n    verify:\n      checks: []")
        fixture.issue("t-1")
        runOnce()
        assertEquals(
            "unverified",
            fixture.query("SELECT reason FROM parked_issues WHERE issue_id = 'default:t-1'").single()["reason"],
        )
        val parkedRun = runOnce()
        assertContains(parkedRun.stdout, "No eligible issue: the tracker returned 1 issue in its active states, left out: 1 parked.")
        assertEquals(1, attemptsStarted())

        val resume = fixture.inProcess("resume", "t-1", cwd = fixture.projectDir)

        assertEquals(0, resume.exitCode, resume.toString())
        assertContains(resume.stdout, "(unverified). $STARTABLE")
        assertEquals(emptyList(), fixture.query("SELECT issue_id FROM parked_issues"))

        runOnce()

        assertEquals(2, attemptsStarted(), "dispatched again after the resume")
    }

    /** Adds the extra `files` tracker `local`, whose issues are in `other/`, so ids are shown namespaced. */
    private fun withExtraTracker() {
        fixture.projectDir.resolve("other").createDirectories()
        fixture.writeWorkflow(extra = "trackers:\n  - id: local\n    kind: files\n    provider:\n      dir: ./other\n")
    }

    /** The issue [id] whose acceptance criteria hold the one command [CHANGED], in the tracker of [dir]. */
    private fun changedIssue(
        id: String,
        dir: Path = fixture.issuesDir,
    ) {
        val file = fixture.issue(id, criteria = "- [ ] `$CHANGED` passes.")
        if (dir != fixture.issuesDir) file.moveTo(dir.resolve(file.fileName))
    }

    /**
     * Seeds the store as a verification of [issueId] that found its acceptance criteria changed leaves it (m2-09): the
     * list frozen at its first dispatch, the changed list [CHANGED] it parked on, the `unverified` park and its
     * `issue_parked` event with the error `acceptance commands changed`.
     */
    private fun parkForChangedCommands(
        issueId: String,
        identifier: String,
    ) = SqliteEventStore.open(fixture.loopHome, fixture.projectDir, Redactor.NONE).getOrThrow().use { store ->
        val project = ProjectId(fixture.projectId())
        runBlocking {
            val frozen = AcceptanceCriteria.digest(listOf("echo frozen", CHANGED))
            store.freeze(FrozenCommands(project, issueId, identifier, frozen, 2, PARKED_AT)).getOrThrow()
            store.markChanged(project, issueId, CHANGED_DIGEST, 1).getOrThrow()
            store
                .park(ParkedIssue(project, issueId, identifier, ParkReason.Unverified, "todo", setOf("ready-for-agent"), PARKED_AT))
                .getOrThrow()
            val parked =
                IssueParked.event(
                    ts = PARKED_AT,
                    projectId = project,
                    data = mapOf(IssueParked.REASON to IssueParked.UNVERIFIED, IssueParked.ERROR to AcceptanceCriteria.CHANGED_REASON),
                    issueId = issueId,
                    issueIdentifier = identifier,
                )
            store.record(parked).getOrThrow()
        }
    }

    private fun frozenDigest(issueId: String): String? =
        fixture.query("SELECT digest FROM acceptance_commands WHERE issue_id = '$issueId'").single()["digest"]

    private fun resume(vararg args: String): LoopResult = fixture.inProcess("resume", *args, "--workflow", fixture.workflow.toString())

    /** Resumes [typed], parked for its changed commands, and checks the changed list [CHANGED] is accepted as [shown]'s. */
    private fun assertAcceptedOnResume(
        typed: String,
        shown: String,
        issueId: String,
    ) {
        val listed = resume(typed)
        assertEquals(6, listed.exitCode, listed.toString())
        assertContains(
            listed.stdout,
            "$shown parked because its acceptance commands changed. The list it parked on, $CHANGED_DIGEST, holds:\n  1. $CHANGED\n",
        )

        val accepted = resume(typed, "--accept-commands", CHANGED_DIGEST)

        assertEquals(0, accepted.exitCode, accepted.toString())
        assertContains(accepted.stdout, "Resumed $shown, parked since ")
        assertContains(
            accepted.stdout,
            "Accepted the changed acceptance commands of $shown, checked from its next verification:\n  1. $CHANGED\n",
        )
        assertEquals(emptyList(), fixture.query("SELECT 1 FROM parked_issues WHERE issue_id = '$issueId'"))
        assertEquals(CHANGED_DIGEST, frozenDigest(issueId))
        assertEquals(
            listOf(issueId),
            fixture.query("SELECT issue_id FROM events WHERE kind = 'acceptance_commands_accepted' AND issue_id = '$issueId'").map {
                it["issue_id"]
            },
        )
    }

    @Test
    fun `bl-273 loop resume reads an extra tracker's issue parked for changed acceptance commands and accepts its list`() {
        withExtraTracker()
        changedIssue("r-1", fixture.projectDir.resolve("other"))
        parkForChangedCommands("local:r-1", "r-1")

        assertAcceptedOnResume("local:r-1", "local:r-1", "local:r-1")
    }

    @Test
    fun `bl-273 loop resume accepts the changed list of a primary tracker's issue by a bare or a namespaced id`() {
        withExtraTracker()
        changedIssue("t-1")
        changedIssue("t-2")
        parkForChangedCommands("default:t-1", "t-1")
        parkForChangedCommands("default:t-2", "t-2")

        assertAcceptedOnResume("t-1", "default:t-1", "default:t-1")
        assertAcceptedOnResume("default:t-2", "default:t-2", "default:t-2")
    }

    @Test
    fun `bl-273 loop resume refuses an id naming a tracker not in the workflow and changes nothing`() {
        withExtraTracker()
        changedIssue("r-1", fixture.projectDir.resolve("other"))
        parkForChangedCommands("local:r-1", "r-1")
        val parked = fixture.query("SELECT issue_id, reason, parked_at FROM parked_issues")
        val frozen = fixture.query("SELECT * FROM acceptance_commands")
        val events = fixture.query("SELECT seq FROM events").size

        val refused = resume("gh:r-1", "--accept-commands", CHANGED_DIGEST)

        assertEquals(2, refused.exitCode, refused.toString())
        assertEquals(
            "loop resume: no tracker \"gh\" in this project, its trackers are default and local. Nothing changed.",
            refused.stderr.trim(),
        )
        assertEquals("", refused.stdout.trim())
        assertEquals(parked, fixture.query("SELECT issue_id, reason, parked_at FROM parked_issues"))
        assertEquals(frozen, fixture.query("SELECT * FROM acceptance_commands"))
        assertEquals(events, fixture.query("SELECT seq FROM events").size)
    }

    /** Parks [issueId] with `max_attempts`, as a run that used all its attempts leaves it. */
    private fun park(
        issueId: String,
        identifier: String = issueId.substringAfter(':'),
    ) = SqliteEventStore.open(fixture.loopHome, fixture.projectDir, Redactor.NONE).getOrThrow().use { store ->
        val parked =
            ParkedIssue(
                ProjectId(fixture.projectId()),
                issueId,
                identifier,
                ParkReason.MaxAttempts,
                "todo",
                setOf("ready-for-agent"),
                PARKED_AT,
            )
        runBlocking { store.park(parked).getOrThrow() }
    }

    /** Resumes the parked [typed], checks it is no longer parked, and returns what the command says after the park. */
    private fun outlookOf(
        typed: String,
        issueId: String = "default:$typed",
    ): String {
        val resumed = resume(typed)
        assertEquals(0, resumed.exitCode, resumed.toString())
        assertEquals(emptyList(), fixture.query("SELECT 1 FROM parked_issues WHERE issue_id = '$issueId'"))
        val head = "Resumed $typed, parked since $PARKED_AT (max_attempts). "
        assertTrue(resumed.stdout.startsWith(head), resumed.toString())
        return resumed.stdout.removePrefix(head).trim()
    }

    /** Replaces [old] with [new] in the file of the issue [id]. */
    private fun editIssue(
        id: String,
        old: String,
        new: String,
    ) {
        val file = fixture.issueFile(id)
        val text = file.readText()
        assertContains(text, old)
        file.writeText(text.replace(old, new))
    }

    @Test
    fun `resume names the state to move an issue out of when it is not an active one`() {
        fixture.writeWorkflow(activeStates = listOf("todo", "in_progress"))
        fixture.issue("t-1", state = "needs_info")
        park("default:t-1")

        assertEquals(
            "It does not start yet. Its state is \"needs_info\": move it to \"todo\" or \"in_progress\".",
            outlookOf("t-1"),
        )
    }

    @Test
    fun `resume does not promise a start to an issue in a terminal state`() {
        fixture.writeWorkflow()
        fixture.issue("t-1", state = "done")
        park("default:t-1")

        assertEquals("It does not start yet. Its state is \"done\", a terminal one: move it to \"todo\".", outlookOf("t-1"))
    }

    @Test
    fun `resume names the required label an issue lacks`() {
        fixture.writeWorkflow()
        fixture.issue("t-1", labels = listOf("needs-info"))
        park("default:t-1")

        assertEquals("It does not start yet. It lacks the label \"ready-for-agent\": add it.", outlookOf("t-1"))
    }

    @Test
    fun `resume names every cause that holds an issue back`() {
        fixture.writeWorkflow()
        fixture.issue("t-1", state = "needs_info", labels = emptyList())
        park("default:t-1")

        assertEquals(
            "It does not start yet. Its state is \"needs_info\": move it to \"todo\". " +
                "It lacks the label \"ready-for-agent\": add it.",
            outlookOf("t-1"),
        )
    }

    @Test
    fun `resume names the blocker its tracker reports`() {
        fixture.writeWorkflow()
        fixture.issue("t-2")
        fixture.issue("t-1")
        editIssue("t-1", "blocked_by: []", "blocked_by: [t-2]")
        park("default:t-1")

        assertEquals("It does not start yet. It is blocked by t-2 (todo): finish or remove what blocks it.", outlookOf("t-1"))
    }

    @Test
    fun `resume names a blocker of another tracker until it is done`() {
        withExtraTracker()
        val blocker = fixture.issue("r-1").let { it.moveTo(fixture.projectDir.resolve("other").resolve(it.fileName)) }
        fixture.issue("t-1")
        editIssue("t-1", "## Parent", "Blocked by local:r-1\n\n## Parent")
        park("default:t-1")

        assertEquals(
            "It does not start yet. It is blocked by local:r-1 (todo): finish or remove what blocks it.",
            outlookOf("default:t-1", "default:t-1"),
        )

        blocker.writeText(blocker.readText().replace("state: todo", "state: done"))
        park("default:t-1")
        assertEquals(STARTABLE, outlookOf("default:t-1", "default:t-1"))
    }

    @Test
    fun `resume does not tell to finish a blocker whose issue file is malformed`() {
        fixture.writeWorkflow()
        fixture.issue("t-2").writeText("---\nid: t-2\nstate: done\n---\n")
        fixture.issue("t-1")
        editIssue("t-1", "blocked_by: []", "blocked_by: [t-2]")
        park("default:t-1")

        assertEquals(
            "It does not start yet. Loop cannot read all of its blockers: t-2 (malformed). " +
                "Check their tracker and Loop's access to it.",
            outlookOf("t-1"),
        )
    }

    @Test
    fun `resume does not tell to finish a blocker that Loop could not read`() {
        val held =
            mapOf(
                "blocked_by unreadable summary" to "unreadable summary",
                "blocked_by unreadable (403)" to "unreadable (403)",
                "blocked_by 2 unreadable" to "2 unreadable",
                "blocked_cross_tracker gh:12 (unreadable: GitHub answered 500)" to "gh:12 (unreadable: GitHub answered 500)",
                "blocked_cross_tracker gh:11 (open), gh:12 (unreadable: no network)" to "gh:11 (open), gh:12 (unreadable: no network)",
            )
        for ((reason, blockers) in held) {
            assertEquals(
                "Loop cannot read all of its blockers: $blockers. Check their tracker and Loop's access to it.",
                StartOutlook.heldBy(reason),
            )
        }
    }

    @Test
    fun `resume names several blockers, one its tracker does not have, and a reason that is no blocker`() {
        val held =
            mapOf(
                "blocked_cross_tracker gh:11 (open), gh:12 (todo)" to
                    "It is blocked by gh:11 (open), gh:12 (todo): finish or remove what blocks it.",
                "blocked_by t-9 (missing)" to "It is blocked by t-9 (missing): finish or remove what blocks it.",
                "untrusted_author (CONTRIBUTOR)" to "Its tracker holds it back: untrusted_author (CONTRIBUTOR).",
            )
        held.forEach { (reason, words) -> assertEquals(words, StartOutlook.heldBy(reason)) }
    }

    @Test
    fun `resume names every label and every section an issue lacks`() {
        fixture.writeWorkflow(
            extra =
                "kinds:\n  code:\n    ready: { require_sections: [Acceptance criteria, Plan, Risks] }\n" +
                    "    verify:\n      checks: []",
        )
        val workflow = fixture.projectDir.resolve("WORKFLOW.md")
        workflow.writeText(workflow.readText().replace("required_labels: [ready-for-agent]", "required_labels: [ready-for-agent, backend]"))
        fixture.issue("t-1", labels = emptyList())
        park("default:t-1")

        assertEquals(
            "It does not start yet. It lacks the labels \"ready-for-agent\", \"backend\": add them. " +
                "Its description lacks the sections \"Plan\", \"Risks\", or has them empty: write them.",
            outlookOf("t-1"),
        )
    }

    @Test
    fun `resume names the sections the kind of an issue requires and it lacks`() {
        fixture.writeWorkflow(
            extra =
                "kinds:\n  code:\n    ready: { require_sections: [Acceptance criteria, Plan] }\n" +
                    "    verify:\n      checks: []",
        )
        fixture.issue("t-1")
        park("default:t-1")

        assertEquals(
            "It does not start yet. Its description lacks the section \"Plan\", or has it empty: write it.",
            outlookOf("t-1"),
        )
    }

    @Test
    fun `resume reads the states and labels of the tracker the issue is in`() {
        fixture.projectDir.resolve("other").createDirectories()
        fixture.writeWorkflow(
            extra =
                "trackers:\n  - id: local\n    kind: files\n    active_states: [review]\n    required_labels: [bot]\n" +
                    "    provider:\n      dir: ./other\n",
        )
        fixture.issue("r-1", state = "review", labels = listOf("bot")).let {
            it.moveTo(fixture.projectDir.resolve("other").resolve(it.fileName))
        }
        fixture.issue("t-1", state = "review", labels = listOf("bot"))
        park("local:r-1")
        park("default:t-1")

        assertEquals(STARTABLE, outlookOf("local:r-1", "local:r-1"))
        assertEquals(
            "It does not start yet. Its state is \"review\": move it to \"todo\". It lacks the label \"ready-for-agent\": add it.",
            outlookOf("default:t-1", "default:t-1"),
        )
    }

    @Test
    fun `resume of an issue its tracker does not return says it cannot tell whether it can start`() {
        fixture.writeWorkflow()
        park("default:t-1")

        assertEquals("Its tracker does not return it, so Loop cannot tell whether it can start.", outlookOf("t-1"))
    }

    @Test
    fun `resume with a tracker that cannot be read says it cannot tell whether the issue can start`() {
        fixture.writeWorkflow()
        park("default:t-1")
        fixture.issuesDir.toFile().deleteRecursively()
        fixture.issuesDir.writeText("not a folder")

        assertEquals("Its tracker cannot be read, so Loop cannot tell whether it can start.", outlookOf("t-1"))
    }

    private fun attemptsStarted(): Int = fixture.query("SELECT 1 FROM events WHERE kind = 'attempt_started'").size

    private companion object {
        const val SECONDS_PREFIX = 19
        const val STARTABLE = "Nothing in its tracker blocks it, loop run can start it when a slot is free."
        const val CHANGED = "test -f hello.txt"
        val CHANGED_DIGEST = AcceptanceCriteria.digest(listOf(CHANGED))
        val PARKED_AT: Instant = Instant.parse("2026-11-28T09:00:00Z")
    }
}
