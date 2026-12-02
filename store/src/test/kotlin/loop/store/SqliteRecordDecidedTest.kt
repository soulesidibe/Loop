package loop.store

import kotlinx.coroutines.runBlocking
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * m5-30: [SqliteEventStore.recordDecided] reads some kinds and records what was decided from them in one write
 * transaction, so of two processes deciding at once, two answers to one approval request, the second reads the first.
 */
class SqliteRecordDecidedTest {
    @TempDir
    lateinit var tmp: Path

    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val at = Instant.parse("2026-12-02T10:00:00Z")

    private fun open(): SqliteEventStore =
        SqliteEventStore.open(tmp.resolve("loop-home"), Files.createDirectories(tmp.resolve("project")), Redactor.NONE).getOrThrow()

    /** Records `answered` unless one is there already; true when this call recorded it. */
    private fun answerOnce(
        store: SqliteEventStore,
        project: ProjectId,
    ): Boolean {
        var mine = false
        runBlocking {
            store
                .recordDecided(project, setOf("answered")) { events ->
                    mine = events.isEmpty()
                    if (mine) listOf(RecordedEvent(at, project, "answered")) else emptyList()
                }.getOrThrow()
        }
        return mine
    }

    @Test
    fun `the decide reads only the kinds asked and its events are recorded`() =
        runBlocking {
            open().use { store ->
                store.record(RecordedEvent(at, project, "other")).getOrThrow()
                var read = emptyList<RecordedEvent>()

                store
                    .recordDecided(project, setOf("answered")) { events ->
                        read = events
                        listOf(RecordedEvent(at, project, "answered", data = mapOf("n" to "1")))
                    }.getOrThrow()

                assertEquals(emptyList(), read)
                assertEquals(listOf(mapOf("n" to "1")), store.eventsOfKinds(project, setOf("answered")).getOrThrow().map { it.event.data })
            }
        }

    @Test
    fun `nothing is recorded when the decide throws`() =
        runBlocking {
            open().use { store ->
                val result =
                    runCatching {
                        store.recordDecided(project, setOf("answered")) {
                            throw IllegalStateException("no")
                        }
                    }

                assertTrue(result.isFailure)
                assertEquals(emptyList(), store.eventsOfKinds(project, setOf("answered")).getOrThrow())
            }
        }

    @Test
    fun `of two connections deciding at once, exactly one records`() {
        repeat(5) { round ->
            val project = ProjectId("round$round".padEnd(16, 'a'))
            val stores = listOf(open(), open())
            val pool = Executors.newFixedThreadPool(2)
            try {
                val start = CountDownLatch(1)
                val results =
                    stores.map { store ->
                        pool.submit<Boolean> {
                            start.await()
                            var mine = false
                            runBlocking {
                                store
                                    .recordDecided(project, setOf("answered")) { events ->
                                        Thread.sleep(5)
                                        mine = events.isEmpty()
                                        if (mine) listOf(RecordedEvent(at, project, "answered")) else emptyList()
                                    }.getOrThrow()
                            }
                            mine
                        }
                    }
                start.countDown()
                val recorded = results.map { it.get(30, TimeUnit.SECONDS) }

                assertEquals(1, recorded.count { it }, "round $round: $recorded")
                assertEquals(1, runBlocking { stores[0].eventsOfKinds(project, setOf("answered")).getOrThrow() }.size)
                assertTrue(!answerOnce(stores[1], project), "a later answer reads the first")
            } finally {
                pool.shutdownNow()
                stores.forEach { it.close() }
            }
        }
    }
}
