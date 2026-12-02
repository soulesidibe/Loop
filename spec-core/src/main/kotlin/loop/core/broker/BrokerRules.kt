package loop.core.broker

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonObject
import loop.api.AttemptId
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The rules that treat every broker request as hostile (m5-16), since the agent can reach the socket without the tool
 * process: every key known and belonging to its tool, a move only to a state an agent may ask for, the operator's
 * tools never served, a size cap per request, a rate limit per attempt and a request id per request.
 */
object BrokerRules {
    /** The states an agent may move its issue to: hand it off for review, or ask for information. */
    val AGENT_STATES: List<String> = listOf("review", "needs_info")

    /** The calls that are a human's, never an agent's: an approval, an answer, a resume, a send back. */
    val HUMAN_TOOLS: Set<String> = setOf("approve", "deny", "answer", "resume", "send_back")

    /** The values of `ask`'s `kind`, the MCP server's own (PLAN 6.10). */
    val ASK_KINDS: List<String> = listOf("engineering", "design", "product", "human")

    /** The largest request line of every tool but [LARGE_TOOLS]: 256 KiB. */
    const val SMALL_REQUEST_BYTES = 256 * 1024

    /** The tools whose request may reach the socket's own cap, [BrokerSocket.MAX_REQUEST_BYTES]: a result, a full reply. */
    val LARGE_TOOLS: Set<String> = setOf(BrokerTools.SUBMIT_RESULT, BrokerTools.TOOL_OUTPUT)

    /** The most requests an attempt may send in [RATE_WINDOW]; past it, every request is refused until the window moves. */
    const val RATE_LIMIT = 120

    /** The window of [RATE_LIMIT]. */
    val RATE_WINDOW: Duration = 10.seconds

    /** The most request ids an attempt may use, so its ledger stays bounded; past it, every request is refused. */
    const val REQUESTS_PER_ATTEMPT = 50_000

    /** The longest request id. */
    const val REQUEST_ID_MAX = 64

    /** The longest tool name kept in a refusal or an event. */
    const val TOOL_NAME_MAX = 40

    /** The keys every request may carry, whatever its tool. */
    private val COMMON_KEYS = setOf("token", "tool", "request_id", "session_id", "turn_id", "expect_issue_ids", "expect_issue")

    /** The keys each tool reads beyond [COMMON_KEYS]. */
    private val TOOL_KEYS: Map<String, Set<String>> =
        mapOf(
            BrokerTools.MOVE to setOf("state"),
            BrokerTools.COMMENT to setOf("text"),
            BrokerTools.SUBMIT_RESULT to setOf("result"),
            BrokerTools.ASK to setOf("kind", "question", "options", "recommendation"),
            BrokerTools.FILE_FOLLOWUP to setOf("title", "body"),
            BrokerTools.REQUEST_RESOURCE to setOf("name"),
            BrokerTools.RELEASE_RESOURCE to setOf("name"),
            BrokerTools.TOOL_OUTPUT to setOf("name", "text"),
        )

    /** Every key of the protocol. */
    private val KEYS: Set<String> = COMMON_KEYS + TOOL_KEYS.values.flatten()

    /** The first key of [request] the protocol does not know, null when it knows them all. */
    fun unknownKey(request: JsonObject): String? = request.keys.firstOrNull { it !in KEYS }

    /** The first key of [request] that [tool] does not read, null when every key belongs to it. */
    fun foreignKey(
        tool: String,
        request: JsonObject,
    ): String? {
        val own = COMMON_KEYS + TOOL_KEYS[tool].orEmpty()
        return request.keys.firstOrNull { it !in own }
    }

    /** The largest request line of [tool], in bytes. */
    fun maxBytes(tool: String): Int = if (tool in LARGE_TOOLS) BrokerSocket.MAX_REQUEST_BYTES else SMALL_REQUEST_BYTES

    /**
     * The refusal of a request line that passed [SMALL_REQUEST_BYTES] before it was read in full, judged by its
     * [prefix]: null when it names one of [LARGE_TOOLS] as its `tool`, right after its `token`, as `loop tool` sends it,
     * so it may go on to [BrokerSocket.MAX_REQUEST_BYTES]. The tool is still checked again once the line is parsed.
     */
    fun largeRefusal(prefix: ByteArray): String? {
        val head = String(prefix, 0, minOf(prefix.size, HEAD_BYTES), Charsets.UTF_8)
        val tool = HEAD.find(head)?.groupValues?.get(1)
        return when {
            tool == null ->
                "the request is larger than ${SMALL_REQUEST_BYTES shr KIB_SHIFT} KiB and does not name " +
                    "${LARGE_TOOLS.joinToString(" or ")} right after its token, the only tools whose request may be larger. " +
                    "Nothing queued."
            tool in LARGE_TOOLS -> null
            else -> "the ${label(tool)} request is larger than ${SMALL_REQUEST_BYTES shr KIB_SHIFT} KiB. Nothing queued."
        }
    }

