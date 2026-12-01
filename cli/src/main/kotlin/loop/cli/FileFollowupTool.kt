package loop.cli

import loop.core.broker.BrokerRequest
import loop.core.broker.BrokerTools
import loop.mcp.ToolReply

/*
 * The `file_followup` tool of `loop tool mcp` (m4-33, PLAN 6.10), for work the agent found outside its issue. Like
 * `comment` it only validates and sends: when the turn ends Loop files the follow up labelled `needs-triage` and
 * comments its id on the issue, see [loop.core.trackers.Followups]. Every answer is one JSON object, like `ask`'s:
 * `status` is `queued`, or `error` for a structured failure, a tool error with an `error` code and a `message` that
 * queued nothing, after which the turn goes on.
 */

/**
 * Sends the follow up [title] with [body] for the attempt's issue to the broker of `loop run` (m5-16), which redacts
 * and trims both, queues it, records `followup_requested` and words the answer: past
 * [loop.core.trackers.Followups.MAX_PER_ATTEMPT] requests in the attempt the call fails with `too_many_followups`. A
 * blank title fails here with `empty_title`; an attempt that is not live fails through [AttemptTool.refuse], as for
 * `comment`.
 */
internal suspend fun AttemptTool.queueFollowup(
    env: AttemptTool.Env,
    title: String,
    body: String,
): ToolReply {
    if (redact(title).isBlank()) return structuredFailure("empty_title", "The title is empty. Give the follow up a short title.")
    return answer(env, BrokerRequest(token = "", tool = BrokerTools.FILE_FOLLOWUP, title = title, body = body))
}
