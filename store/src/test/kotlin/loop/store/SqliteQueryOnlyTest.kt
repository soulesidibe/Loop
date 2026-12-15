package loop.store

import kotlinx.coroutines.test.runTest
import loop.api.ParkReason
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/** op-05: a store put in query only mode reads as before and SQLite itself refuses every write. */
class SqliteQueryOnlyTest {
    @TempDir
    lateinit var tmp: Path

    private val project = ProjectId("aaaaaaaaaaaaaaaa")

    private fun open(): SqliteEventStore =
        SqliteEventStore.open(tmp.resolve("loop-home"), Files.createDirectories(tmp.resolve("project")), Redactor.NONE).getOrThrow()

    private val event =
        RecordedEvent(ts = Instant.parse("2026-12-15T10:00:00Z"), projectId = project, kind = "attempt_started", issueId = "t-1")

    @Test
    fun `a query only store reads and refuses every write`() =
        runTest {
            open().use { it.record(event).getOrThrow() }

            open().queryOnly().use { store ->
                assertEquals(listOf("attempt_started"), store.eventsForIssue(project, "t-1").getOrThrow().map { it.event.kind })
                assertTrue(store.record(event).isFailure, "an event write")
                val parked =
                    ParkedIssue(project, "t-1", "t-1", ParkReason.MaxAttempts, "todo", emptySet(), Instant.parse("2026-12-15T10:00:00Z"))
                assertTrue(store.park(parked).isFailure, "a park")
                assertEquals(1, store.eventsForIssue(project, "t-1").getOrThrow().size)
            }
        }
}
