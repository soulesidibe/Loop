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
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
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
    fun `op-17 the active projects are those with an event since the instant, each once, in id order`() =
        runTest {
            val old = ProjectId("0000000000000000")
            val other = ProjectId("ffffffffffffffff")
            open().use { store ->
                store.record(event.copy(projectId = old, ts = Instant.parse("2026-12-01T10:00:00Z"))).getOrThrow()
                store.record(event).getOrThrow()
                store.record(event.copy(projectId = other, ts = Instant.parse("2026-12-15T11:00:00Z"))).getOrThrow()
                store.record(event.copy(issueId = "t-2", ts = Instant.parse("2026-12-15T12:00:00Z"))).getOrThrow()
            }

            SqliteEventStore.openReadOnly(home, Redactor.NONE).getOrThrow().use { store ->
                assertEquals(listOf(project, other), store.projectIdsActiveSince(Instant.parse("2026-12-15T10:00:00Z")).getOrThrow())
                assertEquals(emptyList(), store.projectIdsActiveSince(Instant.parse("2026-12-16T00:00:00Z")).getOrThrow())
            }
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

        assertIs<StoreError.NotCreated>(failure)
        assertFalse(Files.exists(home), "no Loop home is created")
    }

    @Test
    fun `op-17 a reader racing a migration waits for its commit and reads the current store`() {
        open().close()
        setVersion(SqliteEventStore.SCHEMA_VERSION - 1)
        writer().use { migrating ->
            migrating.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            migrating.createStatement().use { it.execute("PRAGMA user_version = ${SqliteEventStore.SCHEMA_VERSION}") }
            val reader = CompletableFuture.supplyAsync { SqliteEventStore.openReadOnly(home, Redactor.NONE) }
            Thread.sleep(300)
            assertFalse(reader.isDone, "the reader waits while the migration is not committed")

            migrating.createStatement().use { it.execute("COMMIT") }

            reader.get(10, TimeUnit.SECONDS).getOrThrow().close()
        }
    }

    @Test
    fun `op-17 a reader racing the creation of the store waits for the schema`() {
        Files.createDirectories(home)
        val creating = writer()
        creating.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        val reader = CompletableFuture.supplyAsync { SqliteEventStore.openReadOnly(home, Redactor.NONE) }
        val opened = CompletableFuture.supplyAsync { open() }
        Thread.sleep(300)
        assertFalse(reader.isDone, "the reader waits while the store has no schema and a writer is seen")

        creating.createStatement().use { it.execute("ROLLBACK") }
        creating.close()

        opened.get(10, TimeUnit.SECONDS).close()
        reader.get(10, TimeUnit.SECONDS).getOrThrow().close()
    }

    @Test
    fun `op-17 a store with no schema and no writer is one no run created yet`() {
        Files.createDirectories(home)
        writer().use { c -> c.createStatement().use { it.execute("CREATE TABLE other (a TEXT)") } }

        val failure = SqliteEventStore.openReadOnly(home, Redactor.NONE).exceptionOrNull()

        assertIs<StoreError.NotCreated>(failure)
    }

    @Test
    fun `op-17 a store of an older schema another connection holds is waited for, then refused as before`() {
        open().close()
        setVersion(SqliteEventStore.SCHEMA_VERSION - 1)
        writer().use {
            val started = System.nanoTime()
            val failure = SqliteEventStore.openReadOnly(home, Redactor.NONE, wait = 200.milliseconds).exceptionOrNull()

            assertTrue(System.nanoTime() - started >= 200_000_000L, "the reader waited for a migration")
            assertIs<StoreError.Unavailable>(failure)
            assertContains(failure.message.orEmpty(), "a reader migrates nothing, run loop run once")
        }
    }

    @Test
    fun `op-17 a store of an older schema a live run keeps names the older Loop's run`() {
        open().close()
        setVersion(SqliteEventStore.SCHEMA_VERSION - 1)
        var asked = 0

        val failure =
            SqliteEventStore
                .openReadOnly(home, Redactor.NONE, running = { asked++ > -1 }, wait = 200.milliseconds)
                .exceptionOrNull()

        assertIs<StoreError.Unavailable>(failure)
        assertContains(failure.message.orEmpty(), "a run of an older Loop owns the store")
        assertContains(failure.message.orEmpty(), "Stop that run and start it again with this build")
        assertTrue(asked > 1, "the version is read again while the run is live, asked $asked times")
    }

    @Test
    fun `op-17 a store with no schema while a run stays live is still being created`() {
        Files.createDirectories(home)
        Files.createFile(home.resolve(SqliteEventStore.FILE_NAME))

        val failure = SqliteEventStore.openReadOnly(home, Redactor.NONE, running = { true }, wait = 200.milliseconds).exceptionOrNull()

        assertIs<StoreError.Unavailable>(failure)
        assertContains(failure.message.orEmpty(), "a run is still creating the store")
    }

    /** A connection to the store file in WAL mode, as a writer holds it. */
    private fun writer(): Connection =
        DriverManager.getConnection("jdbc:sqlite:${home.resolve(SqliteEventStore.FILE_NAME)}").also { c ->
            c.createStatement().use {
                it.execute("PRAGMA busy_timeout = 5000")
                it.execute("PRAGMA journal_mode = WAL")
            }
        }

    private fun setVersion(version: Int) {
        DriverManager.getConnection("jdbc:sqlite:${home.resolve(SqliteEventStore.FILE_NAME)}").use { c ->
            c.createStatement().use { it.execute("PRAGMA user_version = $version") }
        }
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
