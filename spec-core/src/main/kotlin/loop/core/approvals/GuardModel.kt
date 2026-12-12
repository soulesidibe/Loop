package loop.core.approvals

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.AttemptId
import kotlin.time.Duration

/**
 * One question to the guard model (m5-36): the [prompt] it reads, the [timeout] it has to answer, and the attempt the
 * question is about, its [issueId], [identifier] and [attemptId], so the host records the sandbox denials of the guard's
 * process as events of that attempt, as it does for the merge risk reviewer. [answerMax] is the longest end of the answer
 * Loop reads, long enough for a whole answer to the question (m5-41).
 */
data class GuardQuestion(
    val prompt: String,
    val timeout: Duration,
    val issueId: String?,
    val identifier: String?,
    val attemptId: AttemptId?,
    val answerMax: Int = ANSWER_MAX,
) {
    companion object {
        /** The longest end of an answer read by default: the JSON object of one approval request is short. */
        const val ANSWER_MAX = 16_000
    }
}

/**
 * The guard model's seam (m5-36): one read only session that reads a [GuardQuestion] and answers with text, a JSON
 * object. `loop run` runs it on the runtime the model name picks, as it runs the merge risk reviewer; the core only reads
 * the answer and applies the hard limits ([ApprovalGuard], [loop.core.audit.AuditGuard]). A failed [Result] is a guard
 * that could not answer.
 */
fun interface GuardModel {
    suspend fun ask(question: GuardQuestion): Result<String>
}

/** The guard model of a model name (m5-36), null when its runtime cannot run, which counts as a guard that failed. */
fun interface GuardModels {
    fun of(model: String): GuardModel?
}

/** What the guard answered for a mid run approval request, or what Loop decided after its hard limits (m5-36). */
enum class GuardVerdict(
    val wire: String,
) {
    Approve("approve"),
    Deny("deny"),
    AskHuman("ask_human"),
    ;

    companion object {
        fun of(wire: String?): GuardVerdict? = entries.firstOrNull { it.wire == wire?.trim()?.lowercase() }
    }
}

/**
 * What Loop decided of a request once the guard answered (m5-36): the [verdict] it acts on, the guard's own [answer],
 * null when it gave none, its [reason] or why it gave none, and why its answer was [ignored], null when it was taken.
 * [taken] is false when the store kept nothing of [verdict] (Loop-361): an operator answered first, the request's
 * deadline passed or its attempt ended while the guard ran; its `guard_decided` then records the decision `none`.
 */
data class GuardDecision(
    val verdict: GuardVerdict,
    val answer: GuardVerdict?,
    val reason: String,
    val ignored: String? = null,
    val taken: Boolean = true,
)

/**
 * Asks [model] the question [question] within its timeout and reads one JSON object of its answer, so a model that writes
 * a sentence around its answer is still read. The answer is the top level object of the text that holds [key], the
 * field Loop reads: an object quoted inside a string of another is not one. Two that hold different values of [key], a
 * guard that wrote its answer and then quoted another one, are no answer (Loop-361). With none that holds [key], the
 * last top level object. A failure is a guard that failed, timed out, answered with no JSON object, with two that
 * disagree or with more braces than [PARSES_MAX] tries read, since an answer left unread could disagree; a cancellation
 * of the caller is passed on.
 */
internal suspend fun askGuard(
    model: GuardModel,
    question: GuardQuestion,
    key: String,
): Result<JsonObject> {
    val text =
        try {
            withTimeout(question.timeout) { model.ask(question) }
        } catch (e: TimeoutCancellationException) {
            return Result.failure(GuardFailure("the guard did not answer within ${question.timeout}"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(GuardFailure("the guard failed: ${e.message ?: e::class.simpleName}"))
        }.getOrElse { return Result.failure(GuardFailure("the guard failed: ${it.message ?: it::class.simpleName}")) }
    val objects =
        jsonObjectsOf(text.takeLast(question.answerMax))
            ?: return Result.failure(GuardFailure("the guard's answer holds more braces than Loop reads, $PARSES_MAX"))
    val answers = objects.filter { key in it }
    if (answers.map { it[key] }.distinct().size > 1) {
        return Result.failure(GuardFailure("the guard's answer holds ${answers.size} answers that disagree"))
    }
    return (answers.firstOrNull() ?: objects.lastOrNull())?.let { Result.success(it) }
        ?: Result.failure(GuardFailure("the guard's answer holds no JSON object"))
}

/** The most `{` [jsonObjectsOf] tries to read an object from in one answer, so the read of any text is bounded. */
internal const val PARSES_MAX = 64

/**
 * The top level JSON objects of [text], in order: from each `{` outside an object already read, the text up to its
 * matching `}`, braces inside a JSON string not counted, parsed as one object. At most [PARSES_MAX] tries, each one
 * pass over the text, so a text of many braces is read in bounded time. Null when the tries ran out with text left to
 * read (Loop-361): an object past them could hold another answer.
 */
private fun jsonObjectsOf(text: String): List<JsonObject>? {
    val found = mutableListOf<JsonObject>()
    var parses = 0
    var start = text.indexOf('{')
    while (start >= 0 && parses < PARSES_MAX) {
        parses++
        val end = closingBrace(text, start)
        if (end < 0) {
            start = text.indexOf('{', start + 1)
            continue
        }
        val parsed = runCatching { Json.parseToJsonElement(text.substring(start, end + 1)) }.getOrNull()
        if (parsed is JsonObject) {
            found += parsed
            start = text.indexOf('{', end + 1)
        } else {
            start = text.indexOf('{', start + 1)
        }
    }
    return if (start >= 0) null else found
}

/** The index of the `}` that closes the `{` at [start] of [text], braces inside a JSON string skipped; -1 for none. */
private fun closingBrace(
    text: String,
    start: Int,
): Int {
    var depth = 0
    var inString = false
    var escaped = false
    for (i in start until text.length) {
        val c = text[i]
        when {
            escaped -> escaped = false
            inString && c == '\\' -> escaped = true
            c == '"' -> inString = !inString
            inString -> Unit
            c == '{' -> depth++
            c == '}' -> if (--depth == 0) return i
        }
    }
    return -1
}

/** The text of field [key] of this object, null when absent or not a string. */
internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Why the guard gave no answer. */
class GuardFailure(
    message: String,
) : Exception(message)
