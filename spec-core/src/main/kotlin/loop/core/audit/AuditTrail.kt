package loop.core.audit

import loop.api.AttemptId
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
 * commit Loop last wrote at each `refs/loop/base/<base>`, as the `base_fetched` events of every attempt and merge check
 * say, so a base another attempt fetched in the meantime is never taken for an agent's write.
 */
class AuditTrail {
    private val attempts = ConcurrentHashMap<AttemptId, MutableList<RecordedEvent>>()
    private val baseWrites = ConcurrentHashMap<String, String>()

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
