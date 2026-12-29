package loop.core.orchestrator

import loop.api.SecretRedactor
import loop.api.TrackerError
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** When an outage of a tracker starts, changes and ends, when the human is told, and what its reason shows. */
class TrackerOutagesTest {
    private val start = Instant.parse("2026-12-29T10:00:00Z")
    private var now = start
    private val outages =
        TrackerOutages(
            object : Clock {
                override fun now() = now
            },
        )

    private fun failed(after: Duration = 30.seconds): TrackerOutages.Change {
        now += after
        return outages.polled(mapOf("gh" to "refused"))
    }

    @Test
    fun `an outage starts once, keeps the time of its first failed poll and ends at the first answer`() {
        assertEquals(listOf(start), outages.polled(mapOf("gh" to "refused")).started.map { it.since })

        val again = failed()
        assertEquals(0, again.started.size + again.changed.size + again.ended.size)
        now += 30.seconds
        val changed = outages.polled(mapOf("gh" to "no network")).changed.single()
        assertEquals(start to "no network", changed.since to changed.reason)

        assertEquals(listOf("gh"), outages.polled(emptyMap()).ended.map { it.tracker })
        assertEquals(0, outages.polled(emptyMap()).ended.size)
    }

    @Test
    fun `the human is told once per outage, never for one that lasts under two minutes`() {
        assertEquals(0, failed().due.size)
        repeat(3) { assertEquals(0, failed().due.size) }
        assertEquals(1, failed().due.size, "two minutes after the first failed poll")
        repeat(20) { assertEquals(0, failed().due.size) }

        outages.polled(emptyMap())
        repeat(4) { assertEquals(0, failed().due.size, "a new outage") }
        assertEquals(1, failed().due.size)
    }

    @Test
    fun `two failed polls far apart tell nobody, the third does`() {
        assertEquals(0, failed().due.size)
        assertEquals(0, failed(600.minutes).due.size, "a Mac that slept between two failed polls")
        assertEquals(1, failed().due.size)
    }

    @Test
    fun `a reason is one short line with no secret, no user and no query of a URL`() {
        val redactor = SecretRedactor().apply { learn(mapOf("TOKEN" to "s3cr3t-value")) }
        val reason = { error: Throwable -> TrackerOutages.reasonOf(error, redactor::redact) }

        assertEquals("The tracker answered 401: Bad credentials", reason(TrackerError.Status(401, "Bad credentials")))
        assertEquals(
            "Malformed issue at https://api.example.com/issues item 3",
            reason(TrackerError.Malformed("https://me:pw@api.example.com/issues?state=open&key=abc, item 3")),
        )
        assertEquals("refused [redacted:TOKEN] twice", reason(TrackerError.Unavailable(IOException("refused s3cr3t-value\n twice."))))
        assertEquals(200, reason(IOException("x".repeat(500))).length)
        assertEquals("cannot read /p/issues, access denied", reason(TrackerError.Unavailable(AccessDeniedException("/p/issues"))))
        assertEquals("/p/issues does not exist", reason(TrackerError.Unavailable(NoSuchFileException("/p/issues"))))
    }
}
