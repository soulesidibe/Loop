package loop.core.broker

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Loop-160: what the broker keeps of one attempt, on a fake clock, so the rate limit test never depends on how fast
 * the runner is.
 */
class AttemptLedgerTest {
    private val start = Instant.parse("2026-12-02T10:00:00Z")

    @Test
    fun `the rate limit admits 120 requests in 10 s, refuses the next until the window moves, and records one refusal per window`() {
        val ledger = AttemptLedger()

        repeat(BrokerRules.RATE_LIMIT) { assertEquals(AttemptLedger.Admission.Admitted, ledger.admit(start + it.milliseconds)) }

        assertEquals(AttemptLedger.Admission.Limited(record = true), ledger.admit(start + 1.seconds))
        assertEquals(AttemptLedger.Admission.Limited(record = false), ledger.admit(start + 2.seconds))
        assertEquals(AttemptLedger.Admission.Limited(record = false), ledger.admit(start + 9.seconds))
        // The first arrival leaves the window 10 s after it came, so one more request is admitted.
        assertEquals(AttemptLedger.Admission.Admitted, ledger.admit(start + 10.seconds))
        // The window is full again and starts at the second arrival now: its first refusal is recorded.
        assertEquals(AttemptLedger.Admission.Limited(record = true), ledger.admit(start + 10.seconds))
    }

    @Test
    fun `a refusal or a replay of one reason is recorded once per window`() {
        val ledger = AttemptLedger()

        assertTrue(ledger.records("invalid_request_id", start))
        assertEquals(false, ledger.records("invalid_request_id", start + 1.seconds))
        assertTrue(ledger.records("replayed", start + 1.seconds), "another reason has a window of its own")
        assertEquals(false, ledger.records("invalid_request_id", start + 9.seconds))
        assertTrue(ledger.records("invalid_request_id", start + 10.seconds))
    }

    @Test
    fun `a settled reply is replayed, and a transient one is dropped so a retry runs again`() =
        runTest {
            val ledger = AttemptLedger()
            val kept = BrokerReply(ok = true, issue = "t-1")
            val transient = BrokerReply.refused("the broker failed. Nothing queued.", BrokerReply.EXIT_FAILURE)

            assertEquals(AttemptLedger.Replay.First, ledger.replayOf("a"))
            ledger.settle("a", kept, keep = true)
            assertEquals(AttemptLedger.Replay.First, ledger.replayOf("b"))
            ledger.settle("b", transient, keep = false)

            assertEquals(AttemptLedger.Replay.Of(kept), ledger.replayOf("a"))
            assertEquals(AttemptLedger.Replay.First, ledger.replayOf("b"), "a transient failure stays in the replay cache")
        }

    @Test
    fun `a replay of a request in flight waits for its reply, transient or not`() =
        runBlocking {
            val ledger = AttemptLedger()
            assertEquals(AttemptLedger.Replay.First, ledger.replayOf("a"))
            val replay = async(Dispatchers.Default) { ledger.replayOf("a") }
            val transient = BrokerReply.refused("the broker failed. Nothing queued.", BrokerReply.EXIT_FAILURE)
            Thread.sleep(100)

            ledger.settle("a", transient, keep = false)

            assertEquals(AttemptLedger.Replay.Of(transient), replay.await())
        }

    @Test
    fun `a write of a closed attempt is refused, and the close waits for a write in flight`() =
        runBlocking {
            val ledger = AttemptLedger()
            val inside = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val write =
                async(Dispatchers.Default) {
                    ledger.gate.write {
                        inside.complete(Unit)
                        release.await()
                        "queued"
                    }
                }
            inside.await()
            val closing = async(Dispatchers.Default) { ledger.gate.close(5.seconds) }
            Thread.sleep(100)
            assertEquals(false, closing.isCompleted, "the close returned while a write was in flight")

            release.complete(Unit)
            closing.await()

            assertEquals("queued", write.await())
            assertNull(ledger.gate.write { "late" }, "a write after the close ran")
        }

    @Test
    fun `a forgotten attempt gets no new ledger, so a late request finds it ended`() =
        runTest {
            val ledgers = AttemptLedgers()
            val attempt = AttemptId("a1")
            val first = assertNotNull(ledgers.of(attempt))

            ledgers.forget(attempt)

            assertNull(ledgers.of(attempt))
            assertIs<AttemptLedger>(first)
            assertNull(first.gate.write { "late" }, "the ledger of a forgotten attempt still takes writes")
        }

    @Test
    fun `a forgotten attempt id is dropped once no request can still be on its way, so the ids stay bounded`() {
        var now = start
        val ledgers =
            AttemptLedgers(
                object : Clock {
                    override fun now(): Instant = now
                },
            )
        ledgers.forget(AttemptId("a1"))
        ledgers.forget(AttemptId("a2"))
        assertEquals(2, ledgers.forgottenCount)

        now = start + AttemptLedgers.FORGOTTEN_KEEP + 1.seconds
        ledgers.forget(AttemptId("a3"))

        assertEquals(1, ledgers.forgottenCount, "the ids forgotten long ago are still kept")
        assertNull(ledgers.of(AttemptId("a3")))
    }
}
