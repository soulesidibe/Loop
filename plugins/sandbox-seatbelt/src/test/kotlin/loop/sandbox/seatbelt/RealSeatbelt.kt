package loop.sandbox.seatbelt

import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.LifecycleMethodExecutionExceptionHandler
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler
import org.opentest4j.TestAbortedException
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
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

/**
 * Writes each failure of a real Seatbelt test, its message and its causes, to the test JVM's own file descriptor 2, then
 * rethrows it. Gradle's test logging shows only a failure's class and line, and keeps `System.err` for the report, while
 * what the worker writes to its descriptor 2 reaches the build's output, the CI log included. A skip is left alone.
 * `loop.cli.AgentProfileSeatbeltTest` keeps a copy, since `cli` has no test source of this module.
 */
internal class FailuresOnConsole :
    TestExecutionExceptionHandler,
    LifecycleMethodExecutionExceptionHandler {
    override fun handleTestExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    override fun handleBeforeAllMethodExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    override fun handleBeforeEachMethodExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    override fun handleAfterEachMethodExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    override fun handleAfterAllMethodExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    private fun echo(
        context: ExtensionContext,
        throwable: Throwable,
    ): Nothing {
        if (throwable !is TestAbortedException) console.println(describe(context, throwable))
        throw throwable
    }

    companion object {
        private val console = PrintStream(FileOutputStream(FileDescriptor.err), true)

        /** `<class> > <test> failed: <class of the failure>: <message>`, then each cause on a line of its own. */
        fun describe(
            context: ExtensionContext,
            throwable: Throwable,
        ): String {
            val where = context.testClass.map { it.simpleName }.orElse("") + " > " + context.displayName
            return generateSequence(throwable) { it.cause }.take(MAX_CAUSES).joinToString("\n    caused by ", "$where failed: ") {
                "${it::class.qualifiedName}: ${it.message}"
            }
        }

        private const val MAX_CAUSES = 5
    }
}
