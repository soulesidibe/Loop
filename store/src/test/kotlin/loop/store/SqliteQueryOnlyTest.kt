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
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * op-05: a store opened read only reads as before, SQLite itself refuses every write, and the opening creates and
 * migrates nothing.
 */
class SqliteQueryOnlyTest {
    @TempDir
    lateinit var tmp: Path

    private val project = ProjectId("aaaaaaaaaaaaaaaa")

    private val home get() = tmp.resolve("loop-home")

    private fun open(): SqliteEventStore =
        SqliteEventStore.open(home, Files.createDirectories(tmp.resolve("project")), Redactor.NONE).getOrThrow()

    private val event =
        RecordedEvent(ts = Instant.parse("2026-12-15T10:00:00Z"), projectId = project, kind = "attempt_started", issueId = "t-1")

    @Test
    fun `a query only store reads and refuses every write`() =
        runTest {
            open().use { it.record(event).getOrThrow() }

            SqliteEventStore.openReadOnly(home, Redactor.NONE).getOrThrow().use { store ->
                assertEquals(listOf("attempt_started"), store.eventsForIssue(project, "t-1").getOrThrow().map { it.event.kind })
                assertTrue(store.record(event).isFailure, "an event write")
                val parked =
                    ParkedIssue(project, "t-1", "t-1", ParkReason.MaxAttempts, "todo", emptySet(), Instant.parse("2026-12-15T10:00:00Z"))
                assertTrue(store.park(parked).isFailure, "a park")
                assertEquals(1, store.eventsForIssue(project, "t-1").getOrThrow().size)
            }
        }

    @Test
    fun `op-17 a reader attaches no other database, as a query does`() {
        open().close()

        SqliteEventStore.openReadOnly(home, Redactor.NONE).getOrThrow().use { store -> assertEquals(0, store.attachedLimit()) }
    }

    @Test
    fun `op-17 the projects of the store are every project with a row, each once, in id order`() =
        runTest {
            val other = ProjectId("0000000000000000")
            open().use { store ->
                store.record(event).getOrThrow()
                store.record(event.copy(issueId = "t-2")).getOrThrow()
                store.record(event.copy(projectId = other)).getOrThrow()
            }

            SqliteEventStore.openReadOnly(home, Redactor.NONE).getOrThrow().use { store ->
                assertEquals(listOf(other, project), store.projectIds().getOrThrow())
            }
        }

    @Test
    fun `a missing store is refused and never created`() {
        val failure = SqliteEventStore.openReadOnly(home, Redactor.NONE).exceptionOrNull()

        assertIs<StoreError.Unavailable>(failure)
        assertFalse(Files.exists(home), "no Loop home is created")
    }

    @Test
    fun `a store of an older schema is refused and not migrated`() {
        open().close()
        DriverManager.getConnection("jdbc:sqlite:${home.resolve(SqliteEventStore.FILE_NAME)}").use { c ->
            c.createStatement().use { it.execute("PRAGMA user_version = ${SqliteEventStore.SCHEMA_VERSION - 1}") }
        }

        val failure = SqliteEventStore.openReadOnly(home, Redactor.NONE).exceptionOrNull()

        assertIs<StoreError.Unavailable>(failure)
        assertContains(failure.message.orEmpty(), "schema version is ${SqliteEventStore.SCHEMA_VERSION - 1}")
        val version =
            DriverManager.getConnection("jdbc:sqlite:${home.resolve(SqliteEventStore.FILE_NAME)}").use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("PRAGMA user_version").use {
                        it.next()
                        it.getInt(1)
                    }
                }
            }
        assertEquals(SqliteEventStore.SCHEMA_VERSION - 1, version, "the reader migrated nothing")
    }
}
