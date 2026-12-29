package loop.core.orchestrator

import loop.core.events.PrintableText
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * The trackers that do not answer the polls of this run, each from its first failed poll to the next poll it answers. An
 * outage is worth one record when it starts, one more each time its reason changes, and one when it ends. It is worth one
 * notice, at a poll that fails at least [NOTICE_AFTER] after the first and is at least the [NOTICE_POLLS]th in a row, so
 * a failed poll that the next ones make good tells nobody, whatever `polling.interval_ms` is.
 *
 * Kept in memory only, like [RunnerHold]: a restart forgets it, and an outage that lasts is a new one for the new run.
 * Not thread safe: the orchestrator calls it from its single threaded dispatcher only.
 */
internal class TrackerOutages(
    private val clock: Clock,
) {
    /** The outage of [tracker] since its first failed poll, with the [reason] of the last one. */
    data class Outage(
        val tracker: String,
        val since: Instant,
        val reason: String,
        /** The failed polls in a row. */
        val polls: Int = 1,
        val noticed: Boolean = false,
    )

    /** What one poll changed: the outages that [started], [changed] their reason, [ended], or are [due] their notice. */
    class Change(
        val started: List<Outage>,
        val changed: List<Outage>,
        val ended: List<Outage>,
        val due: List<Outage>,
    )

    private val open = linkedMapOf<String, Outage>()

    /** One poll in which the trackers of [failures] failed, each for its reason, and every other tracker answered. */
    fun polled(failures: Map<String, String>): Change {
        val now = clock.now()
        val started = mutableListOf<Outage>()
        val changed = mutableListOf<Outage>()
        val due = mutableListOf<Outage>()
        for ((tracker, reason) in failures) {
            val known = open[tracker]
            var outage = known?.copy(reason = reason, polls = known.polls + 1) ?: Outage(tracker, now, reason)
            when (known?.reason) {
                null -> started += outage
                reason -> Unit
                else -> changed += outage
            }
            if (!outage.noticed && outage.polls >= NOTICE_POLLS && now - outage.since >= NOTICE_AFTER) {
                outage = outage.copy(noticed = true)
                due += outage
            }
            open[tracker] = outage
        }
        val ended = open.values.filter { it.tracker !in failures }
        ended.forEach { open -= it.tracker }
        return Change(started, changed, ended, due)
    }

    companion object {
        /** How long a tracker fails before the human is told. */
        val NOTICE_AFTER: Duration = 2.minutes

        /** How many polls in a row fail before the human is told, for a long polling interval or a Mac that slept. */
        const val NOTICE_POLLS = 3

        private const val REASON_MAX = 200

        /** How deep a cause is looked for, so a chain that loops ends. */
        private const val CAUSES = 5

        private val USER_INFO = Regex("""(?<=://)[^\s/?#@]*@""")
        private val QUERY = Regex("""(://[^\s?#"'<>]*)[?#][^\s"'<>]*""")

        /**
         * Why a tracker did not answer, as one short printable line: redacted first, so a cut never splits a secret, then
         * with no user and no query in a URL. A file or folder that cannot be read says so, not only its path.
         */
        fun reasonOf(
            error: Throwable,
            redact: (String) -> String,
        ): String {
            val file = generateSequence(error) { it.cause }.take(CAUSES).filterIsInstance<FileSystemException>().firstOrNull()
            val why =
                when {
                    file?.file == null -> error.message ?: error::class.simpleName ?: "unknown error"
                    file is AccessDeniedException -> "cannot read ${file.file}, access denied"
                    file is NoSuchFileException -> "${file.file} does not exist"
                    else -> "cannot read ${file.file}, ${file.reason ?: file::class.simpleName}"
                }
            val shown = redact(why).replace(USER_INFO, "").replace(QUERY) { it.groupValues[1] }
            return PrintableText.cut(PrintableText.oneLine(shown), REASON_MAX).trim().trimEnd('.')
        }
    }
}
