package loop.core.broker

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One request to the broker (m5-15): one JSON line per connection, answered by one [BrokerReply] line. [token] names
 * the attempt, and through it the issue: no field of a request ever does, and a field the broker does not know, an
 * `issue` or an `attempt_id` for example, is ignored. [expectIssueIds] can only refuse a request. [sessionId] and [turnId] are labels of the recorded event only.
 */
@Serializable
data class BrokerRequest(
    val token: String,
    /** [BrokerTools.MOVE], [BrokerTools.COMMENT] or [BrokerTools.SUBMIT_RESULT]. */
    val tool: String,
    /** The state of a `move`. */
    val state: String? = null,
    /** The text of a `comment`. */
    val text: String? = null,
    /** The PLAN section 7 JSON text of a `submit_result`. */
    val result: String? = null,
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("turn_id") val turnId: String? = null,
    /**
     * A precondition, never a pick: the core ids under which the client takes its issue, from its env. The broker
     * refuses a token of another issue, so an env that mixes two attempts queues nothing, and otherwise acts on the
     * token's issue as without it. A client that leaves it out gets no check.
     */
    @SerialName("expect_issue_ids") val expectIssueIds: List<String>? = null,
    /** How the client names its issue, for the refusal of [expectIssueIds]. */
    @SerialName("expect_issue") val expectIssue: String? = null,
)

/**
 * The answer to a [BrokerRequest]. [ok] true: the request is queued for the issue named [issue], the token's own,
 * with the [chars] of a comment or the [status] of a result, and a [warning] when the store did not record its event.
 * [ok] false: nothing is queued, [message] says why and [exit] is the `loop tool` exit code to end with.
 */
@Serializable
data class BrokerReply(
    val ok: Boolean,
    val issue: String? = null,
    val chars: Int? = null,
    val status: String? = null,
    val warning: String? = null,
    val exit: Int? = null,
    val message: String? = null,
) {
    companion object {
        /** A request the broker refuses, with the `loop tool` exit code [exit]. */
        fun refused(
            message: String,
            exit: Int,
        ): BrokerReply = BrokerReply(ok = false, exit = exit, message = message)

        /** The `loop tool` exit codes a refusal carries. */
        const val EXIT_FAILURE = 1
        const val EXIT_REJECTED_ARGUMENT = 2
        const val EXIT_NOT_LIVE = 5
    }
}

/** The tools the broker serves in m5-15, the queued ones. */
object BrokerTools {
    const val MOVE = "move"
    const val COMMENT = "comment"
    const val SUBMIT_RESULT = "submit_result"
    val ALL: Set<String> = setOf(MOVE, COMMENT, SUBMIT_RESULT)
}

/** The env names through which an attempt's processes reach the broker. */
object BrokerEnv {
    /** The absolute path of the broker's socket. */
    const val SOCKET = "LOOP_BROKER_SOCKET"

    /** The attempt's token. */
    const val TOKEN = "LOOP_BROKER_TOKEN"
}

/** The JSON of the protocol: unknown keys ignored, so a request cannot steer anything with a field the broker does not read. */
internal val brokerJson: Json =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

/** [request] as one protocol line, without its newline. */
fun encodeRequest(request: BrokerRequest): String = brokerJson.encodeToString(BrokerRequest.serializer(), request)

/** [reply] as one protocol line, without its newline. */
fun encodeReply(reply: BrokerReply): String = brokerJson.encodeToString(BrokerReply.serializer(), reply)

/** The reply of [line], or null when it is not one. */
fun decodeReply(line: String): BrokerReply? =
    try {
        brokerJson.decodeFromString(BrokerReply.serializer(), line)
    } catch (e: IllegalArgumentException) {
        null
    }
