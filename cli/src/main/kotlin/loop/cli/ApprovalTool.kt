package loop.cli

import loop.core.broker.BrokerRequest
import loop.core.broker.BrokerTools
import loop.mcp.ToolReply

/**
 * Sends one `request_approval` of [action] for [reason] (m5-30) to the broker of `loop run`, which redacts both, checks
 * the deny list and `approvals.commands`, records a new request and tells the human, and words the answer: one JSON
 * object whose `status` is `pending`, `approved` or `denied`, or `error` for a structured failure, a tool error with an
 * `error` code (`deny_list`, `not_askable`, `too_many_approvals`, `invalid` for an empty or too long action or reason,
 * `store` when the store could not keep the request, `ended` once the attempt's last turn is over) after which the
 * turn goes on. Answered inside the turn like `request_resource`, never queued. An attempt that is not live fails
 * through [AttemptTool.refuse].
 */
internal suspend fun AttemptTool.requestApproval(
    env: AttemptTool.Env,
    action: String,
    reason: String,
): ToolReply = answer(env, BrokerRequest(token = "", tool = BrokerTools.REQUEST_APPROVAL, action = action, reason = reason))
