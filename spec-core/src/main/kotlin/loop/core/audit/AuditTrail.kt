package loop.core.audit

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import loop.api.AttemptId
import loop.api.DeliveryExecutor
import loop.api.EventSink
import loop.api.RecordedEvent
import loop.core.approvals.ApprovalTransaction
import loop.core.delivery.MergeCheck
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.BaseFetched
import loop.core.events.BranchPushed
import loop.core.events.NetworkRefused
import loop.core.events.PolicyDenied
import loop.core.events.PullRequestMerged
import loop.core.events.PullRequestOpened
import loop.core.events.PullRequestUpdated
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.events.Verdict
import java.util.concurrent.ConcurrentHashMap

/**
 * What the audit reads of a run (m5-27), in memory, fed by every event the run records ([watching]) before the store sees
 * it, so a failed store write hides nothing from the audit. Per attempt [open] since its snapshot, until [forget]: its
 * `policy_denied`, `sandbox_denied`, `sandbox_denials_incomplete`, `network_refused`, `approval_requested_mid_run`
 * (Loop-291), `verdict` and `base_fetched` events. Per issue, for the whole run, whatever the attempt: Loop's own
 * deliveries, its `branch_pushed`, `pull_request_opened`, `pull_request_updated` and `pull_request_merged` events
 * ([delivered], m5-29). Run wide: where each base fetch of the run wrote `refs/loop/base/<base>` ([baseWrites]).
 *
 * Every base fetch of the run goes through [baseFetch] ([fetching]), which sets the commit it wrote before it counts as
 * ended. A fetch starts only while no audit is in [readingBases], and [readingBases] waits until no fetch is in flight and
 * keeps new ones from starting until its read is done. So what an audit reads in [readingBases] is never a ref a fetch of
 * this run is writing: a base ref there is at a commit [baseWrites] names, or something else than a fetch of this run
 * moved it. Fetches never wait for each other here. A fetch that did not succeed (failed, timed out, cancelled) may have
 * written the ref all the same: the ref's write is then unknown ([baseUnknown]) until a later fetch of it succeeds. One
 * fetch that hangs holds an audit in [readingBases], and that audit holds every fetch that would start, until the git
 * timeouts end the hung one. A base ref written by another process on the same repository is not covered
 * (`docs/spec-decisions.md`).
 */
class AuditTrail {
    private val attempts = ConcurrentHashMap<AttemptId, MutableList<RecordedEvent>>()

    /** Loop's delivery events of each issue in this run, by issue id. */
    private val deliveries = ConcurrentHashMap<String, MutableList<RecordedEvent>>()

    /** Held by an audit while it reads the base refs, and by a fetch only to start. */
    private val reading = Mutex()

    /** The base fetches in flight. */
    private val inFlight = MutableStateFlow(0)

