package loop.resource.ios

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/**
 * How many tests of a run ended which way, from the result bundle of `xcodebuild`. The app and the tests print to the same
 * output as `xcodebuild`, so a count in that output proves nothing.
 */
@Serializable
internal data class TestCounts(
    private val passedTests: Int,
    private val failedTests: Int,
    private val skippedTests: Int,
    private val expectedFailures: Int,
) {
    /** Why the run proves nothing, null when a test passed or failed as it expects: `xcodebuild` exits 0 when no test runs or all are skipped. */
    fun noTestReason(testPlan: String?): String? =
        when {
            passedTests + expectedFailures > 0 -> null
            failedTests > 0 -> "xcodebuild exited 0, but no test passed and $failedTests failed"
            skippedTests > 0 -> "no test ran: each of the $skippedTests selected tests was skipped"
            testPlan != null -> "no test ran: the test plan $testPlan or only_testing matches none"
            else -> "no test ran: the scheme or only_testing matches none"
        }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }
        private val TIMEOUT = 60.seconds

        /** Reads the result bundle [bundle], which needs Xcode 16. Throws when it cannot, since a run with no count proves nothing. */
        fun read(
            xcrun: Xcrun,
            bundle: Path,
        ): TestCounts {
            val summary = xcrun.run(listOf("xcresulttool", "get", "test-results", "summary", "--path", "$bundle", "--compact"), TIMEOUT)
            return try {
                JSON.decodeFromString<TestCounts>(summary)
            } catch (e: IllegalArgumentException) {
                throw IOException("xcresulttool printed no test counts", e)
            }
        }
    }
}
