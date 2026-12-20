package loop.core.waiting

import loop.api.ProjectId
import loop.api.ReadComment
import loop.api.WaitDecision
import loop.api.WaitReason
import loop.api.WaitingIssues
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/**
 * The refusal of a decision the store did not write because the comment that made it was read for an earlier wait of
 * the issue (op-11): the store holds a newer wait, open to a decision, which the comment was not written for. A whole
 * clause, its subject the comment.
 */
const val EARLIER_WAIT: String = "it was written for an earlier wait"

/**
 * The waits of one project (m2-04, m2-24, m2-26, m4-31): the `Waiting(verify | approval | merge | ask)` records in the [store]
 * and their transitions, with the copy in memory that decides for this process. Built per project from the store,
 * so the orchestrator, `loop approve`, `loop answer`, `loop send-back` and `loop status` share it (ADR 0001); it does not do the work a wait waits
 * for: running checks and delivering stay with the orchestrator, merging is `loop.core.merge` (bl-85).
 *
 * The store is the source of truth, read once per tick by [read]: [current] then shows that read plus every write
 * made through this object since, the store as a read now would show it. The memory, [isBusy] and
 * [awaitsApproval], is what this process holds: a wait it could not write still keeps its issue waiting here, and a
 * store that cannot be read changes nothing in it. A store that throws is a failed [Result], like one that fails.
 * Not thread safe: like the orchestrator, it is used from one coroutine at a time.
 */
