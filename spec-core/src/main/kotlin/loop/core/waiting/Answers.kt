package loop.core.waiting

import loop.api.HumanTouch
import loop.api.ReadComment
import loop.core.events.EventDefinition
import loop.core.events.HumanTouched
import loop.core.events.QuestionAnswered
import loop.core.events.Tracker
import kotlin.time.Instant

/**
 * m4-52: what `loop answer` writes for the answer to an agent's question, and what the attempt after it is shown. The
 * answer is kept in the ask wait ([Wait.Ask.answer]); an answered wait no longer holds its issue, which dispatches again
 * in its kept workspace, and the attempt that renders the answer ends the wait.
 */
object Answers {
    /** Why [wait] cannot take an answer, null when it can: only an ask wait not answered yet takes one. */
    fun refusal(wait: Wait): String? =
        when {
            wait !is Wait.Ask -> "is waiting for ${wait.reason.wire}, not for an answer"
            wait.answered -> "is already answered, Loop dispatches it with the first answer"
            else -> null
        }

    /** The comment `loop answer` posts on the issue: [answer], trimmed, given by [by]. Not redacted here. */
    fun comment(
        by: String,
        answer: String,
    ): String = "Answer from $by: ${answer.trim()}"

    /**
     * `loop.answer` of the attempt after the answer: the question as Loop posted it, then the answer as [comment] words
     * it. The answer alone for a wait stored before m4-52, which holds no question; null when [wait] is not answered.
     */
    fun prompt(wait: Wait.Ask): String? {
        val answer = wait.answer?.takeIf { wait.answered } ?: return null
        val answered = comment(wait.answeredBy.orEmpty().ifBlank { UNKNOWN_HUMAN }, answer)
        val question = wait.question?.trim()?.takeIf { it.isNotEmpty() } ?: return answered
        return "$question\n\n$answered"
    }

    /**
     * bl-221: the longest answer `loop answer` takes, in characters once trimmed. The prompt fill never cuts `loop.answer`,
     * so a longer answer could push the prompt over its limit; a longer text belongs in the issue itself.
     */
    const val MAX_CHARS: Int = 4_000

    /** Why an answer was refused (op-01): its kind, which `loop answer` maps to an exit code, and the [reason] in words. */
    data class Refusal(
        val kind: Kind,
        val reason: String,
    ) {
        enum class Kind { EMPTY, TOO_LONG, NOT_WAITING }
    }

    /** What [give] did with an answer (op-01): [Answered] the wait, or [Refused] it with nothing changed. */
    sealed interface Given {
        data class Answered(
            val wait: Wait.Ask,
        ) : Given

        /**
         * [lost] is true when the store refused the write (op-11): the wait was answered since it was read, by another
         * process too, or the issue waits for something else or for nothing. False for an answer [check] refused.
         */
        data class Refused(
            val refusal: Refusal,
            val lost: Boolean = false,
        ) : Given
    }

    /** Why [answer], as given, cannot be an answer, null when it can: it is empty or over [MAX_CHARS] once trimmed. */
    fun check(answer: String): Refusal? {
        val trimmed = answer.trim()
        return when {
            trimmed.isEmpty() -> Refusal(Refusal.Kind.EMPTY, "the answer is empty")
            trimmed.length > MAX_CHARS ->
                Refusal(Refusal.Kind.TOO_LONG, "the answer is ${trimmed.length} characters, over the limit of $MAX_CHARS")
            else -> null
        }
    }

    /**
     * The core of `loop answer` (m4-52, bl-221), which the comment channel goes through too (op-01): refuses an [answer]
     * [check] refuses, else marks the ask wait of [issueId] answered by [by] at [at] in one store write through [waits],
     * then records `question_answered`, with [via] added to its data, and the `human_touch` of the answer through
     * [record], under the attempt that asked. A wait that is not an ask wait, or that another answer won, is refused with
     * nothing changed. A store that cannot be written is a failure; null from [waits] means the issue does not wait.
     * [comment], the comment that gave the answer (op-11), is read in the same store write, and only then.
     */
    suspend fun give(
        waits: Waits,
        issueId: String,
        by: String,
        answer: String,
        at: Instant,
        via: Map<String, String> = emptyMap(),
        comment: ReadComment? = null,
        record: suspend (Wait.Ask, EventDefinition, Map<String, String>) -> Unit,
    ): Result<Given> {
        check(answer)?.let { return Result.success(Given.Refused(it)) }
        val trimmed = answer.trim()
        val decision = waits.answer(issueId, by, trimmed, at, comment).getOrElse { return Result.failure(it) }
        val wait = (decision as? Waits.Decision.Written)?.wait as? Wait.Ask
        if (wait == null) {
            val reason = decision.wait?.let { refusal(it) ?: EARLIER_WAIT } ?: "is not waiting for an answer"
            return Result.success(Given.Refused(Refusal(Refusal.Kind.NOT_WAITING, reason), lost = true))
        }
        record(wait, QuestionAnswered, mapOf(Tracker.BY to by, Tracker.CHARS to trimmed.length.toString()) + via)
        // An answer is a human touch, counted by the next ledger row of the issue (m2-19).
        record(wait, HumanTouched, mapOf(HumanTouched.TOUCH to HumanTouch.ANSWER))
        return Result.success(Given.Answered(wait))
    }

    /** Who answered when the wait does not say. */
    private const val UNKNOWN_HUMAN = "a human"
}
