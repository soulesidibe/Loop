package loop.core.waiting

import loop.api.HumanTouch
import loop.api.ReadComment
import loop.core.events.Delivery
import loop.core.events.EventDefinition
import loop.core.events.HumanTouched
import loop.core.events.SentBack
import kotlin.time.Instant

/**
 * m4-32: what `loop send-back` writes for the reason a human sends a waiting delivery back, what it refuses, and what
 * the attempt after it is shown. The reason is kept in the approval wait ([Wait.Approval.sentBackReason]); a sent back
 * wait is never delivered and no longer holds its issue, which dispatches again in its kept workspace with no
 * `max_attempts` slot, and the attempt that renders the reason as its verify findings ends the wait. Loop-560: a merge
 * wait is sent back too until Loop called its merge, in the same store write turned into a sent back approval wait, so
 * the rest goes as for one; its pull request stays open.
 */
object SendBacks {
    /** What a refusal names, each with its own exit code in `loop send-back`. */
    enum class Kind {
        /** The issue waits for nothing a send back ends: no wait, a verify wait, or one already sent back. */
        NotWaiting,

        /** The issue waits for its merge, `Waiting(merge)`, and Loop already called it (Loop-560). */
        Merge,

        /** The issue waits for an answer, `Waiting(ask)`, which `loop answer` ends. */
        Ask,

        /** The reason is empty once trimmed (op-03). */
        Empty,

        /** The reason is over [MAX_CHARS] once trimmed (op-11). */
        TooLong,
    }

    /** Why a wait cannot be sent back: its [kind] and the [message] that follows the issue's name. */
    data class Refusal(
        val kind: Kind,
        val message: String,
    )

    /** The refusal of an issue that does not wait at all. */
    const val NOT_WAITING: String = "is not waiting for approval, loop status shows where it stands"

    /**
     * Why [wait] cannot be sent back, null when it can: an approval wait not sent back yet, approved or not, or a merge
     * wait whose merge Loop has not called (Loop-560), which the send back turns into a sent back approval wait.
     */
    fun refusal(wait: Wait): Refusal? =
        when {
            wait is Wait.Approval && wait.sentBack ->
                Refusal(Kind.NotWaiting, "is already sent back, Loop dispatches it with the first reason")
            wait is Wait.Approval -> null
            wait is Wait.Merge && wait.mergeCalled ->
                Refusal(
                    Kind.Merge,
                    "is waiting for its merge and Loop already called it, so it cannot be sent back, loop status shows its phase",
                )
            wait is Wait.Merge -> null
            wait is Wait.Ask -> Refusal(Kind.Ask, "is waiting for an answer, not for approval, answer it with loop answer")
            else ->
                Refusal(
                    Kind.NotWaiting,
                    "is waiting for ${wait.reason.wire}, not for approval, loop status shows where it stands",
                )
        }

    /** The comment `loop send-back` posts on the issue: [reason], trimmed, given by [by]. Not redacted here. */
    fun comment(
        by: String,
        reason: String,
    ): String = "Sent back by $by: ${reason.trim()}"

    /** `loop.verify_findings` of the attempt after the send back: the reason as [comment] words it, null before one. */
    fun findings(wait: Wait.Approval): String? {
        val reason = wait.sentBackReason?.takeIf { wait.sentBack } ?: return null
        return comment(wait.sentBackBy.orEmpty().ifBlank { UNKNOWN_HUMAN }, reason)
    }

    /** What [give] did (op-03): [Sent] the wait back, or [Refused] it with nothing changed. */
    sealed interface Given {
        data class Sent(
            val wait: Wait.Approval,
        ) : Given

        /**
         * [lost] is true when the store refused the write (op-11): another send back won since the read, or the issue no
         * longer waits for approval. False for an empty reason.
         */
        data class Refused(
            val refusal: Refusal,
            val lost: Boolean = false,
        ) : Given
    }

    /** The refusal of an empty reason (op-03); `loop send-back` refuses it before anything is read. */
    const val EMPTY: String = "the reason is empty"

    /**
     * The longest reason a send back takes, in characters once trimmed (op-11), the cap of an answer: the reason goes
     * into the next prompt as `loop.verify_findings`, which the prompt fill never cuts.
     */
    const val MAX_CHARS: Int = Answers.MAX_CHARS

    /** Why [reason], as given, cannot be a send back reason, null when it can: empty or over [MAX_CHARS] once trimmed. */
    fun check(reason: String): Refusal? {
        val trimmed = reason.trim()
        return when {
            trimmed.isEmpty() -> Refusal(Kind.Empty, EMPTY)
            trimmed.length > MAX_CHARS -> Refusal(Kind.TooLong, "the reason is ${trimmed.length} characters, over the limit of $MAX_CHARS")
            else -> null
        }
    }

    /**
     * The core of `loop send-back` (m4-32), which the comment channel goes through too (op-03): refuses a [reason] [check]
     * refuses,
     * else marks the wait of [issueId] sent back by [by] at [at] in one store write through [waits], then records
     * `sent_back`, with the reason as the store kept it and [via] added to its data, and the `human_touch` of the send
     * back through [record], under the attempt that asked. A wait [refusal] refuses, or that another send back won, is
     * refused with nothing changed; null from [waits] means the issue does not wait. A store that cannot be written is a
     * failure. Posting the reason on the issue stays with the caller. [comment], the comment that sent it back
     * (op-11), is read in the same store write, and only then.
     */
    suspend fun give(
        waits: Waits,
        issueId: String,
        by: String,
        reason: String,
        at: Instant,
        via: Map<String, String> = emptyMap(),
        comment: ReadComment? = null,
        record: suspend (Wait.Approval, EventDefinition, Map<String, String>) -> Unit,
    ): Result<Given> {
        check(reason)?.let { return Result.success(Given.Refused(it)) }
        val trimmed = reason.trim()
        val decision = waits.sendBack(issueId, by, trimmed, at, comment).getOrElse { return Result.failure(it) }
        val sent = (decision as? Waits.Decision.Written)?.wait as? Wait.Approval
        if (sent == null) {
            val refused =
                decision.wait?.let { refusal(it) ?: Refusal(Kind.NotWaiting, EARLIER_WAIT) } ?: Refusal(Kind.NotWaiting, NOT_WAITING)
            return Result.success(Given.Refused(refused, lost = true))
        }
        record(sent, SentBack, mapOf(Delivery.BY to by, Delivery.REASON to sent.sentBackReason.orEmpty()) + via)
        // A send back is a human touch, counted by the next ledger row of the issue (m2-19).
        record(sent, HumanTouched, mapOf(HumanTouched.TOUCH to HumanTouch.SEND_BACK))
        return Result.success(Given.Sent(sent))
    }

    /** Who sent it back when the wait does not say. */
    private const val UNKNOWN_HUMAN = "a human"
}
