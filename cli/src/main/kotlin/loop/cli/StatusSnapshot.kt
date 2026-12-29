package loop.cli

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import loop.core.operator.LineCounts
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * What a live `loop run` keeps in `<LOOP_HOME>/runs/<project_id>.status.json` (op-15): the parts of the status line,
 * the line itself, redacted, the run they are of and when the run last counted them. `loop status --line` prints the
 * line from it without opening the store, and a shell status line can read it as it is.
 */
@Serializable
internal data class StatusSnapshot(
    @SerialName("run_id") val runId: String,
    /** When the run last counted, ISO 8601: a snapshot older than [StatusSnapshots.FRESH] is stale. */
    val ts: String,
    val running: Int,
    /** What waits for the operator, the mid-run requests included. */
    val waiting: Int,
    @SerialName("approval_requests") val approvalRequests: Int,
    /** What the project spent in the last 24 hours, its running attempts so far included, null when not a finite number. */
    @SerialName("spend_usd") val spendUsd: Double?,
    @SerialName("budget_usd") val budgetUsd: Double?,
    val line: String,
    /** The trackers that do not answer the run, left out of the file when every tracker answers. */
    @SerialName("silent_trackers") val silentTrackers: List<SilentTracker> = emptyList(),
) {
    /** A tracker that has not answered since [since], ISO 8601, and why its last poll failed. */
    @Serializable
    data class SilentTracker(
        val tracker: String,
        val since: String,
        val reason: String,
    )
}

/**
 * The status snapshot file of one project's run (op-15). [write] replaces it through a temporary file of the same
 * folder and a rename, so a reader never sees half of it; the run file's [RunLock.release] removes it at the end of the
 * run. [fresh] is the reader's side.
 */
internal object StatusSnapshots {
    /** How old a snapshot may be and still be printed: a live run writes one at least every [HEARTBEAT]. */
    val FRESH: Duration = 90.seconds

    /** How often a live run writes its snapshot when nothing in it changed, so a reader knows it still counts. */
    val HEARTBEAT: Duration = 30.seconds

    /** How often a live run counts again. */
    val TICK: Duration = 2.seconds

    private val JSON = Json { ignoreUnknownKeys = true }

    /** The snapshot of [counts] for [runId] at [now], its line passed through [redact]. */
    fun of(
        counts: LineCounts,
        runId: String,
        now: Instant,
        redact: (String) -> String,
    ): StatusSnapshot =
        StatusSnapshot(
            runId = runId,
            ts = now.toString(),
            running = counts.running ?: 0,
            waiting = counts.waiting,
            approvalRequests = counts.requests,
            spendUsd = counts.usd.takeIf { it.isFinite() },
            budgetUsd = counts.budgetUsd?.takeIf { it.isFinite() },
            line = redact(counts.line()),
            silentTrackers =
                counts.silentTrackers.map { StatusSnapshot.SilentTracker(it.tracker, it.since.toString(), redact(it.reason)) },
        )

    /** Replaces [file] with [snapshot], atomically. */
    fun write(
        file: Path,
        snapshot: StatusSnapshot,
    ) {
        Files.createDirectories(file.parent)
        val temp = Files.createTempFile(file.parent, ".${file.fileName}", ".tmp")
        try {
            Files.writeString(temp, JSON.encodeToString(StatusSnapshot.serializer(), snapshot))
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /**
     * The line of [file] when it is of the live run [runId] and was counted at most [FRESH] before [now], not later
     * than a few seconds after it, else null: a missing, unreadable, stale snapshot or one of another run.
     */
    fun fresh(
        file: Path,
        runId: String,
        now: Instant,
    ): String? {
        val snapshot =
            try {
                JSON.decodeFromString(StatusSnapshot.serializer(), Files.readString(file))
            } catch (e: IOException) {
                return null
            } catch (e: IllegalArgumentException) {
                // Also a serialization failure, and a bad ts below.
                return null
            }
        if (snapshot.runId != runId) return null
        val ts = runCatching { Instant.parse(snapshot.ts) }.getOrNull() ?: return null
        val age = now - ts
        return snapshot.line.takeIf { age <= FRESH && age >= -CLOCK_SKEW }
    }

    /** How far in the future a snapshot's time may be, for two clocks a little apart. */
    private val CLOCK_SKEW: Duration = 5.seconds
}

/**
 * The writer of a live run's status snapshot (op-15): each [tick] counts with [counts] and writes the snapshot when what
 * it says changed, or when the last write is [StatusSnapshots.HEARTBEAT] old. A count or a write that fails goes to
 * [onFailure] once, until one succeeds again, and the next tick tries again.
 */
internal class StatusSnapshotWriter(
    private val file: Path,
    private val runId: String,
    private val clock: Clock,
    private val redact: (String) -> String,
    private val counts: suspend () -> Result<LineCounts>,
    private val onFailure: (String) -> Unit,
) {
    private var written: StatusSnapshot? = null
    private var writtenAt: Instant? = null
    private var failing = false

    suspend fun tick() {
        val now = clock.now()
        val snapshot =
            counts()
                .map { StatusSnapshots.of(it, runId, now, redact) }
                .getOrElse { return failed("cannot count the status line: ${it.sentence()}") }
        val last = written
        val lastAt = writtenAt
        val same = last != null && last.copy(ts = snapshot.ts) == snapshot
        if (same && lastAt != null && now - lastAt < StatusSnapshots.HEARTBEAT) return
        try {
            StatusSnapshots.write(file, snapshot)
        } catch (e: Exception) {
            // A snapshot that cannot be written never stops the run.
            return failed("cannot write the status snapshot at $file: ${(e as? IOException)?.ioSentence() ?: e.sentence()}")
        }
        written = snapshot
        writtenAt = now
        failing = false
    }

    private fun failed(reason: String) {
        if (!failing) onFailure(reason)
        failing = true
    }
}
