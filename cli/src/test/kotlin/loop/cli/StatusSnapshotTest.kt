package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.ProjectId
import loop.core.operator.LineCounts
import loop.core.operator.SilentTrackerRow
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** op-15: the status snapshot a live `loop run` keeps for `loop status --line`. */
class StatusSnapshotTest {
    @TempDir
    lateinit var home: Path

    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val files by lazy { RunFiles(home, project) }
    private var now = Instant.parse("2026-12-16T12:00:00Z")
    private val clock =
        object : Clock {
            override fun now(): Instant = now
        }
    private var counts = Result.success(LineCounts(running = 1, waiting = 2, requests = 1, usd = 0.5, budgetUsd = 2.0))
    private val failures = mutableListOf<String>()

    private val writer by lazy {
        StatusSnapshotWriter(files.statusFile, RUN, clock, { it.replace("secret", "[redacted]") }, { counts }, { failures += it })
    }

    private fun written(): String = Files.readString(files.statusFile)

    @Test
    fun `a tick writes the counts, the redacted line, the run and the time, and the reader takes it while fresh`() {
        counts = Result.success(LineCounts(running = 1, waiting = 2, requests = 1, usd = 0.5, budgetUsd = null))
        val redacting =
            StatusSnapshotWriter(files.statusFile, RUN, clock, { it.replace("0.50", "[redacted]") }, { counts }, { failures += it })

        runBlocking { redacting.tick() }

        val text = written()
        assertTrue("\"run_id\":\"$RUN\"" in text && "\"ts\":\"$now\"" in text, text)
        assertTrue("\"running\":1" in text && "\"waiting\":2" in text && "\"approval_requests\":1" in text, text)
        assertTrue("\"spend_usd\":0.5" in text, text)
        val line = "Loop: 1 running, 2 waiting for you, \$[redacted] today"
        assertEquals(line, StatusSnapshots.fresh(files.statusFile, RUN, now))
        assertEquals(line, StatusSnapshots.fresh(files.statusFile, RUN, now + 90.seconds))
        assertNull(StatusSnapshots.fresh(files.statusFile, RUN, now + 91.seconds), "stale")
        assertNull(StatusSnapshots.fresh(files.statusFile, RUN, now - 60.seconds), "from the future")
        assertNull(StatusSnapshots.fresh(files.statusFile, "another-run", now), "of another run")
        assertNull(StatusSnapshots.fresh(home.resolve("missing.status.json"), RUN, now), "missing")
        Files.writeString(files.statusFile, "{not json")
        assertNull(StatusSnapshots.fresh(files.statusFile, RUN, now), "unreadable")
        assertEquals(emptyList(), failures)
    }

    @Test
    fun `an unchanged snapshot is written again only once the heartbeat is due, a changed one at once`() {
        runBlocking { writer.tick() }

        now += 10.seconds
        runBlocking { writer.tick() }
        assertTrue("\"ts\":\"${now - 10.seconds}\"" in written(), "nothing changed, nothing written")

        now += 25.seconds
        runBlocking { writer.tick() }
        assertTrue("\"ts\":\"$now\"" in written(), "the heartbeat rewrites it")

        now += 2.seconds
        counts = Result.success(LineCounts(running = 2, waiting = 2, requests = 1, usd = 0.5, budgetUsd = 2.0))
        runBlocking { writer.tick() }
        assertTrue("\"running\":2" in written() && "\"ts\":\"$now\"" in written(), written())
    }

    @Test
    fun `a count that fails is said once until one succeeds, and leaves the last snapshot`() {
        runBlocking { writer.tick() }
        counts = Result.failure(IllegalStateException("locked"))

        repeat(3) { runBlocking { writer.tick() } }

        assertEquals(1, failures.size, "$failures")
        assertTrue(failures.single().startsWith("cannot count the status line"), failures.single())
        assertTrue("\"running\":1" in written())
        counts = Result.success(LineCounts(running = 3, waiting = 0, requests = 0, usd = 0.0, budgetUsd = null))
        runBlocking { writer.tick() }
        counts = Result.failure(IllegalStateException("locked"))
        runBlocking { writer.tick() }
        assertEquals(2, failures.size, "a new failure after a success is said again")
    }

    @Test
    fun `the snapshot is no run file, and the end of the run removes it`() {
        val acquired = files.acquire(RunRecord.ofCurrentProcess(RUN, home.resolve("WORKFLOW.md")))
        val lock = (acquired as RunFiles.Acquired.Held).lock
        runBlocking { writer.tick() }

        assertEquals(listOf(files.runFile), RunFiles.all(home).map { it.runFile })

        lock.release()
        assertTrue(Files.notExists(files.statusFile))
    }

    private companion object {
        const val RUN = "5b2f0c3d-0000-4000-8000-000000000001"
    }

    @Test
    fun `a tracker that does not answer is a field of its own, absent when every tracker answers, and an older file still reads`() {
        runBlocking { writer.tick() }
        assertTrue("silent_trackers" !in written(), written())
        assertEquals("Loop: 1 running, 2 waiting for you, \$0.50 of \$2.00 today", StatusSnapshots.fresh(files.statusFile, RUN, now))

        val silent = SilentTrackerRow("gh", now, "refused secret")
        counts = counts.map { it.copy(silentTrackers = listOf(silent)) }
        runBlocking { writer.tick() }

        assertTrue(""""silent_trackers":[{"tracker":"gh","since":"$now","reason":"refused [redacted]"}]""" in written(), written())
        assertEquals(
            "Loop: 1 running, 2 waiting for you, \$0.50 of \$2.00 today, tracker gh does not answer",
            StatusSnapshots.fresh(files.statusFile, RUN, now),
        )
    }
}
