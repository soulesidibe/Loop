package loop.cli

import loop.core.broker.BrokerClient
import loop.core.broker.BrokerRequest
import loop.core.broker.BrokerTools
import loop.mcp.ToolReply
import kotlin.time.Duration.Companion.milliseconds

/**
 * `request_resource` and `release_resource` of `loop tool mcp` (m4-25, PLAN 6.9 and 6.10), answered inside the turn,
 * without the request queue that `submit_result`, `move` and `comment` use. Since m5-16 this process only sends the
 * call to the broker of `loop run` ([loop.core.broker.BrokerResources]), which takes, queues or marks the lock in the
 * store, runs the `read_only_check` of a release, and words the answer: this process opens no store and runs no
 * command. The resources it advertises come from the attempt's tool config snapshot, never `WORKFLOW.md`; the broker
 * holds the same list, the one of the workflow the attempt started with.
 *
 * Every answer is one JSON object: `status` is `granted`, `preparing`, `queued` or `released`, or `error` for a
 * structured failure, a tool error with an `error` code and a `message`, after which the turn goes on.
 */
internal class ResourceTools(
    private val tool: AttemptTool,
    private val env: AttemptTool.Env,
) {
    /** One `request_resource` call for the resource named [name]. */
    suspend fun request(name: String): ToolReply =
        tool.answer(env, BrokerRequest(token = "", tool = BrokerTools.REQUEST_RESOURCE, name = name))

    /**
     * One `release_resource` call for the resource named [name], which waits for the broker's own time and the
     * `read_only_check` `loop run` runs first.
     */
    suspend fun release(name: String): ToolReply =
        tool.answer(env, BrokerRequest(token = "", tool = BrokerTools.RELEASE_RESOURCE, name = name), RELEASE_TIMEOUT)

    private companion object {
        val RELEASE_TIMEOUT = BrokerClient.TIMEOUT + ShellResourceCommands.TIMEOUT_MS.milliseconds
    }
}
