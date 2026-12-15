package loop.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.opentest4j.TestAbortedException
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The installed launcher started in a real terminal, on the Java the tests run on (the build's toolchain, Java 21,
 * the lowest the docs state). Mordant queries the terminal only when one is attached, and its FFM backend crashed
 * there on Java 21 before Mordant 3.1.0 (r1-02, #233). Python's `pty` module gives the launcher a pseudo terminal;
 * the test is skipped where no `python3` runs, missing or a stub that exits non zero, or where no pseudo terminal can be
 * opened, as in a sandbox, but fails instead when `CI` is set (Loop-426), so a skip in CI never hides a #233
 * regression.
 */
class TerminalJavaTest {
    /**
     * Skips the test with [message] unless [condition] holds, as `assumeTrue` does, but fails it instead when [ci] is
     * set, by default when the `CI` variable is: CI has `python3` and a pseudo terminal, so a skip there is a failure.
     */
    private fun assumeOutsideCi(
        condition: Boolean,
        message: String,
        ci: Boolean = !System.getenv("CI").isNullOrBlank(),
    ) {
        if (condition) return
        if (ci) throw AssertionError("CI is set, so this test cannot be skipped: $message")
        assumeTrue(false, message)
    }

    @Test
    fun `loop --version in a terminal prints the version on the tests' Java`() {
        val python = workingPython(listOf("/usr/bin/python3", "/usr/local/bin/python3", "/opt/homebrew/bin/python3"))
        assumeOutsideCi(python != null, "no python3 to open a pseudo terminal")
        val javaHome = System.getProperty("java.home")
        val process =
            ProcessBuilder(python, "-I", "-c", PTY_RUN, System.getProperty("loop.launcher"), "--version")
                .redirectErrorStream(true)
                .apply {
                    environment()["JAVA_HOME"] = javaHome
                    environment().remove("LOOP_OPTS")
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "bin/loop did not exit" }
        assumeOutsideCi(process.exitValue() != NO_PTY, "no pseudo terminal to open:\n$output")

        assertEquals(0, process.exitValue(), "on the Java at $javaHome:\n$output")
        assertTrue(output.trim().startsWith("loop "), "on the Java at $javaHome:\n$output")
    }

    @Test
    fun `a missing precondition skips outside CI and fails in CI`() {
        assumeOutsideCi(true, "never skips", ci = true)
        assertThrows<TestAbortedException> { assumeOutsideCi(false, "no pseudo terminal", ci = false) }
        val failure = assertThrows<AssertionError> { assumeOutsideCi(false, "no pseudo terminal", ci = true) }
        assertTrue(failure.message.orEmpty().contains("no pseudo terminal"), failure.message)
    }

    @Test
    fun `a python3 stub that exits non zero is passed over`(
        @TempDir root: Path,
    ) {
        // The /usr/bin/python3 of a Mac without the command line tools: executable, but it only exits non zero.
        val stub = root.resolve("python3").apply { writeText("#!/bin/sh\nexit 1\n") }
        Files.setPosixFilePermissions(stub, PosixFilePermissions.fromString("rwxr-xr-x"))

        assertNull(workingPython(listOf(stub.toString(), root.resolve("missing").toString())))
    }

    private companion object {
        /**
         * The first of [candidates] that runs: executable and exiting 0 on an empty program. A stub, such as the
         * /usr/bin/python3 of a Mac without the command line tools, is executable but exits non zero.
         */
        fun workingPython(candidates: List<String>): String? =
            candidates.firstOrNull { candidate ->
                File(candidate).canExecute() &&
                    runCatching {
                        val probe = ProcessBuilder(candidate, "-I", "-c", "").redirectErrorStream(true).start()
                        probe.inputStream.readAllBytes()
                        probe.waitFor(30, TimeUnit.SECONDS) && probe.exitValue() == 0
                    }.getOrDefault(false)
            }

        /** The exit code of [PTY_RUN] when it cannot open a pseudo terminal. */
        const val NO_PTY = 77

        /**
         * Runs argv[1:] on a new pseudo terminal, copies what it prints, and exits with its exit code, or with
         * [NO_PTY] when no pseudo terminal can be opened.
         */
        const val PTY_RUN = """
import os, pty, sys
try:
    pid, fd = pty.fork()
except OSError as e:
    print(e)
    sys.exit(77)
if pid == 0:
    os.execv(sys.argv[1], sys.argv[1:])
while True:
    try:
        data = os.read(fd, 4096)
    except OSError:
        break
    if not data:
        break
    sys.stdout.buffer.write(data)
sys.stdout.flush()
_, status = os.waitpid(pid, 0)
sys.exit(os.waitstatus_to_exitcode(status))
"""
    }
}
