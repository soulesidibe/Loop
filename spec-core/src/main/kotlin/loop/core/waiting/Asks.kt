package loop.core.waiting

import loop.api.PostedComment
import loop.core.channel.ApproverMentions
import loop.core.events.EventDefinition
import loop.core.events.IssueCommented
import loop.core.events.QuestionAsked
import loop.core.events.Tracker
import kotlin.coroutines.cancellation.CancellationException

/**
 * m4-31: what Loop writes for an agent's `ask`, a question a human must answer. In M4 every question goes to a human,
 * whatever its kind; routing engineering, design and product questions to manager agents is M6. The wait itself is
 * [Wait.Ask].
 */
object Asks {
    /** The kinds of a question, as the `ask` tool takes them (PLAN 6.10). */
    val KINDS: List<String> = listOf("engineering", "design", "product", "human")

    /** Why a second `ask` of one attempt fails: the first question already ends it. */
    const val SECOND_ASK = "ask was already called in this attempt: Loop posts one question per attempt"

    /**
     * Loop-386: why an `ask` after a move of the same drain fails. The move stands, and a question asked of an issue it
     * already moved would wait in a state a human did not choose, so the next tick would end that wait as a human move.
     */
    const val MOVED_FIRST = "the issue was moved in this turn, so it cannot ask a question too"

    /** One question of an `ask` call: its [kind], the [text], the [options] the agent sees and its [recommendation]. */
    data class Question(
        val kind: String,
        val text: String,
        val options: List<String>,
        val recommendation: String?,
    )

    /**
     * Why a queued `ask` cannot apply at the drain, null when it can: a wait needs Loop mode ([loopMode]), an attempt
     * asks once ([asked], a wait already started), a result of the same turn ([submitted]) already ends it, and a move
     * the same drain applied before it ([moved], Loop-386) already chose the issue's state.
     */
    fun refusal(
        loopMode: Boolean,
        asked: Boolean,
        submitted: Boolean,
        moved: Boolean = false,
    ): String? =
        when {
            !loopMode -> "ask needs Loop mode, a kinds: key in WORKFLOW.md"
            asked -> SECOND_ASK
            submitted -> "the attempt submitted a result in this turn, so it cannot ask a question too"
            moved -> MOVED_FIRST
            else -> null
        }

    /**
     * Applies one queued `ask` host side at the drain: posts its [comment], [redact]ed, through [post], records
     * `issue_commented` and `question_asked` through [record], then saves [wait] holding the posted text (m4-52) through
     * [save], which also tells the human. The reason it failed, null once the wait is saved. A comment that cannot be posted records and saves
     * nothing, so the issue does not wait for a question nobody can read. With [anchor], the comment channel is on for
     * the issue (op-01): the comment also says how to answer, and the wait is anchored on it once the tracker gives its id.
     * Loop-640: the comment mentions [approvers] when they are given, with or without [anchor].
     */
    suspend fun start(
        question: Question,
        wait: Wait.Ask,
        redact: (String) -> String,
        post: suspend (String) -> Result<PostedComment?>,
        record: suspend (EventDefinition, Map<String, String>) -> Unit,
        save: suspend (Wait.Ask) -> Unit,
        anchor: Boolean = false,
        approvers: List<String>? = null,
    ): String? {
        val asked = redact(comment(question.kind, question.text, question.options, question.recommendation)).trim()
        val text = if (anchor) anchorText(asked, approvers) else ApproverMentions.appended(asked, approvers)
        val posted =
            try {
                post(text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        val failure = posted.exceptionOrNull()
        if (failure != null) return failure.message ?: failure::class.simpleName ?: "unknown error"
        val chars = text.length.toString()
        record(IssueCommented, mapOf(Tracker.CHARS to chars, Tracker.BY to Tracker.BY_HOST, Tracker.REASON to IssueCommented.QUESTION))
        val options = question.options.count { it.isNotBlank() }
        record(
            QuestionAsked,
            mapOf(
                QuestionAsked.QUESTION_KIND to question.kind,
                QuestionAsked.OPTIONS to options.toString(),
                Tracker.CHARS to chars,
            ),
        )
        val asking = wait.asking(asked)
        save(posted.getOrNull()?.takeIf { anchor }?.let(asking::anchored) ?: asking)
        return null
    }

    /**
     * The anchor of the comment channel for a question (op-01): the [question] as Loop posted it, a generic line for a
     * wait stored before m4-52 that holds none, then how to answer, and the line that mentions [approvers] when they
     * are written (op-07). Not redacted here.
     */
    fun anchorText(
        question: String?,
        approvers: List<String>? = null,
    ): String {
        val asked = question?.trim()?.takeIf { it.isNotEmpty() } ?: "The agent asked a question and waits for the answer."
        return ApproverMentions.appended("$asked\n\n$HOW_TO_ANSWER", approvers)
    }

    /** How to answer a question with a comment (op-01). */
    const val HOW_TO_ANSWER: String =
        "To answer, comment on this issue with a comment that starts with loop:, for example loop: use the second option. " +
            "Only the comments of the approvers count, and Loop replies when it reads one."

    /**
     * The comment Loop posts on the issue for a question of [kind]: the [question], then the [options] the agent sees and
     * the one it recommends, each left out when blank. Not redacted here: the caller redacts the whole text.
     */
    fun comment(
        kind: String,
        question: String,
        options: List<String>,
        recommendation: String?,
    ): String {
        val listed = options.map { it.trim() }.filter { it.isNotEmpty() }
        val recommended = recommendation?.trim()?.takeIf { it.isNotEmpty() }
        return buildString {
            append("Question for a human ($kind): ${question.trim()}")
            if (listed.isNotEmpty()) append("\n\nOptions:\n").append(listed.joinToString("\n") { "- $it" })
            if (recommended != null) append("\n\nRecommendation: $recommended")
        }
    }

    /** The reason of the `question` notice of a question of [kind]. */
    fun noticeReason(kind: String): String {
        val article = if (kind.firstOrNull()?.lowercaseChar() in VOWELS) "an" else "a"
        return "the agent asks $article $kind question"
    }

    private val VOWELS = setOf('a', 'e', 'i', 'o', 'u')
}
