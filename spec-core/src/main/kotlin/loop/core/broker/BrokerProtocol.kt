package loop.core.broker

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One request to the broker (m5-15): one JSON line per connection, answered by one [BrokerReply] line. [token] names
 * the attempt, and through it the issue: no field of a request ever does. Since m5-16 every request is hostile
 * ([BrokerRules]): a key the protocol does not know, an `issue` or an `attempt_id` for example, is refused, and so is
 * a field that does not belong to the [tool]. [requestId] is required, and a replay of it changes nothing.
 * [expectIssueIds] can only refuse a request. [sessionId] and [turnId] are labels of the recorded event only, and only
 * until the attempt's first turn started: from then on the broker records the turn it knows ([AttemptGrant.activeTurn]),
 * since a tool process that lives across turns keeps the ids of the turn that spawned it.
 */
@Serializable
data class BrokerRequest(
    val token: String,
    /** One of [BrokerTools.ALL]. */
    val tool: String,
    /** The state of a `move`. */
    val state: String? = null,
    /** The text of a `comment`, or the full text of a trimmed reply for `tool_output` (m5-16). */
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
    /**
     * The id of this request within its attempt (m5-16), letters, digits, `-` and `_`, at most
     * [BrokerRules.REQUEST_ID_MAX] characters. A second request of the attempt with the same id gets the first
     * reply back and changes nothing.
     */
    @SerialName("request_id") val requestId: String? = null,
    /** The resource of `request_resource` and `release_resource`, or the tool of a `tool_output` (m5-16). */
    val name: String? = null,
    /** The kind of an `ask` (m5-16), one of [BrokerRules.ASK_KINDS]. */
    val kind: String? = null,
    /** The question of an `ask` (m5-16). */
    val question: String? = null,
    /** The options of an `ask` (m5-16). */
    val options: List<String>? = null,
    /** The recommendation of an `ask` (m5-16). */
    val recommendation: String? = null,
    /** The title of a `file_followup` (m5-16). */
    val title: String? = null,
    /** The body of a `file_followup` (m5-16). */
    val body: String? = null,
    /** The host or the command a `request_approval` asks for (m5-30). */
    val action: String? = null,
    /** Why a `request_approval` needs its action (m5-30). */
    val reason: String? = null,
    /** Optional test filters for `run_ui_tests`, each validated against `IosTestIdentifiers.VALID`. */
    @SerialName("only_testing") val onlyTesting: List<String>? = null,
)

/**
 * The answer to a [BrokerRequest]. [ok] true: the request is handled for the issue named [issue], the token's own,
 * with the [chars] of a comment or the [status] of a result, and a [warning] when the store did not record its event.
 * A tool that answers JSON (m5-16: `ask`, `file_followup` and the resource tools, m5-30: `request_approval`) gets its [answer], the JSON text the
 * agent reads, and [answerError] true when that answer is a structured failure, a tool error. [ok] false: nothing is
 * queued or changed, [message] says why and [exit] is the `loop tool` exit code to end with.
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
    val answer: String? = null,
    @SerialName("answer_error") val answerError: Boolean? = null,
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

/**
 * The tools the broker serves: the queued ones of m5-15, and since m5-16 the ones the tool process answered from the
 * store, so it opens none: `ask`, `file_followup`, the resource tools, and `tool_output`, the full text of a reply the
 * tool process trimmed, kept for the attempt file. Since m5-30 `request_approval` too.
 */
object BrokerTools {
    const val MOVE = "move"
    const val COMMENT = "comment"
    const val SUBMIT_RESULT = "submit_result"
    const val ASK = "ask"
    const val FILE_FOLLOWUP = "file_followup"
    const val REQUEST_RESOURCE = "request_resource"
    const val RELEASE_RESOURCE = "release_resource"
    const val TOOL_OUTPUT = "tool_output"

    /** m5-30: an approval asked of a human in the middle of a run, answered inside the turn. */
    const val REQUEST_APPROVAL = "request_approval"

    /** Triggers the workflow's `ios_ui_test` check inside the turn over the host broker. */
    const val RUN_UI_TESTS = "run_ui_tests"
    val ALL: Set<String> =
        setOf(
            MOVE,
            COMMENT,
            SUBMIT_RESULT,
            ASK,
            FILE_FOLLOWUP,
            REQUEST_RESOURCE,
            RELEASE_RESOURCE,
            TOOL_OUTPUT,
            REQUEST_APPROVAL,
            RUN_UI_TESTS,
        )
}

/** The env names through which an attempt's processes reach the broker. */
object BrokerEnv {
    /** The absolute path of the broker's socket. */
    const val SOCKET = "LOOP_BROKER_SOCKET"

    /** The attempt's token. */
    const val TOKEN = "LOOP_BROKER_TOKEN"
}

/**
 * The JSON of the protocol. A reply's unknown keys are ignored, so an older client reads a newer reply; a request is
 * checked key by key before it is decoded ([BrokerRules.unknownKey]), so no key the broker does not read gets in.
 */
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