    /** The start of a request line as `loop tool` sends it: its token, then its tool. */
    private val HEAD = Regex("""^\s*\{\s*"token"\s*:\s*"[^"\\]{0,256}"\s*,\s*"tool"\s*:\s*"([^"\\]{1,64})"""")
    private const val HEAD_BYTES = 1024
    private const val KIB_SHIFT = 10

    /** True when [id] is a request id: letters, digits, `-` and `_`, 1 to [REQUEST_ID_MAX] characters. */
    fun isRequestId(id: String): Boolean = id.length in 1..REQUEST_ID_MAX && id.all(::isLabelChar)

    /** [value] cut to [max] characters of letters, digits, `-` and `_`, the others as `_`, for a refusal or an event. */
    fun label(
        value: String,
        max: Int = TOOL_NAME_MAX,
    ): String = value.take(max).map { if (isLabelChar(it)) it else '_' }.joinToString("")

    private fun isLabelChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'
}

/**
 * What the broker keeps of one live attempt (m5-16), in memory, dropped when its token is revoked: the times of its
 * last requests for the rate limit, the reply of each request id for the replays, and the follow ups it filed.
 */
internal class AttemptLedger {
    private val arrivals = ArrayDeque<Instant>()

    /** The start of the window whose rate limited refusal was recorded, so a flood records one per window. */
    private var floodRecordedAt: Instant? = null

    private val replies = ConcurrentHashMap<String, CompletableDeferred<BrokerReply>>()

    /** The follow ups the attempt queued, at most [loop.core.trackers.Followups.MAX_PER_ATTEMPT]. */
    var followups: Int = 0

    /** Held by an `ask` and a `file_followup` while they count and queue, so two at once cannot both pass the count. */
    val serial: Mutex = Mutex()

    /**
     * Counts a request arriving at [now]: [Admission.Admitted] within the limit, else [Admission.Limited], with
     * [Admission.Limited.record] true for the first refusal of its window.
     */
    @Synchronized
    fun admit(now: Instant): Admission {
        while (arrivals.isNotEmpty() && now - arrivals.first() >= BrokerRules.RATE_WINDOW) arrivals.removeFirst()
        if (arrivals.size >= BrokerRules.RATE_LIMIT) {
            val windowStart = arrivals.first()
            val record = floodRecordedAt != windowStart
            floodRecordedAt = windowStart
            return Admission.Limited(record)
        }
        arrivals.addLast(now)
        return Admission.Admitted
    }

    /**
     * The reply of the first request with [requestId] when there was one, which a replay waits for if it is still in
     * flight; else null, and the id is taken: [settle] gives its reply. Null too, with [full] true, when the attempt
     * used [BrokerRules.REQUESTS_PER_ATTEMPT] ids already.
     */
    suspend fun replayOf(requestId: String): Replay {
        val mine = CompletableDeferred<BrokerReply>()
        val first =
            synchronized(this) {
                if (!replies.containsKey(requestId) && replies.size >= BrokerRules.REQUESTS_PER_ATTEMPT) return Replay.Full
                replies.putIfAbsent(requestId, mine)
            } ?: return Replay.First
        return Replay.Of(first.await())
    }

    /** The reply of the request [requestId], which [replayOf] took. */
    fun settle(
        requestId: String,
        reply: BrokerReply,
    ) {
        replies[requestId]?.complete(reply)
    }

    sealed interface Admission {
        data object Admitted : Admission

        data class Limited(
            val record: Boolean,
        ) : Admission
    }

    sealed interface Replay {
        data object First : Replay

        data object Full : Replay

        data class Of(
            val reply: BrokerReply,
        ) : Replay
    }
}

/** The ledgers of the live attempts, by attempt id. */
internal class AttemptLedgers {
    private val ledgers = ConcurrentHashMap<AttemptId, AttemptLedger>()

    fun of(attemptId: AttemptId): AttemptLedger = ledgers.computeIfAbsent(attemptId) { AttemptLedger() }

    fun forget(attemptId: AttemptId) {
        ledgers.remove(attemptId)
    }
}