    /** The writes of the base refs, all under its own lock. */
    private val writes = BaseWrites()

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
        if (event.kind in DELIVERIES) {
            event.issueId?.let { issueId ->
                val kept = deliveries.computeIfAbsent(issueId) { mutableListOf() }
                synchronized(kept) { kept += event }
            }
        }
        if (event.kind !in KEPT) return
        val kept = event.attemptId?.let { attempts[it] } ?: return
        synchronized(kept) { kept += event }
    }

    /** The kept events of [attemptId], in recording order; none for an attempt not [open]. */
    fun events(attemptId: AttemptId): List<RecordedEvent> {
        val kept = attempts[attemptId] ?: return emptyList()
        return synchronized(kept) { kept.toList() }
    }

    /** Loop's delivery events of [issueId] in this run, in recording order, whatever their attempt (m5-29). */
    fun delivered(issueId: String): List<RecordedEvent> {
        val kept = deliveries[issueId] ?: return emptyList()
        return synchronized(kept) { kept.toList() }
    }

    /**
     * The commits the last base fetches of this run wrote at [ref], empty when none wrote it. One commit, unless fetches of
     * [ref] overlapped: the commit of each, since the one whose write came last cannot be told.
     */
    fun baseWrites(ref: String): Set<String> = writes.of(ref)

    /**
     * True when a base fetch of this run that did not succeed may have written [ref] since the last one that did, so
     * where [ref] is cannot be told from Loop's writes.
     */
    fun baseUnknown(ref: String): Boolean = writes.unknown(ref)

    /**
     * Runs [fetch], the fetch of [base] that writes `refs/loop/base/<base>`, once no audit is in [readingBases]. On success
     * the commit it fetched is in [baseWrites] before the fetch counts as ended; on a failure or a cancel the ref's write
     * is unknown ([baseUnknown]). A null [base] (no pull request delivery) writes nothing it could tell.
     */
    suspend fun baseFetch(
        base: String?,
        fetch: suspend () -> Result<String>,
    ): Result<String> {
        val ref = base?.let(MergeCheck::baseRef)
        reading.withLock {
            inFlight.update { it + 1 }
            writes.started(ref)
        }
        var succeeded = false
        try {
            return fetch().onSuccess { sha ->
                writes.wrote(ref, sha)
                succeeded = true
            }
        } finally {
            writes.ended(ref, succeeded)
            inFlight.update { it - 1 }
        }
    }

    /**
     * Runs [read], an audit's read of the project's refs and their compare with [baseWrites], once no base fetch is in
     * flight, and with none starting until it is done.
     */
    suspend fun <T> readingBases(read: suspend () -> T): T =
        reading.withLock {
            inFlight.first { it == 0 }
            read()
        }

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

    /**
     * [transaction] with every event it recorded read here once it committed (Loop-504): a `request_approval` answered by
     * reuse ([loop.core.approvals.ApprovalRequests]) is written in it, not through a sink, and the audit reads its request
     * as it reads any other. A transaction that failed recorded nothing, so nothing is read.
     */
    fun watching(transaction: ApprovalTransaction): ApprovalTransaction =
        ApprovalTransaction { projectId, decide ->
            var written: List<RecordedEvent> = emptyList()
            transaction
                .run(projectId) { events -> decide(events).also { written = it } }
                .onSuccess { written.forEach(::saw) }
        }

    /**
     * Where the base fetches wrote each ref. The fetches of a ref in flight together form a group, whose commits replace
     * those of the last group once its last fetch ended; a group whose every fetch failed leaves them. A group with a
     * fetch that did not succeed leaves the ref's write unknown, a group whose every fetch succeeded makes it known.
     */
    private class BaseWrites {
        private val last = mutableMapOf<String, Set<String>>()
        private val fetching = mutableMapOf<String, Int>()
        private val group = mutableMapOf<String, MutableSet<String>>()
        private val groupFailed = mutableSetOf<String>()
        private val unknown = mutableSetOf<String>()

        @Synchronized
        fun of(ref: String): Set<String> = last[ref].orEmpty()

        @Synchronized
        fun unknown(ref: String): Boolean = ref in unknown || ref in groupFailed

        @Synchronized
        fun started(ref: String?) {
            ref ?: return
            val running = fetching[ref] ?: 0
            if (running == 0) group[ref] = mutableSetOf()
            fetching[ref] = running + 1
        }

        @Synchronized
        fun wrote(
            ref: String?,
            sha: String,
        ) {
            ref ?: return
            group[ref]?.add(sha.lowercase())
        }

        @Synchronized
        fun ended(
            ref: String?,
            succeeded: Boolean,
        ) {
            ref ?: return
            if (!succeeded) groupFailed += ref
            val running = (fetching[ref] ?: 1) - 1
            if (running > 0) {
                fetching[ref] = running
                return
            }
            fetching.remove(ref)
            group.remove(ref)?.takeIf { it.isNotEmpty() }?.let { last[ref] = it }
            if (groupFailed.remove(ref)) unknown += ref else unknown -= ref
        }
    }

    private companion object {
        val KEPT =
            setOf(
                PolicyDenied.name,
                SandboxDenied.name,
                SandboxDenialsIncomplete.name,
                NetworkRefused.name,
                ApprovalRequestedMidRun.name,
                Verdict.name,
                BaseFetched.name,
            )
        val DELIVERIES = setOf(BranchPushed.name, PullRequestOpened.name, PullRequestUpdated.name, PullRequestMerged.name)
    }
}
