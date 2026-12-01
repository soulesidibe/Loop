package loop.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.core.broker.BrokerRequest
import loop.core.broker.BrokerTools
import loop.mcp.AskCall
import loop.mcp.ToolReply

/*
 * The `ask` tool of `loop tool mcp` (m4-31), for a question a human must answer. Like `comment` it only validates and
 * sends: Loop posts the question and the issue waits as `Waiting(ask)` when the turn ends. Every answer is one JSON
 * object, like the resource tools': `status` is `pending`, or `error` for a structured failure, a tool error with an
 * `error` code and a `message` that queued nothing.
 */

/**
 * Sends [call] for the attempt's issue to the broker of `loop run` (m5-16), which redacts and trims the question and
 * the options, drops the blank ones, queues it and words the answer: a second ask of the attempt, one already queued,
 * fails with `already_asked`. An empty question fails here with `empty_question`; an attempt that is not live fails
 * through [AttemptTool.refuse], as for `comment`.
 */
internal suspend fun AttemptTool.queueAsk(
    env: AttemptTool.Env,
    call: AskCall,
): ToolReply {
    if (redact(call.question).isBlank()) {
        return structuredFailure("empty_question", "The question is empty. Write the question a human must answer.")
    }
    return answer(
        env,
        BrokerRequest(
            token = "",
            tool = BrokerTools.ASK,
            kind = call.kind,
            question = call.question,
            options = call.options,
            recommendation = call.recommendation,
        ),
    )
}

/** A structured failure of a tool that answers JSON (m4-31, m4-33): status `error`, its [code] and [message], nothing queued. */
internal fun AttemptTool.structuredFailure(
    code: String,
    message: String,
): ToolReply {
    val all = listOf("status" to STATUS_ERROR, "error" to code, "message" to "$message ${AttemptTool.NOTHING_QUEUED}")
    return ToolReply(redact(JsonObject(all.associate { (key, value) -> key to JsonPrimitive(value) }).toString()), isError = true)
}

private const val STATUS_ERROR = "error"
