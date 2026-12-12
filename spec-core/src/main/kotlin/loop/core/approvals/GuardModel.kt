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
 */
data class GuardDecision(
    val verdict: GuardVerdict,
    val answer: GuardVerdict?,
    val reason: String,
    val ignored: String? = null,
)

/**
 * Asks [model] the question [question] within its timeout and reads one JSON object of its answer: the fields of the last
 * object of the text, so a model that writes a sentence around its answer is still read. A failure is a guard that
 * failed, timed out or answered with no JSON object; a cancellation of the caller is passed on.
 */
internal suspend fun askGuard(
    model: GuardModel,
    question: GuardQuestion,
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
    return jsonObjectOf(text.takeLast(question.answerMax))?.let { Result.success(it) }
        ?: Result.failure(GuardFailure("the guard's answer holds no JSON object"))
}

/** The last JSON object [text] holds, null for none. */
private fun jsonObjectOf(text: String): JsonObject? {
    var end = text.lastIndexOf('}')
    while (end >= 0) {
        var start = text.lastIndexOf('{', end)
        while (start >= 0) {
            val parsed = runCatching { Json.parseToJsonElement(text.substring(start, end + 1)) }.getOrNull()
            if (parsed is JsonObject) return parsed
            start = text.lastIndexOf('{', start - 1)
        }
        end = text.lastIndexOf('}', end - 1)
    }
    return null
}

/** The text of field [key] of this object, null when absent or not a string. */
internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Why the guard gave no answer. */
class GuardFailure(
    message: String,
) : Exception(message)
