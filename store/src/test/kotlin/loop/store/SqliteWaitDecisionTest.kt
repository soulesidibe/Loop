package loop.store

import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.ReadComment
import loop.api.Redactor
import loop.api.RunId
import loop.api.WaitDecision
import loop.api.WaitReason
import loop.api.WaitingIssue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * op-11: a decision a comment gives a wait, an answer, an approval or a send back, is written with the comment read in
 * one transaction, and the store says what it did: written, kept as another decision left it, or no wait at all.
 */
class SqliteWaitDecisionTest {
    @TempDir
    lateinit var tmp: Path

    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val at = Instant.parse("2026-12-16T10:00:00Z")

    private fun open(): SqliteEventStore =
        SqliteEventStore.open(tmp.resolve("loop-home"), Files.createDirectories(tmp.resolve("project")), Redactor.NONE).getOrThrow()

    private fun waiting(
        reason: WaitReason,
        data: Map<String, String> = mapOf(WaitingIssue.COMMENTS_READ to "101"),
    ) = WaitingIssue(
        projectId = project,
        issueId = "1",
        identifier = "t-1",
        reason = reason,
        attemptId = AttemptId("attempt-1"),
        runId = RunId("run-1"),
        since = Instant.parse("2026-12-16T09:00:00Z"),
        data = data,
    )

    @Test
    fun `an answer writes the comment read in the same row, and a second one is unchanged with the comment unread`() =
        runTest {
            open().use { store ->
                store.startWaiting(waiting(WaitReason.Ask)).getOrThrow()

                val written =
                    assertIs<WaitDecision.Written>(store.answer(project, "1", "soule", "Yes.", at, comment = read("102")).getOrThrow())
                assertEquals("101,102", written.wait.data[WaitingIssue.COMMENTS_READ])
                assertEquals("Yes.", written.wait.data[WaitingIssue.ANSWER])
                assertEquals(written.wait, store.waitingIssues(project).getOrThrow().single())

                val again =
                    assertIs<WaitDecision.Unchanged>(store.answer(project, "1", "other", "No.", at, comment = read("103")).getOrThrow())
                assertEquals(written.wait, again.existing)
                assertEquals(
                    "101,102",
                    store
                        .waitingIssues(project)
                        .getOrThrow()
                        .single()
                        .data[WaitingIssue.COMMENTS_READ],
                )
            }
        }

    @Test
    fun `an approval writes the comment read, and a send back after it is written over the approval`() =
        runTest {
            open().use { store ->
                store.startWaiting(waiting(WaitReason.Approval)).getOrThrow()

                val approved = assertIs<WaitDecision.Written>(store.approve(project, "1", "soule", at, comment = read("102")).getOrThrow())
                assertEquals("101,102", approved.wait.data[WaitingIssue.COMMENTS_READ])
                assertIs<WaitDecision.Unchanged>(store.approve(project, "1", "other", at, comment = read("103")).getOrThrow())

                val sent = assertIs<WaitDecision.Written>(store.sendBack(project, "1", "soule", "Use Save.", at, read("104")).getOrThrow())
                assertEquals("101,102,104", sent.wait.data[WaitingIssue.COMMENTS_READ])
                assertNull(sent.wait.data[WaitingIssue.APPROVED_AT])
                assertIs<WaitDecision.Unchanged>(store.sendBack(project, "1", "soule", "Again.", at, read("105")).getOrThrow())
                assertEquals(sent.wait, store.waitingIssues(project).getOrThrow().single())
            }
        }

    /** The comment [id] read for the wait [waiting] writes, or for the wait of [attempt] started at [since]. */
    private fun read(
        id: String,
        since: Instant = Instant.parse("2026-12-16T09:00:00Z"),
        attempt: String = "attempt-1",
    ): ReadComment = ReadComment(id, since, AttemptId(attempt))

    @Test
    fun `op-11 a comment read for an earlier wait of the issue decides nothing, in one transaction and in the default`() =
        runTest {
            open().use { store ->
                val ask = waiting(WaitReason.Ask)
                store.startWaiting(ask).getOrThrow()
                val other = read("102", attempt = "attempt-0")
                assertEquals(WaitDecision.Unchanged(ask), store.answer(project, "1", "soule", "Yes.", at, other).getOrThrow())

                val approval = waiting(WaitReason.Approval)
                store.startWaiting(approval).getOrThrow()
                val earlier = read("103", since = Instant.parse("2026-12-16T08:00:00Z"))
                assertEquals(WaitDecision.Unchanged(approval), store.approve(project, "1", "soule", at, earlier).getOrThrow())
                assertEquals(WaitDecision.Unchanged(approval), store.sendBack(project, "1", "soule", "No.", at, earlier).getOrThrow())
                assertEquals(approval, store.waitingIssues(project).getOrThrow().single())
            }
            val fake = InMemoryWaits()
            val approval = waiting(WaitReason.Approval)
            fake.startWaiting(approval).getOrThrow()
            val earlier = read("103", since = Instant.parse("2026-12-16T08:00:00Z"))
            assertEquals(WaitDecision.Unchanged(approval), fake.approve(project, "1", "soule", at, earlier).getOrThrow())
            assertEquals(approval, fake.waitingIssues(project).getOrThrow().single())
        }

    @Test
    fun `a decision for another reason or no wait writes nothing`() =
        runTest {
            open().use { store ->
                assertEquals(WaitDecision.Missing, store.approve(project, "1", "soule", at, comment = read("102")).getOrThrow())
                assertEquals(WaitDecision.Missing, store.answer(project, "1", "soule", "Yes.", at, comment = read("102")).getOrThrow())
                assertEquals(WaitDecision.Missing, store.sendBack(project, "1", "soule", "No.", at, comment = read("102")).getOrThrow())

                val ask = waiting(WaitReason.Ask)
                store.startWaiting(ask).getOrThrow()
                assertEquals(WaitDecision.Unchanged(ask), store.approve(project, "1", "soule", at, comment = read("102")).getOrThrow())
                assertEquals(
                    WaitDecision.Unchanged(ask),
                    store.sendBack(project, "1", "soule", "No.", at, comment = read("102")).getOrThrow(),
                )
                assertEquals(ask, store.waitingIssues(project).getOrThrow().single())
            }
        }

    @Test
    fun `the default of the interface reads then writes the same outcome`() =
        runTest {
            val fake = InMemoryWaits()
            fake.startWaiting(waiting(WaitReason.Ask)).getOrThrow()

            val written = assertIs<WaitDecision.Written>(fake.answer(project, "1", "soule", "Yes.", at, comment = read("102")).getOrThrow())
            assertEquals("101,102", written.wait.data[WaitingIssue.COMMENTS_READ])
            assertIs<WaitDecision.Unchanged>(fake.answer(project, "1", "soule", "Yes.", at, comment = read("103")).getOrThrow())
            assertEquals(written.wait, fake.answer(project, "1", "soule", "Yes.", at).getOrThrow())
        }

    private class InMemoryWaits : loop.api.WaitingIssues {
        val records = mutableMapOf<String, WaitingIssue>()

        override suspend fun startWaiting(issue: WaitingIssue): Result<Unit> {
            records[issue.issueId] = issue
            return Result.success(Unit)
        }

        override suspend fun waitingIssues(projectId: ProjectId): Result<List<WaitingIssue>> = Result.success(records.values.toList())

        override suspend fun endWaiting(
            projectId: ProjectId,
            issueId: String,
        ): Result<Unit> {
            records -= issueId
            return Result.success(Unit)
        }
    }
}
