package loop.cli

import loop.core.broker.BrokerClient
import loop.core.broker.BrokerRequest
import loop.core.broker.BrokerTools
import loop.core.workflow.HooksConfig
import loop.mcp.ToolReply
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Sends one `request_approval` of [action] for [reason] (m5-30) to the broker of `loop run`, which redacts both, checks
 * the deny list and `approvals.commands`, records a new request and tells the human, and words the answer: one JSON
 * object whose `status` is `pending`, `approved` or `denied`, or `error` for a structured failure, a tool error with an
 * `error` code (`deny_list`, `not_askable`, `too_many_approvals`, `invalid` for an empty or too long action or reason,
 * `store` when the store could not keep the request, `ended` once the attempt's last turn is over) after which the
 * turn goes on. Answered inside the turn like `request_resource`, never queued. An attempt that is not live fails
 * through [AttemptTool.refuse].
 *
 * Since m5-32 it waits [timeout], [ApprovalTool.TIMEOUT] unless a test gives a shorter one. A reply lost on the way
 * says [ApprovalTool.LOST_REPLY]: the request is recorded before it answers, and the same action asked again is a
 * poll, so calling again never asks twice.
 */
internal suspend fun AttemptTool.requestApproval(
    env: AttemptTool.Env,
    action: String,
    reason: String,
    timeout: Duration = ApprovalTool.TIMEOUT,
): ToolReply =
    answer(
        env,
        BrokerRequest(token = "", tool = BrokerTools.REQUEST_APPROVAL, action = action, reason = reason),
        timeout,
        ApprovalTool.LOST_REPLY,
    )

/** The wait of `request_approval` (m5-32). */
internal object ApprovalTool {
    /**
     * How long `loop tool` waits for a `request_approval`: the broker's own wait, [BrokerClient.TIMEOUT], plus the
     * default `hooks.timeout_ms`, under the broker's 150 s serve limit. Since Loop-179 `loop run` tells the human, its
     * `on_human_needed` hook included, once the request answered, so the margin covers a new request that waits for
     * the lock every attempt's requests share, a slow store, and an `ApprovalRequests` given no notice scope, which
     * tells the human before it answers.
     */
    val TIMEOUT: Duration = BrokerClient.TIMEOUT + HooksConfig().timeoutMs.milliseconds

    /** What a lost reply tells the agent, in place of [AttemptTool.MAY_APPLY_TWICE]. */
    const val LOST_REPLY =
        "A request loop run recorded stands, and calling request_approval again with the same action only polls it, " +
            "so it never asks twice."
}
