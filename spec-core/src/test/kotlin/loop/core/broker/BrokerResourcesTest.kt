package loop.core.broker

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.ResourceDeclaration
import loop.api.ResourceLockRows
import loop.api.ResourceLockStore
import loop.api.ResourceLockUpdate
import loop.api.RunId
import loop.core.resources.CommandOutcome
import loop.core.resources.ResourceCommands
import loop.core.resources.ResourceLocks
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Loop-160: the `read_only_check` of a release runs in `loop run`, so an attempt that sends releases at once must not
 * run more than one check of a resource at a time; and a call once the attempt ended changes no lock.
 */
class BrokerResourcesTest {
    private val clock =
        object : Clock {
            override fun now(): Instant = Instant.parse("2026-12-02T10:00:00Z")
        }

    private class MemoryStore : ResourceLockStore {
        var rows = ResourceLockRows()

        override suspend fun resourceLockRows() = Result.success(rows)

        override suspend fun <T> updateResourceLocks(change: (ResourceLockRows) -> ResourceLockUpdate<T>): Result<T> {
            val update = change(rows)
            rows = update.rows
            return Result.success(update.value)
        }
    }

    private val sink =
        object : EventSink {
            override suspend fun record(event: RecordedEvent): Result<Unit> = Result.success(Unit)
        }

    private val store = MemoryStore()
    private val locks = ResourceLocks(store, sink, clock, RunId("r1"))
    private val resource = ResourceDeclaration(kind = "avd", id = "api35", readOnlyCheck = "check")
    private val grant =
        AttemptGrant(
            projectId = ProjectId("p1"),
            runId = RunId("r1"),
            attemptId = AttemptId("a1"),
            issueId = "default:t-1",
            issueIdentifier = "t-1",
            attemptDir = Path.of("/nonexistent"),
            definedStates = listOf("review"),
            resources = listOf(resource),
        )

    private var running = 0
    private var most = 0
    private var checks = 0

    /** A slow check that always finds a difference, so every release runs it and keeps the lock. */
    private val commands =
        ResourceCommands { _, _ ->
            running++
            checks++
            most = maxOf(most, running)
            delay(1_000)
            running--
            CommandOutcome(1, "dirty")
        }

    private val resources = BrokerResources({ locks }, { false }, commands)

    @Test
    fun `concurrent releases of one resource run its check one at a time`() =
        runTest {
            val gate = AttemptGate()
            resources.request(grant, "api35", Redactor.NONE, gate)
            locks.prepared(store.rows.locks.single(), Result.success(mapOf("serial" to "emulator-5554"))).getOrThrow()

            val answers = List(RELEASES) { async { resources.release(grant, "api35", Redactor.NONE, gate) } }.awaitAll()

            assertEquals(RELEASES, checks)
            assertEquals(1, most, "checks of one resource ran at once")
            assertTrue(answers.all { it.error == "read_only_check_failed" }, "$answers")
        }

    @Test
    fun `a request once the attempt ended takes no lock`() =
        runTest {
            val gate = AttemptGate()
            gate.close()

            val answer = resources.request(grant, "api35", Redactor.NONE, gate)

            assertEquals("ended", answer.error)
            assertEquals(emptyList(), store.rows.locks)
            assertEquals(emptyList(), store.rows.queue)
        }

    private companion object {
        const val RELEASES = 5
    }
}
