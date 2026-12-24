package loop.core.broker

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.AttemptId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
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

    /**
     * The most files an attempt may have queued and not yet applied, its requests and its full replies together
     * (Loop-160), so a drain reads a bounded queue; past it, every request that would queue is refused until the drain.
     */
    const val MAX_QUEUED_FILES = 1_000

    /** The most bytes an attempt may have queued and not yet applied, like [MAX_QUEUED_FILES]: 32 MiB. */
    const val MAX_QUEUED_BYTES = 32L shl 20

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
            BrokerTools.REQUEST_APPROVAL to setOf("action", "reason"),
            BrokerTools.RUN_UI_TESTS to setOf("only_testing"),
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

    /**
     * The token of a request [line] as the broker reads it, null for a line that is not a JSON object with a string
     * `token` (Loop-160). The socket counts a request in flight against it before the broker checks it. Since Loop-178
     * it is the parsed one, the last of two `token` keys as for the broker, so decoy keys at the head of a line never
     * get an attempt more than its share.
     */
    fun tokenOf(line: String): String? =
        try {
            ((brokerJson.parseToJsonElement(line) as? JsonObject)?.get("token") as? JsonPrimitive)?.takeIf { it.isString }?.content
        } catch (e: SerializationException) {
            null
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
 * last requests for the rate limit, the reply of each request id for the replays, the follow ups it filed, the reasons
 * it recorded in the current window (Loop-160), and its [gate].
 */
internal class AttemptLedger {
    private val arrivals = ArrayDeque<Instant>()

    /** The start of the window whose rate limited refusal was recorded, so a flood records one per window. */
    private var floodRecordedAt: Instant? = null

    /** When each refusal reason, or a replay, was last recorded. */
    private val recordedAt = HashMap<String, Instant>()

    private val replies = ConcurrentHashMap<String, CompletableDeferred<BrokerReply>>()

    /** The follow ups the attempt queued, at most [loop.core.trackers.Followups.MAX_PER_ATTEMPT]. */
    var followups: Int = 0

    /** Held by an `ask` and a `file_followup` while they count and queue, so two at once cannot both pass the count. */
    val serial: Mutex = Mutex()

    /** The attempt's writes, closed when it ends (Loop-160). */
    val gate: AttemptGate = AttemptGate()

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
     * True when a call refused for [reason], or replayed, at [now] is recorded (Loop-160): the first of its reason in
     * [BrokerRules.RATE_WINDOW], so a hostile attempt cannot fill the store with refusals and replays.
     */
    @Synchronized
    fun records(
        reason: String,
        now: Instant,
    ): Boolean {
        val last = recordedAt[reason]
        if (last != null && now - last < BrokerRules.RATE_WINDOW) return false
        recordedAt[reason] = now
        return true
    }

    /**
     * The reply of the first request with [requestId] when there was one, which a replay waits for if it is still in
     * flight; else [Replay.First], and the id is taken: [settle] gives its reply. [Replay.Full] when the attempt used
     * [BrokerRules.REQUESTS_PER_ATTEMPT] ids already.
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

    /**
     * The reply of the request [requestId], which [replayOf] took. A replay in flight gets it; a later one gets it too
     * when [keep], else the id is free again (Loop-160), so a retry after a transient failure runs again.
     */
    fun settle(
        requestId: String,
        reply: BrokerReply,
        keep: Boolean = true,
    ) {
        val deferred = replies[requestId] ?: return
        if (!keep) replies.remove(requestId, deferred)
        deferred.complete(reply)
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

/**
 * The writes of one attempt from `loop run`'s side of the broker (Loop-160): what a request queues in the attempt
 * directory, a full reply it keeps, a resource lock it takes or marks. Once [close]d at the attempt's end, before its
 * final drain and its resource free, every write is refused, and [close] returns only once the writes in flight are
 * done, so no request lands after the drain to be dropped after an ok reply, and no lock is taken after the free.
 */
class AttemptGate {
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private var closed = false
    private var writing = 0
    private val serials = ConcurrentHashMap<String, Mutex>()

    /** The mutex of [key], so the calls that hold it run one at a time for this attempt. */
    fun serial(key: String): Mutex = serials.computeIfAbsent(key) { Mutex() }

    /** [block]'s value, or null without running it when the attempt is closed. */
    suspend fun <T> write(block: suspend () -> T): T? {
        lock.withLock {
            if (closed) return null
            writing++
        }
        try {
            return block()
        } finally {
            lock.withLock {
                writing--
                if (writing == 0) idle.signalAll()
            }
        }
    }

    /** Refuses every later write, then waits up to [wait] for the writes in flight. Idempotent. */
    fun close(wait: Duration = CLOSE_WAIT) {
        lock.withLock {
            closed = true
            var left = wait.inWholeNanoseconds
            while (writing > 0 && left > 0) left = idle.awaitNanos(left)
        }
    }

    companion object {
        /** The longest a close waits for the writes in flight: a queue write or a store change, each short. */
        val CLOSE_WAIT: Duration = 10.seconds
    }
}

/**
 * The ledgers of the live attempts, by attempt id. A forgotten attempt never gets a new one (Loop-160), so a request
 * that passed its token check just before the revoke finds the attempt ended. Its id is kept [FORGOTTEN_KEEP] only:
 * the token is revoked before the forget, so a request that has not passed the check by then never will, and a long
 * run keeps no id per ended attempt.
 */
internal class AttemptLedgers(
    private val clock: Clock = Clock.System,
) {
    private val ledgers = ConcurrentHashMap<AttemptId, AttemptLedger>()

    /** The forgotten attempt ids, with when each was forgotten. */
    private val forgotten = ConcurrentHashMap<AttemptId, Instant>()

    /** How many forgotten attempt ids are kept. */
    val forgottenCount: Int get() = forgotten.size

    /** The ledger of [attemptId], null once it is forgotten. */
    fun of(attemptId: AttemptId): AttemptLedger? {
        if (forgotten.containsKey(attemptId)) return null
        val ledger = ledgers.computeIfAbsent(attemptId) { AttemptLedger() }
        if (!forgotten.containsKey(attemptId)) return ledger
        ledgers.remove(attemptId, ledger)
        return null
    }

    /**
     * Closes the attempt's [AttemptLedger.gate], waiting for its writes in flight, then drops its ledger, and the ids
     * forgotten more than [FORGOTTEN_KEEP] ago.
     */
    fun forget(attemptId: AttemptId) {
        val now = clock.now()
        forgotten[attemptId] = now
        forgotten.entries.removeIf { now - it.value > FORGOTTEN_KEEP }
        ledgers.remove(attemptId)?.gate?.close()
    }

    companion object {
        /**
         * How long a forgotten id is kept, far above the moment between a request's token check and its ledger, and
         * above the longest a request is handled, [BrokerSocket.SERVE_TIMEOUT].
         */
        val FORGOTTEN_KEEP: Duration = 10.minutes
    }
}
