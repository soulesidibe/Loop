package loop.core.channel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Loop-469: the sessions of the comment reader (op-03), one background job per comment, keyed by its issue id and comment
 * id, so a slow reader, up to its 2 minute timeout, never holds the tick that asked: the tick goes on to its other waits,
 * the mid run requests and the dispatch, and a later tick takes the decision once the job is done. Touched by the tick's
 * own coroutine only; a job only completes.
 *
 * - At most [running] jobs at once; a comment past the bound waits for a later tick.
 * - Before a job starts, the spend budgets are checked, as for the merge risk reviewer ([read]'s `budget`): a budget used
 *   up starts no session, and says so once per comment.
 * - A job that fails backs off: the comment is read again [backoff] after the first failure, then twice as long after each
 *   one, at most [backoffMax], so an outage or a bad model never starts a session, nor writes a failed ledger row, on
 *   every tick. After [triesMax] failures the comment is held: no session reads it again until Loop restarts, and the
 *   operator decides with `loop approve` or `loop send-back`.
 *
 * Whatever is not a decision yet is a [Pending] failure: the comment is neither read nor ignored, and a [Pending.quiet]
 * one was already said.
 */
class ReaderJobs(
    private val clock: Clock,
    private val running: Int = RUNNING,
    private val backoff: Duration = BACKOFF,
    private val backoffMax: Duration = BACKOFF_MAX,
    private val triesMax: Int = TRIES_MAX,
) {
    /** One comment's sessions in this run, by [Key]. */
    private class Entry {
        var job: Deferred<Result<ApprovalReading.Decision>>? = null
        var failures = 0
        var retryAt: Instant? = null
        var budgetSaid: String? = null
    }

    /** The comment [commentId] of the issue [issueId]. */
    data class Key(
        val issueId: String,
        val commentId: String,
    )

    /** Not a decision yet: a job that runs, a backoff, a budget used up or a hold. [quiet] when already said. */
    class Pending(
        message: String,
        val quiet: Boolean,
    ) : Exception(message)

    private val entries = mutableMapOf<Key, Entry>()

    /** The jobs that run now, counted against [running]. */
    private fun jobs(): List<Deferred<Result<ApprovalReading.Decision>>> = entries.values.mapNotNull { it.job }.filter { it.isActive }

    /**
     * The decision on the comment [key], once a session read it. Starts the session [read] in [scope] when none runs for
     * it, its backoff passed, a slot is free and [budget] says no spend budget is used up (null), then gives a [Pending]
     * failure; with [inline], as under `--once`, waits for it instead. A session already done gives its decision, or
     * its failure, the backoff then started.
     */
    suspend fun decision(
        key: Key,
        scope: CoroutineScope?,
        budget: suspend () -> String?,
        read: suspend () -> Result<ApprovalReading.Decision>,
    ): Result<ApprovalReading.Decision> {
        val entry = entries.getOrPut(key) { Entry() }
        entry.job?.let { job ->
            if (!job.isCompleted) return pending("the comment reader still reads comment ${key.commentId}", quiet = true)
            return settle(key, entry, job)
        }
        if (entry.failures >= triesMax) return pending(held(key), quiet = true)
        val now = clock.now()
        entry.retryAt?.takeIf { it > now }?.let {
            return pending("the comment reader reads comment ${key.commentId} again at $it", quiet = true)
        }
        if (scope != null && jobs().size >= running) {
            return pending("the comment reader reads $running comments already, comment ${key.commentId} waits", quiet = true)
        }
        budget()?.let { breach ->
            val said = entry.budgetSaid == breach
            entry.budgetSaid = breach
            return pending("the comment reader does not read comment ${key.commentId}: $breach", quiet = said)
        }
        entry.budgetSaid = null
        if (scope == null) {
            val answer =
                try {
                    read()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            return finish(key, entry, answer)
        }
        entry.job =
            scope.async {
                try {
                    read()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        return pending("the comment reader reads comment ${key.commentId}", quiet = true)
    }

    /** Forgets every comment whose issue is not in [issueIds], the waits that ended; their running jobs are cancelled. */
    fun retainOnly(issueIds: Set<String>) {
        val gone = entries.keys.filter { it.issueId !in issueIds }
        gone.forEach { key -> entries.remove(key)?.job?.cancel() }
    }

    /** Cancels every running job, as when the run stops. */
    fun cancelAll() {
        entries.values.forEach { it.job?.cancel() }
        entries.clear()
    }

    private suspend fun settle(
        key: Key,
        entry: Entry,
        job: Deferred<Result<ApprovalReading.Decision>>,
    ): Result<ApprovalReading.Decision> {
        entry.job = null
        val answer =
            try {
                job.await()
            } catch (e: CancellationException) {
                if (job.isCancelled) Result.failure(IllegalStateException("the comment reader's session was cancelled")) else throw e
            }
        return finish(key, entry, answer)
    }

    private fun finish(
        key: Key,
        entry: Entry,
        answer: Result<ApprovalReading.Decision>,
    ): Result<ApprovalReading.Decision> {
        val error = answer.exceptionOrNull() ?: return answer.also { entries.remove(key) }
        entry.failures++
        val cause = "cannot read comment ${key.commentId} with the comment reader: ${error.message ?: error::class.simpleName}"
        if (entry.failures >= triesMax) return pending("$cause; ${held(key)}", quiet = false)
        val wait = delay(entry.failures)
        entry.retryAt = clock.now() + wait
        return pending("$cause; Loop tries again in $wait", quiet = false)
    }

    /** The backoff after the [failures]th failure: [backoff], doubled each time, at most [backoffMax]. */
    private fun delay(failures: Int): Duration {
        var wait = backoff
        repeat(failures - 1) { wait = (wait * 2).coerceAtMost(backoffMax) }
        return wait.coerceAtMost(backoffMax)
    }

    private fun held(key: Key): String =
        "after $triesMax failures Loop stops reading comment ${key.commentId} with the comment reader until it restarts; " +
            "approve the result with loop approve or send it back with loop send-back"

    private fun pending(
        message: String,
        quiet: Boolean,
    ): Result<ApprovalReading.Decision> = Result.failure(Pending(message, quiet))

    companion object {
        /** The most reader sessions that run at once. */
        const val RUNNING: Int = 2

        /** The wait after a reader's first failure on a comment. */
        val BACKOFF: Duration = 1.minutes

        /** The longest wait between two tries of a comment. */
        val BACKOFF_MAX: Duration = 30.minutes

        /** The failures after which a comment is held until Loop restarts. */
        const val TRIES_MAX: Int = 6
    }
}
