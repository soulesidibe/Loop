package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.LedgerAttempt
import loop.api.LedgerSetup
import loop.api.LedgerTokens
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.WaitReason
import loop.api.WaitingIssue
import loop.store.SqliteEventStore
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

/**
 * A second project of the fixture's Loop home (op-17), for the machine wide views: o-1 runs in its live run, o-2 waits
 * for approval, and o-3 finished and spent 25 cents.
 */
internal object OtherProject {
    val ID = ProjectId("other-project-0001")
    const val RUN_ID = "5b2f0c3d-0000-4000-8000-0000000000aa"
    const val O1_ATTEMPT = "b1000000-0000-4000-8000-000000000000"
    const val O2_ATTEMPT = "b2000000-0000-4000-8000-000000000000"
    const val O3_ATTEMPT = "b3000000-0000-4000-8000-000000000000"

    fun seed(fixture: LoopFixture) {
        val now = Clock.System.now()
        SqliteEventStore.open(fixture.loopHome, fixture.projectDir, Redactor.NONE).getOrThrow().use { store ->
            runBlocking {
                store.record(fixture.attemptStarted(O1_ATTEMPT, "o-1", RUN_ID).copy(projectId = ID)).getOrThrow()
                store
                    .startWaiting(
                        WaitingIssue(
                            projectId = ID,
                            issueId = "o-2",
                            identifier = "o-2",
                            reason = WaitReason.Approval,
                            attemptId = AttemptId(O2_ATTEMPT),
                            runId = RunId(RUN_ID),
                            since = now - 1.hours,
                        ),
                    ).getOrThrow()
                store
                    .recordAttempt(
                        LedgerAttempt(
                            projectId = ID,
                            runId = RunId(RUN_ID),
                            issueId = "o-3",
                            identifier = "o-3",
                            attemptId = AttemptId(O3_ATTEMPT),
                            setup = LedgerSetup("files", null, "command", null, "t".repeat(64), null),
                            startedAt = now - 2.hours,
                            finishedAt = now - 1.hours,
                            outcome = "succeeded",
                            reason = null,
                            turns = 1,
                            issueState = "review",
                            tokens = LedgerTokens(500, 100, 0, 0),
                            costUsd = 0.25,
                            checks = null,
                            guards = null,
                            verdict = null,
                        ),
                    ).getOrThrow()
            }
        }
    }

    /** Holds the run file of the project [id] for the run [runId], so the views see that run live. */
    fun holdRunFile(
        fixture: LoopFixture,
        id: ProjectId = ID,
        runId: String = RUN_ID,
    ): RunLock {
        val acquired = RunFiles(fixture.loopHome, id).acquire(RunRecord.ofCurrentProcess(runId, fixture.workflow))
        return (acquired as? RunFiles.Acquired.Held)?.lock ?: fail("the run file is busy: $acquired")
    }
}
