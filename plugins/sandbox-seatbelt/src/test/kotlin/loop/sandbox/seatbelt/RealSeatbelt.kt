package loop.sandbox.seatbelt

import org.junit.jupiter.api.Assumptions.abort
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.fail

/**
 * Whether a real `sandbox-exec` can apply a profile here (m5-38). A real Seatbelt test skips with a reason off macOS and
 * inside an outer sandbox, where `sandbox-exec` fails with `sandbox_apply: Operation not permitted`, and fails instead
 * when `LOOP_SEATBELT_REQUIRED` is set, as in the macOS CI job, so that job never passes on skipped tests. Any other
 * failure of `sandbox-exec` fails the test. `loop.cli.AgentProfileSeatbeltTest` keeps a copy, since `cli` has no
 * test source of this module.
 */
internal object RealSeatbelt {
    const val REQUIRED = "LOOP_SEATBELT_REQUIRED"
    private val SANDBOX_EXEC = Path.of("/usr/bin/sandbox-exec")

    private val skipReason: String? by lazy { skipReason() }

    /** Returns when a real `sandbox-exec` applies a profile; skips or fails the calling test otherwise. */
    fun require() {
        val reason = skipReason ?: return
        if (!System.getenv(REQUIRED).isNullOrEmpty()) fail("$REQUIRED is set, so this real Seatbelt test cannot skip: $reason")
        abort<Unit>(reason)
    }

    private fun skipReason(): String? {
        val os = System.getProperty("os.name")
        if (!os.startsWith("Mac")) return "real Seatbelt tests run on macOS only, this is $os"
        if (!Files.isExecutable(SANDBOX_EXEC)) fail("$SANDBOX_EXEC is missing on macOS")
        val process =
            ProcessBuilder(
                SANDBOX_EXEC.toString(),
                "-p",
                "(version 1)(allow default)",
                "/usr/bin/true",
            ).redirectErrorStream(true).start()
        val said =
            process.inputStream
                .readAllBytes()
                .decodeToString()
                .trim()
        if (!process.waitFor(30, TimeUnit.SECONDS)) fail("sandbox-exec did not end within 30 seconds")
        return when {
            process.exitValue() == 0 -> null
            "sandbox_apply: Operation not permitted" in said -> "inside an outer sandbox, sandbox-exec cannot apply a profile: $said"
            else -> fail("sandbox-exec cannot apply a profile, exit ${process.exitValue()}: $said")
        }
    }
}
