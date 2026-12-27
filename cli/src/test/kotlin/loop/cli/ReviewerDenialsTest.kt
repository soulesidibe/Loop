package loop.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.FakeRunnerSandbox
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RiskReview
import loop.api.RiskReviewError
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * m5-19, send back 5 of PR #218: the denials read of a merge risk reviewer are recorded, of the kind `reviewer`, also when
 * it was stopped before it ended, on its timeout or a cancellation. When a stopped one read none at all, the cli records
 * that as a `sandbox_denials_incomplete` event. A review that ended records none.
 */
class ReviewerDenialsTest {
    private val recorded = ConcurrentLinkedQueue<RecordedEvent>()
    private val record = ReviewerDenials.Record(ProjectId("p"), null, Redactor.NONE, Clock.System) { recorded.add(it) }
    private val request =
        RiskReviewRequest(
            Path.of("/tmp/w"),
            "claude-sonnet-5-5",
            "Review this.",
            1_000,
            issueId = "default:t-1",
            attemptId = AttemptId("a-1"),
        )

    private fun denials(reviewer: RiskReviewer) = ReviewerDenials(reviewer, RecordingRunnerSandbox(NoSandbox), record)

    private fun incomplete(): List<RecordedEvent> = recorded.filter { it.kind == SandboxDenialsIncomplete.name }

    @Test
    fun `a reviewer stopped on its timeout records its denials as incomplete, of kind reviewer`() {
        val result = runBlocking { denials { Result.failure(RiskReviewError.Timeout("no answer within 1000 ms")) }.review(request) }

        assertTrue(result.exceptionOrNull() is RiskReviewError.Timeout, "$result")
        val event = incomplete().single()
        assertEquals(SandboxDenied.REVIEWER, event.data[SandboxDenialsIncomplete.PROCESS])
        assertEquals(AttemptId("a-1"), event.attemptId)
        assertTrue("stopped before it ended" in event.data[SandboxDenialsIncomplete.REASON].orEmpty(), "${event.data}")
    }

    @Test
    fun `a reviewer stopped on its timeout whose denials were read records them, and no incomplete read`() {
        val fake = FakeRunnerSandbox(Path.of("/tmp/loop-home"), listOf(SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519")))
        val recording = RecordingRunnerSandbox(fake)
        val reviewer =
            RiskReviewer {
                recording.sandbox.wrap(SandboxCommand(listOf("claude"), it.workspace, emptyMap()), SandboxProfile()).denials()
                Result.failure(RiskReviewError.Timeout("no answer within 1000 ms"))
            }

        runBlocking { ReviewerDenials(reviewer, recording, record).review(request) }

        val event = recorded.single()
        assertEquals(SandboxDenied.name, event.kind)
        assertTrue("/Users/me/.ssh/id_ed25519" in event.data.values, "${event.data}")
        assertEquals(SandboxDenied.REVIEWER, event.data[SandboxDenied.PROCESS])
    }

    @Test
    fun `a cancelled review records its denials as incomplete, of kind reviewer`() {
        val started = CompletableDeferred<Unit>()
        val reviewer =
            denials {
                started.complete(Unit)
                awaitCancellation()
            }

        runBlocking {
            val review = async { reviewer.review(request) }
            withTimeout(10.seconds) { started.await() }
            review.cancel()
            runCatching { review.await() }
        }

        assertEquals(listOf(SandboxDenied.REVIEWER), incomplete().map { it.data[SandboxDenialsIncomplete.PROCESS] })
    }

    @Test
    fun `a review that ended, answered or crashed, records no incomplete read`() {
        runBlocking {
            denials { Result.success(RiskReview("{}", null, null)) }.review(request)
            denials { Result.failure(RiskReviewError.Crashed("claude exited with code 1")) }.review(request)
        }

        assertEquals(emptyList(), incomplete())
    }

    @Test
    fun `RecordingRunnerSandbox forwards recordDenials false to its delegate`() {
        val seen = mutableListOf<Boolean>()
        val delegate =
            object : RunnerSandbox by NoSandbox {
                override val sandbox: Sandbox =
                    object : Sandbox {
                        override val kind: String = "seatbelt"

                        override fun wrap(
                            command: SandboxCommand,
                            profile: SandboxProfile,
                        ): SandboxedCommand = error("expected 3-arg wrap")

                        override fun wrap(
                            command: SandboxCommand,
                            profile: SandboxProfile,
                            recordDenials: Boolean,
                        ): SandboxedCommand {
                            seen += recordDenials
                            return object : SandboxedCommand {
                                override val argv: List<String> = command.argv
                                override val environment: Map<String, String> = command.environment

                                override fun denials(): List<SandboxDenial> = emptyList()
                            }
                        }
                    }
            }
        val recording = RecordingRunnerSandbox(delegate)

        recording.sandbox.wrap(SandboxCommand(listOf("security"), Path.of("/tmp"), emptyMap()), SandboxProfile(), recordDenials = false)

        assertEquals(listOf(false), seen)
        assertFalse(seen.single())
    }

    /** A sandbox never used: the reviewers of these cases start no process. */
    private object NoSandbox : RunnerSandbox {
        override val sandbox: Sandbox get() = error("no process starts")
        override val loopHome: Path = Path.of("/tmp/no-loop-home")
        override val userTemp: Path = Path.of("/tmp/no-user-temp")

        override fun environment(
            ctx: AttemptContext,
            env: Map<String, String>,
            temp: Path,
        ): Map<String, String> = error("no process starts")

        override fun agent(
            ctx: AttemptContext,
            process: RunnerProcess,
        ): SandboxProfile = error("no process starts")

        override fun reviewer(
            workspace: Path,
            process: RunnerProcess,
        ): SandboxProfile = error("no process starts")

        override fun agentHome(needs: SandboxNeeds): SandboxProfile = error("no process starts")
    }
}
