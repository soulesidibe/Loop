package loop.cli

import loop.core.broker.BrokerRequest
import loop.core.broker.BrokerTools

/*
 * The tracker tools, `move` and `comment` (m1-10, m1-23, m2-17): their validation and queueing, shared by the
 * `loop tool move` and `loop tool comment` commands and by the `move` and `comment` tools of `loop tool mcp`, so a
 * request is the same whichever way the agent sent it, with the same refusals, replies and events. Each returns the
 * line the agent reads once its request is queued. A refusal goes through [AttemptTool.refuse], which prints it and
 * throws, and queues and records nothing.
 *
 * Since m5-15 the tool checks the request against the snapshot, then sends it to the broker of `loop run`
 * ([AttemptTool.send]), which checks it again, queues it in the attempt directory of the token's attempt and records
 * its event: the tool process opens no store. The issue a reply names is the token's.
 */

/**
 * Queues a move of the attempt's issue to [state], and `loop run` records `issue_move_requested`. A state the tracker
 * does not define, or an attempt that is not live, is refused.
 */
internal suspend fun AttemptTool.queueMove(
    env: AttemptTool.Env,
    state: String,
): String {
    val defined = env.config.definedStates
    if (state !in defined) {
        refuse(
            "\"$state\" is not a state of the ${env.config.trackerKind} tracker. " +
                "Valid states: ${defined.joinToString(", ")}. ${AttemptTool.NOTHING_QUEUED}",
            AttemptTool.EXIT_REJECTED_ARGUMENT,
        )
    }
    val reply = send(env, BrokerRequest(token = "", tool = BrokerTools.MOVE, state = state))
    return "Queued a move of ${reply.issue ?: env.issueName} to \"$state\". ${AttemptTool.APPLIED_WHEN_TURN_ENDS}"
}

/**
 * Queues a comment on the attempt's issue, and `loop run` records `issue_comment_requested` with its length, never its
 * text. The text is redacted (token patterns) before it is trimmed and sent; one that is then empty, or an attempt
 * that is not live, is refused.
 */
internal suspend fun AttemptTool.queueComment(
    env: AttemptTool.Env,
    text: String,
): String {
    val written = redact(text).trim()
    if (written.isEmpty()) refuse(EMPTY_COMMENT, AttemptTool.EXIT_REJECTED_ARGUMENT)
    val reply = send(env, BrokerRequest(token = "", tool = BrokerTools.COMMENT, text = written))
    val chars = reply.chars ?: written.length
    return "Queued a comment on ${reply.issue ?: env.issueName} ($chars characters). ${AttemptTool.APPLIED_WHEN_TURN_ENDS}"
}

private const val EMPTY_COMMENT =
    "the comment is empty. Pass the text to write, for example " +
        "loop tool comment \"Should the export include archived items?\". ${AttemptTool.NOTHING_QUEUED}"
