package loop.core.audit

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import loop.api.AttemptId
import loop.api.DeliveryExecutor
import loop.api.EventSink
import loop.api.RecordedEvent
import loop.core.delivery.MergeCheck
import loop.core.events.BaseFetched
import loop.core.events.Delivery
import loop.core.events.PolicyDenied
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.events.Verdict
import java.util.concurrent.ConcurrentHashMap

/**
 * What the audit reads of a run (m5-27), in memory, fed by every event the run records ([watching]) before the store sees
 * it, so a failed store write hides nothing from the audit. Per attempt [open] since its snapshot, until [forget]: its
 * `policy_denied`, `sandbox_denied`, `sandbox_denials_incomplete`, `verdict` and `base_fetched` events. Run wide: the
 * commit Loop last wrote at each `refs/loop/base/<base>`, by a fetch of this run.
 *
 * Every base fetch of the run goes through [baseFetch] ([fetching]), which holds one lock over the fetch and sets the
 * commit it wrote before it lets go; an audit reads the project's refs and compares them inside [readingBases], under the
 * same lock. So an audit never reads a ref a fetch of this run is writing, and every base ref it reads is at the commit
 * [lastBaseWrite] gives, or was moved by something else than a fetch of this run. A base ref written by another process
 * on the same repository is not covered (`docs/spec-decisions.md`).
 */
class AuditTrail {
    private val attempts = ConcurrentHashMap<AttemptId, MutableList<RecordedEvent>>()
    private val baseWrites = ConcurrentHashMap<String, String>()
    private val bases = Mutex()

    /** Starts keeping the events of [attemptId]. */
    fun open(attemptId: AttemptId) {
        attempts.putIfAbsent(attemptId, mutableListOf())
    }

    /** Drops what was kept of [attemptId], at its end. */
    fun forget(attemptId: AttemptId) {
        attempts.remove(attemptId)
    }

    /** Reads one recorded [event]. */
    fun saw(event: RecordedEvent) {
        if (event.kind !in KEPT) return
        if (event.kind == BaseFetched.name) {
            val base = event.data[Delivery.BASE]
            val sha = event.data[Delivery.SHA]
            if (base != null && sha != null) baseWrites[MergeCheck.baseRef(base)] = sha
        }
        val kept = event.attemptId?.let { attempts[it] } ?: return
        synchronized(kept) { kept += event }
    }

    /** The kept events of [attemptId], in recording order; none for an attempt not [open]. */
    fun events(attemptId: AttemptId): List<RecordedEvent> {
        val kept = attempts[attemptId] ?: return emptyList()
        return synchronized(kept) { kept.toList() }
    }

    /** The commit Loop last wrote at [ref] in this run, by a base fetch, null when it wrote none. */
    fun lastBaseWrite(ref: String): String? = baseWrites[ref]

    /**
     * Runs [fetch], the fetch of [base] that writes `refs/loop/base/<base>`, under the lock of [readingBases], and on
     * success sets the commit it fetched as Loop's last write of that ref before the lock is let go. A null [base] (no
     * pull request delivery) still holds the lock and sets nothing.
     */
    suspend fun baseFetch(
        base: String?,
        fetch: suspend () -> Result<String>,
    ): Result<String> =
        bases.withLock {
            fetch().onSuccess { sha -> if (base != null) baseWrites[MergeCheck.baseRef(base)] = sha }
        }

    /** Runs [read], an audit's read of the project's refs and their compare with [lastBaseWrite], with no fetch writing. */
    suspend fun <T> readingBases(read: suspend () -> T): T = bases.withLock { read() }

    /** [executor] whose [DeliveryExecutor.fetchBase] of [base] goes through [baseFetch], every other call as it is. */
    fun fetching(
        executor: DeliveryExecutor,
        base: String?,
    ): DeliveryExecutor =
        object : DeliveryExecutor by executor {
            override suspend fun fetchBase(): Result<String> = baseFetch(base) { executor.fetchBase() }
        }

    /** [sink] with every event read here first. */
    fun watching(sink: EventSink): EventSink =
        object : EventSink {
            override suspend fun record(event: RecordedEvent): Result<Unit> {
                saw(event)
                return sink.record(event)
            }
        }

    private companion object {
        val KEPT = setOf(PolicyDenied.name, SandboxDenied.name, SandboxDenialsIncomplete.name, Verdict.name, BaseFetched.name)
    }
}