class Waits(
    private val store: WaitingIssues,
    private val projectId: ProjectId,
    /**
     * Told of each wait this object's memory lets go of or replaces (op-11), the store's new read included, so the
     * comments it read are known after it ended, even when its decision event was not recorded.
     */
    private val left: (Wait) -> Unit = {},
) {
    /** What each issue waits for in this process, by issue id. */
    private val held = mutableMapOf<String, WaitReason>()

    /**
     * The issues whose merge work runs now (m2-26), each true when the run holds an agent slot: one that started in
     * phase `check`, not one that started in phase `merge` (bl-173).
     */
    private val checking = mutableMapOf<String, Boolean>()

    /** The last read of the store, by issue id in the order it gave, plus the writes made through this object since. */
    private var stored = LinkedHashMap<String, Wait>()

    /** The ids of the issues waiting in this process: never dispatched, their retries never fire. */
    val busy: Set<String> get() = held.keys.toSet()

    /** The ids of the issues whose verification runs in this process (m4-17): their area stays busy. */
    val verifying: Set<String> get() = held.filterValues { it == WaitReason.Verify }.keys.toSet()

    /** True while [issueId] waits in this process, for any reason. */
    fun isBusy(issueId: String): Boolean = issueId in held

    /** What [issueId] waits for in this process, null when it does not wait (Loop-538). */
    fun reasonOf(issueId: String): WaitReason? = held[issueId]

    /** The stored wait of [issueId], null when the last read and the writes since have none (Loop-538). */
    fun storedOf(issueId: String): Wait? = stored[issueId]

    /** True while [issueId] waits for approval in this process (m2-24). */
    fun awaitsApproval(issueId: String): Boolean = held[issueId] == WaitReason.Approval

    /**
     * Reads every wait of the project from the store, once per tick. An approval, a merge or an ask wait keeps its issue
     * waiting from then on, a verify wait only once its own path resumes it ([hold]). An answered ask wait (m4-52) and a
     * sent back approval wait (m4-32) let their issue go, even one this process held: they wait for its dispatch, not
     * for a human. A failed read shows no wait in [current] for this tick and changes nothing in memory.
     */
    suspend fun read(): Result<List<Wait>> {
        val read = guarded { store.waitingIssues(projectId) }.map { records -> records.map(Wait::of) }
        if (read.isSuccess) stored.values.forEach(left)
        stored = LinkedHashMap()
        read.getOrNull()?.forEach { wait ->
            stored[wait.issueId] = wait
            if (wait is Wait.Approval || wait is Wait.Merge || wait is Wait.Ask) hold(wait)
        }
        return read
    }

    /**
     * True when the verify wait [wait] became an approval wait (m2-24): its issue waits for approval in this process, or
     * the store, as [current] shows it, holds the approval wait of the same attempt. A `loop send-back` read since lets the
     * issue go in memory while that row stays the human's decision, so it is kept for the dispatch (bl-257).
     */
    fun becameApproval(wait: Wait.Verify): Boolean =
        awaitsApproval(wait.issueId) ||
            wait.attemptId?.let { attempt -> (stored[wait.issueId] as? Wait.Approval)?.attemptId == attempt } == true

    /** The answered ask wait of [issueId] in the last [read] (m4-52), null when it has none. */
    fun answered(issueId: String): Wait.Ask? = (stored[issueId] as? Wait.Ask)?.takeIf { it.answered }

    /** The sent back approval wait of [issueId] in the last [read] (m4-32), null when it has none. */
    fun sentBack(issueId: String): Wait.Approval? = (stored[issueId] as? Wait.Approval)?.takeIf { it.sentBack }

    /** The waits of the last [read], of [reason] when given, with the writes made since. */
    fun current(reason: WaitReason? = null): List<Wait> = stored.values.filter { reason == null || it.reason == reason }

    /**
     * Keeps the issue of [wait] waiting in this process, for the wait's reason, without writing the store. An answered
     * ask wait (m4-52) and a sent back approval wait (m4-32) let it go instead, but for a sent back wait whose merge work
     * still runs (Loop-560): its issue waits until that work stopped, so no attempt runs in the workspace meanwhile.
     */
    fun hold(wait: Wait) {
        val sentBack = wait is Wait.Approval && wait.sentBack && wait.issueId !in checking
        if ((wait is Wait.Ask && wait.answered) || sentBack) {
            held -= wait.issueId
            return
        }
        held[wait.issueId] = wait.reason
    }

    /** Lets [issueId] go in this process, without writing the store: its stored wait, if any, is the next start's. */
    fun forget(issueId: String) {
        held -= issueId
    }

    /**
     * Writes [wait] to the store, replacing the issue's record, then holds it for its reason, written or not: a
     * transition from one reason to another is one call. The write's failure, which the caller logs.
     */
    suspend fun save(wait: Wait): Result<Unit> {
        val written = guarded { store.startWaiting(wait.toRecord()) }
        if (written.isSuccess) keep(wait.issueId, wait)
        hold(wait)
        return written
    }

    /** Removes the wait of [wait]'s issue from the store, then lets the issue go, removed or not. The removal's failure. */
    suspend fun end(wait: Wait): Result<Unit> {
        val ended = guarded { store.endWaiting(projectId, wait.issueId) }
        if (ended.isSuccess) drop(wait.issueId)
        held -= wait.issueId
        return ended
    }

    /**
     * Ends the approval wait of [wait]'s issue only when the store still holds it neither approved nor sent back (bl-224),
     * through the store's own [WaitingIssues.endUndecidedApproval], one transaction in a store that has one. True when it
     * ended, or when the store holds no wait of the issue: the issue then goes, as after [end]. False when a `loop approve`
     * or a `loop send-back` decided it since it was read: the decided wait is kept, in [current] too, and holds its issue
     * as [hold] says. A failure changes nothing.
     */
    suspend fun endUndecided(wait: Wait.Approval): Result<Boolean> =
        guarded { store.endUndecidedApproval(projectId, wait.issueId) }.map { record ->
            val found = record?.let(Wait::of)
            if (found is Wait.Approval && (found.approved || found.sentBack)) {
                keep(wait.issueId, found)
                hold(found)
                return@map false
            }
            if (found == null || found is Wait.Approval) {
                drop(wait.issueId)
                held -= wait.issueId
                return@map true
            }
            // Another reason now, such as a merge wait: it is not this wait any more, so it is kept.
            keep(wait.issueId, found)
            hold(found)
            false
        }

    /**
     * Replaces the approval wait [read] by [replacement], or ends it when [replacement] is null, only while the store
     * still holds [read] as it was read, same decision included (bl-250), through the store's own
     * [WaitingIssues.replaceApproval], one transaction in a store that has one. True when it was written, or, for an end,
     * when the store holds no wait of the issue any more: memory then follows as after [save] or [end]. False when the
     * store holds another wait, such as one a `loop send-back` or a `loop approve` decided since the read, or holds none
     * for a replacement: the stored wait is kept and adopted, in [current] too, and holds its issue as [hold] says, and no
     * wait lets its issue go. A failure changes nothing in the store, and memory follows the write as [save] and [end]
     * do: the replacement holds its issue, an end lets it go.
     */
    suspend fun replaceApproval(
        read: Wait.Approval,
        replacement: Wait?,
    ): Result<Boolean> {
        val written = guarded { store.replaceApproval(read.toRecord(), replacement?.toRecord()) }
        if (written.isFailure) {
            if (replacement == null) held -= read.issueId else hold(replacement)
            return written.map { false }
        }
        val found = written.getOrThrow()?.let(Wait::of)
        adopt(read.issueId, found)
        return Result.success(found == replacement)
    }

    /**
     * Replaces the unanswered ask wait [read] by [replacement] only while the store still holds it as it was read (op-01),
     * through the store's own [WaitingIssues.replaceAsk], one transaction in a store that has one. True when it was
     * written, [current] then showing it. False when the store holds another wait, such as one a `loop answer` answered
     * since, or none: the stored wait is adopted as [replaceApproval] does. A failure changes nothing.
     */
    suspend fun replaceAsk(
        read: Wait.Ask,
        replacement: Wait.Ask,
    ): Result<Boolean> =
        guarded { store.replaceAsk(read.toRecord(), replacement.toRecord()) }.map { record ->
            val found = record?.let(Wait::of)
            adopt(read.issueId, found)
            found == replacement
        }

    /**
     * Writes [replacement], a wait the merge path made of its merge wait, only while the store still holds a merge wait
     * of the issue started by the same attempt (Loop-560), through the store's own [WaitingIssues.replaceMerge], one
     * transaction in a store that has one. True when it was written, memory then following as after [save]. False when
     * the store holds another wait, such as the sent back approval wait a `loop send-back` made of it since, or none: the
     * stored wait is adopted as [replaceApproval] does on a loss, and the merge path stops. A failure changes nothing in
     * the store, and memory follows the write as [save] does.
     */
    suspend fun replaceMerge(replacement: Wait): Result<Boolean> {
        val written = guarded { store.replaceMerge(replacement.toRecord()) }
        if (written.isFailure) {
            hold(replacement)
            return written.map { false }
        }
        val found = written.getOrThrow()?.let(Wait::of)
        adopt(replacement.issueId, found)
        return Result.success(found == replacement)
    }

    /**
     * Ends the merge wait [read] only while the store still holds a merge wait of the issue started by the same attempt
     * (Loop-560), through the store's own [WaitingIssues.endMerge], one transaction in a store that has one. True when it
     * ended, or when the store holds no wait of the issue: the issue then goes, as after [end]. False when the store holds
     * another wait, such as the sent back approval wait a `loop send-back` made of it since: that wait is kept and
     * adopted, so the next attempt gets the owner's reason. A failure lets the issue go, as [end] does.
     */
    suspend fun endMerge(read: Wait.Merge): Result<Boolean> {
        val ended = guarded { store.endMerge(read.toRecord()) }
        if (ended.isFailure) {
            held -= read.issueId
            return ended.map { true }
        }
        val found = ended.getOrThrow()
        if (found == null || found.holdsMergeOf(read.toRecord())) {
            drop(read.issueId)
            held -= read.issueId
            return Result.success(true)
        }
        adopt(read.issueId, Wait.of(found))
        return Result.success(false)
    }

    /**
     * Reads the store again for the approval wait [read] (bl-250), right before an external step of its delivery: true
     * while the store still holds it as it was read, approved and not sent back, whatever else Loop wrote to it. False
     * otherwise, the stored wait then adopted as [replaceApproval] does on a loss. A failed read changes nothing.
     */
    suspend fun stillApproved(read: Wait.Approval): Result<Boolean> =
        guarded { store.waitingIssues(projectId) }.map { records ->
            val record = records.firstOrNull { it.issueId == read.issueId }
            if (record != null && record.holdsApprovalAsRead(read.toRecord()) && record.approved && !record.sentBack) return@map true
            adopt(read.issueId, record?.let(Wait::of))
            false
        }

    /** Puts [wait] in [current] for [issueId], telling [left] of the wait it replaces. */
    private fun keep(
        issueId: String,
        wait: Wait,
    ) {
        stored.put(issueId, wait)?.takeIf { it != wait }?.let(left)
    }

    /** Takes the wait of [issueId] out of [current], telling [left] of it. */
    private fun drop(issueId: String) {
        stored.remove(issueId)?.let(left)
    }

    /** Takes [found], the wait the store holds for [issueId] now, null for none, into [current] and memory. */
    private fun adopt(
        issueId: String,
        found: Wait?,
    ) {
        if (found == null) {
            drop(issueId)
            held -= issueId
            return
        }
        keep(issueId, found)
        hold(found)
    }

    /**
     * What a decision written through [approve], [answer] or [sendBack] did (op-11), as the store says it: never guessed
     * from the instants written.
     */
    sealed interface Decision {
        /** The wait as it is after the call, null when the issue does not wait. */
        val wait: Wait?

        /** The decision was written, the comment read with it: [wait] is the wait now. */
        data class Written(
            override val wait: Wait,
        ) : Decision

        /** The wait could not take it, decided already, by another process too, or waiting for something else. */
        data class Unchanged(
            override val wait: Wait,
        ) : Decision

        /** The issue does not wait. */
        data object Missing : Decision {
            override val wait: Wait? get() = null
        }
    }

    /**
     * Marks the approval wait of [issueId] approved by [by] at [at] (m2-24), through the store's own [WaitingIssues.approve],
     * one transaction in a store that has one, never a read then a write of its own, with [comment], the comment that
     * approved it, read in the same write and written only on the wait it was read for (op-11). What the store did;
     * [current] and memory follow it at once, so a later step of the same tick sees the decision.
     */
    suspend fun approve(
        issueId: String,
        by: String,
        at: Instant,
        comment: ReadComment? = null,
    ): Result<Decision> = decided(issueId) { store.approve(projectId, issueId, by, at, comment) }

    /**
     * Marks the ask wait of [issueId] answered by [by] at [at] with [answer] (m4-52), through the store's own
     * [WaitingIssues.answer], one transaction in a store that has one, with [comment] read in the same write (op-11).
     * What the store did; [current] and memory follow it at once.
     */
    suspend fun answer(
        issueId: String,
        by: String,
        answer: String,
        at: Instant,
        comment: ReadComment? = null,
    ): Result<Decision> = decided(issueId) { store.answer(projectId, issueId, by, answer, at, comment) }

    /**
     * Marks the approval wait of [issueId], approved or not, or its merge wait whose merge was not called (Loop-560), which
     * becomes an approval wait, sent back by [by] at [at] with [reason] (m4-32), through the
     * store's own [WaitingIssues.sendBack], one transaction in a store that has one, with [comment] read in the same
     * write (op-11). What the store did; [current] and memory follow it at once, so a sent back wait lets its issue go.
     */
    suspend fun sendBack(
        issueId: String,
        by: String,
        reason: String,
        at: Instant,
        comment: ReadComment? = null,
    ): Result<Decision> = decided(issueId) { store.sendBack(projectId, issueId, by, reason, at, comment) }

    /** Runs [write], then takes the wait the store holds after it into [current] and memory, see [adopt]. */
    private suspend fun decided(
        issueId: String,
        write: suspend () -> Result<WaitDecision>,
    ): Result<Decision> =
        guarded(write).map { outcome ->
            val decision =
                when (outcome) {
                    is WaitDecision.Written -> Decision.Written(Wait.of(outcome.wait))
                    is WaitDecision.Unchanged -> Decision.Unchanged(Wait.of(outcome.existing))
                    WaitDecision.Missing -> Decision.Missing
                }
            // op-11: memory follows the store at once, so a later step of the tick, the reactions included, sees it.
            adopt(issueId, decision.wait)
            decision
        }

    /** The number of merge checks running now, each holding an agent slot (m2-26): phase `check` work only (bl-173). */
    val checks: Int get() = checking.count { it.value }

    /** True while the merge work of [issueId] runs, its merge check or its merge phase. */
    fun isChecking(issueId: String): Boolean = issueId in checking

    /** Counts the merge work of [issueId] as running, holding an agent slot when [holdsSlot]. */
    fun checkStarted(
        issueId: String,
        holdsSlot: Boolean = true,
    ) {
        checking[issueId] = holdsSlot
    }

    /** Counts the merge work of [issueId] as ended, which lets go of its issue when its wait was sent back (Loop-560). */
    fun checkEnded(issueId: String) {
        checking -= issueId
        sentBack(issueId)?.let(::hold)
    }

    private suspend fun <T> guarded(call: suspend () -> Result<T>): Result<T> =
        try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
}
