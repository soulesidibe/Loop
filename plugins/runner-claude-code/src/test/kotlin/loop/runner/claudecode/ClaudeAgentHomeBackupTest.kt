package loop.runner.claudecode

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * m5-19: the agent home's real Time Machine exclusion, with `/usr/bin/tmutil`, on a temporary folder. Kept out of the
 * real Seatbelt classes of the cli, which run in the per push CI job: `tmutil addexclusion` takes about 11 seconds, and
 * those classes only record the exclusion they ask for. Skips off macOS.
 */
class ClaudeAgentHomeBackupTest {
    @Test
    fun `the agent home is excluded from Time Machine with tmutil`() {
        assumeTrue(Files.isExecutable(TMUTIL), "$TMUTIL is missing: Time Machine exists on macOS only")
        val root = Files.createTempDirectory("agent-home-backup").toRealPath()
        try {
            val agentHome = ClaudeAgentHome.of(root.resolve("loop-home"))
            agentHome.root.createDirectories()

            agentHome.excludeFromBackup().getOrThrow()

            assertContains(isExcluded(agentHome.root), "[Excluded]")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    /** What `tmutil isexcluded` says of [path]. */
    private fun isExcluded(path: Path): String {
        val process =
            ProcessBuilder(TMUTIL.toString(), "isexcluded", path.toString())
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .start()
        val output = process.inputStream.readAllBytes().decodeToString()
        assertEquals(true, process.waitFor(30, TimeUnit.SECONDS), "tmutil isexcluded did not end within 30 seconds")
        assertEquals(0, process.exitValue(), output)
        return output
    }

    private companion object {
        val TMUTIL: Path = Path.of("/usr/bin/tmutil")
    }
}
