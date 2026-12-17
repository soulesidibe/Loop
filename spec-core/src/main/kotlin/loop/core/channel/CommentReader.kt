package loop.core.channel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import loop.api.AttemptId
import loop.api.RiskReview
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.SecureRandom
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * op-03: the reader of an approver's comment on a result waiting for approval, `channel.reader`, run as the guard model
 * is (m5-36, Loop-361): one read only session of [reviewer], the runtime the [model] name picks, with no tool at all
 * ([RiskReviewRequest.tools] false), in a new empty folder under [root] deleted once it answered, so it reads only its
 * prompt. The comment sits between untrusted fences ([ApprovalReading.prompt]). Its answer is data: a [Reading] holds the
 * decision Loop read from it and the session's answer; [spent] gets every session that ran, failed ones too, so the
 * caller writes its spend to the ledger.
 *
 * A session that fails, times out or gives no answer is a failed [Result]: the comment is neither read nor ignored, and
 * the next tick asks again. A comment with nothing left once its quotes are dropped is [ApprovalReading.Decision.None]
 * with no session.
 */
class CommentReader(
    private val reviewer: RiskReviewer,
    private val model: String,
    private val root: Path,
    private val timeout: Duration = TIMEOUT,
    private val fence: () -> String = ::randomFence,
    private val makeFolder: (Path) -> Path = { Files.createTempDirectory(it, FOLDER_PREFIX) },
    private val clock: Clock = Clock.System,
    /** Gets each session that ran, its start and its answer, to write its spend to the ledger. */
    private val spent: suspend (Instant, Result<RiskReview>) -> Unit = { _, _ -> },
) {
    /** What the reader read: the [decision], and the session's [review], null when no session ran. */
    data class Reading(
        val decision: ApprovalReading.Decision,
        val review: RiskReview?,
    )

    /**
     * Reads [text], the comment without its `loop:` prefix, written on the issue [identifier] ([issueId]) whose result
     * [attemptId] verified.
     */
    suspend fun read(
        identifier: String,
        issueId: String,
        attemptId: AttemptId?,
        text: String,
    ): Result<Reading> {
        val own = ApprovalReading.unquoted(text)
        if (own.isEmpty()) return Result.success(Reading(ApprovalReading.Decision.None, null))
        var folder: Path? = null
        try {
            try {
                withContext(Dispatchers.IO) {
                    Files.createDirectories(root)
                    folder = makeFolder(root)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return Result.failure(e)
            }
            val request =
                RiskReviewRequest(
                    workspace = folder ?: return Result.failure(IllegalStateException("no folder for the comment reader")),
                    model = model,
                    prompt = ApprovalReading.prompt(identifier, own, fence()),
                    timeoutMs = timeout.inWholeMilliseconds,
                    issueId = issueId,
                    issueIdentifier = identifier,
                    attemptId = attemptId,
                    tools = false,
                )
            val started = clock.now()
            val answer =
                try {
                    withTimeout(timeout) { reviewer.review(request) }
                } catch (e: TimeoutCancellationException) {
                    Result.failure(IllegalStateException("the comment reader did not answer within $timeout"))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            spent(started, answer)
            val review = answer.getOrElse { return Result.failure(it) }
            return Result.success(Reading(ApprovalReading.decision(review.text, ApprovalReading.cut(own)), review))
        } finally {
            folder?.let { withContext(NonCancellable + Dispatchers.IO) { delete(it) } }
        }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun delete(folder: Path) {
        runCatching { folder.deleteRecursively() }
    }

    companion object {
        /** How long the reader may take to answer one comment. */
        val TIMEOUT: Duration = 2.minutes

        /** The name of a reader's folder starts with it. */
        const val FOLDER_PREFIX = "comment-reader-"

        /**
         * Loop-469: deletes the reader folders a process left under [root], such as after a kill, which its `finally`
         * never ran for: those named with [FOLDER_PREFIX], last changed before [before]. A newer one may still be a
         * session's, and is kept. The folders deleted; one that cannot be read or deleted is skipped.
         */
        @OptIn(ExperimentalPathApi::class)
        fun sweep(
            root: Path,
            before: Instant,
        ): List<Path> {
            if (!Files.isDirectory(root)) return emptyList()
            val stale =
                runCatching {
                    Files.list(root).use { entries ->
                        entries
                            .filter { it.fileName.toString().startsWith(FOLDER_PREFIX) }
                            .filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                            .filter { folder ->
                                runCatching {
                                    Files.getLastModifiedTime(folder, LinkOption.NOFOLLOW_LINKS).toMillis() < before.toEpochMilliseconds()
                                }.getOrDefault(false)
                            }.toList()
                    }
                }.getOrDefault(emptyList())
            return stale.filter { runCatching { it.deleteRecursively() }.isSuccess }
        }

        private const val FENCE_BYTES = 12

        private fun randomFence(): String {
            val bytes = ByteArray(FENCE_BYTES)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
