package loop.store

import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.LedgerAttempt
import loop.api.LedgerSetup
import loop.api.LedgerTokens
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * op-15: the indexes of schema version 11, the migration that adds them to a store of version 10, and the reads of the
 * operator's status line, which look up the live run's events and the day's costs through them, never by a scan.
 */
class SqliteOperatorReadsTest {
    @TempDir
    lateinit var tmp: Path

    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val now = Instant.parse("2026-12-16T12:00:00Z")
    private val home get() = tmp.resolve("loop-home")
    private val url get() = "jdbc:sqlite:${home.resolve(SqliteEventStore.FILE_NAME)}"

    private fun open(): SqliteEventStore =
        SqliteEventStore.open(home, Files.createDirectories(tmp.resolve("project")), Redactor.NONE).getOrThrow()

    private fun event(
        kind: String,
        run: String,
        issue: String = "t-1",
        minutesAgo: Int = 1,
    ) = RecordedEvent(
        ts = now - minutesAgo.minutes,
        projectId = project,
        kind = kind,
        runId = RunId(run),
        issueId = issue,
        attemptId = AttemptId("$run-$issue"),
    )

    private fun attempt(
        id: String,
        finishedAt: Instant,
        costUsd: Double?,
        projectId: ProjectId = project,
    ) = LedgerAttempt(
        projectId = projectId,
        runId = RunId("r"),
        issueId = "t-$id",
        identifier = "t-$id",
        attemptId = AttemptId(id),
        setup = LedgerSetup("files", null, "command", null, "t".repeat(64), null),
        startedAt = finishedAt - 1.hours,
        finishedAt = finishedAt,
        outcome = "succeeded",
        reason = null,
        turns = 1,
        issueState = "review",
        tokens = LedgerTokens(10, 0, 0, 0),
        costUsd = costUsd,
        checks = null,
        guards = null,
        verdict = null,
    )

    private fun <T> connection(block: (Connection) -> T): T = DriverManager.getConnection(url).use(block)

    private fun Connection.strings(sql: String): List<String> =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    private fun indexes(): Set<String> = connection { it.strings("SELECT name FROM sqlite_master WHERE type = 'index'").toSet() }

    /** The plan SQLite makes of [sql], its parameters all bound to text, one detail per line. */
    private fun plan(sql: String): List<String> =
        connection { c ->
            c.prepareStatement("EXPLAIN QUERY PLAN $sql").use { st ->
                repeat(sql.count { it == '?' }) { st.setString(it + 1, "x") }
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString("detail")) } }
            }
        }

    @Test
    fun `a store of version 10 is migrated to 11 with the three indexes and keeps every row`() =
        runTest {
            open().use { store ->
                store.record(event("attempt_started", "r-1")).getOrThrow()
                store.recordAttempt(attempt("a-1", now - 1.hours, 0.5)).getOrThrow()
            }
            connection { c ->
                c.createStatement().use { st ->
                    NEW_INDEXES.forEach { st.execute("DROP INDEX $it") }
                    st.execute("PRAGMA user_version = 10")
                }
            }
            assertTrue(NEW_INDEXES.none { it in indexes() }, "the store is set back to version 10")

            open().use { store ->
                assertEquals(listOf("attempt_started"), store.eventsForIssue(project, "t-1").getOrThrow().map { it.event.kind })
                assertEquals(1, store.attemptRowsSince(project, now - 24.hours).getOrThrow().size)
            }

            assertEquals(11, SqliteEventStore.SCHEMA_VERSION)
            assertEquals("11", connection { it.strings("PRAGMA user_version").single() })
            assertTrue(indexes().containsAll(NEW_INDEXES), "${indexes()}")
            SqliteEventStore.openReadOnly(home, Redactor.NONE).getOrThrow().close()
        }

    @Test
    fun `the operator's reads look up the events and the attempts by index, never by a scan of the table`() {
        open().close()

        val plans =
            mapOf(
                "kinds" to plan(SqliteEventStore.kindsSql(2)),
                "run kinds" to plan(SqliteEventStore.runKindsSql(2)),
                "costs since" to plan(SqliteEventStore.COSTS_SINCE),
                "attempts since" to plan(SqliteEventStore.ATTEMPTS_SINCE),
            )

        assertTrue(plans.getValue("kinds").any { "USING INDEX events_project_kind" in it }, "${plans["kinds"]}")
        assertTrue(plans.getValue("run kinds").any { "USING INDEX events_project_run_kind" in it }, "${plans["run kinds"]}")
        assertTrue(plans.getValue("costs since").any { "attempts_project_finished" in it }, "${plans["costs since"]}")
        assertTrue(plans.getValue("attempts since").any { "attempts_project_finished" in it }, "${plans["attempts since"]}")
        plans.forEach { (name, details) ->
            assertTrue(details.none { it.startsWith("SCAN") }, "$name scans: $details")
        }
    }

    @Test
    fun `the events of one run come in recording order, those of the other runs left out`() =
        runTest {
            open().use { store ->
                store.record(event("attempt_started", "old", "t-1", 50)).getOrThrow()
                store.record(event("turn_started", "old", "t-1", 49)).getOrThrow()
                store.record(event("attempt_started", "live", "t-2", 20)).getOrThrow()
                store.record(event("usage", "live", "t-2", 19)).getOrThrow()
                store.record(event("turn_started", "live", "t-2", 18)).getOrThrow()
                store.record(event("attempt_finished", "live", "t-2", 10)).getOrThrow()

                val read = store.eventsOfKindsInRun(project, RunId("live"), setOf("turn_started", "usage")).getOrThrow()

                assertEquals(listOf("usage", "turn_started"), read.map { it.event.kind })
                assertTrue(read.all { it.event.runId == RunId("live") })
                assertEquals(read.map { it.seq }.sorted(), read.map { it.seq })
                assertEquals(emptyList(), store.eventsOfKindsInRun(project, RunId("live"), emptySet()).getOrThrow())
            }
        }

    @Test
    fun `the costs since an instant are those of the project's attempts that finished after it, to the nanosecond`() =
        runTest {
            val since = Instant.parse("2026-12-15T12:00:00.500Z")
            open().use { store ->
                store.recordAttempt(attempt("a-1", since + 1.minutes, 0.25)).getOrThrow()
                store.recordAttempt(attempt("a-2", Instant.parse("2026-12-15T12:00:00.500000001Z"), 1.0)).getOrThrow()
                store.recordAttempt(attempt("a-3", since, 4.0)).getOrThrow()
                store.recordAttempt(attempt("a-4", Instant.parse("2026-12-15T12:00:00.2Z"), 8.0)).getOrThrow()
                store.recordAttempt(attempt("a-5", since + 2.minutes, null)).getOrThrow()
                store.recordAttempt(attempt("a-6", since + 3.minutes, 16.0, ProjectId("bbbbbbbbbbbbbbbb"))).getOrThrow()

                val costs = store.finishedCostsSince(project, since).getOrThrow()

                assertEquals(listOf(0.25, 1.0, null), costs)
            }
        }

    private companion object {
        val NEW_INDEXES = setOf("events_project_kind", "events_project_run_kind", "attempts_project_finished")
    }
}
