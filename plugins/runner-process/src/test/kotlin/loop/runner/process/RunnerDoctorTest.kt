package loop.runner.process

import loop.api.RunnerDoctorCheck.Status
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/** Loop-429: the CLI lookup and the probe of `loop doctor`'s runner checks, on small shell scripts. */
class RunnerDoctorTest {
    @TempDir
    lateinit var root: Path

    private val env: Map<String, String> = mapOf("PATH" to "/usr/bin:/bin")

    private fun script(
        name: String,
        body: String,
    ): Path =
        root.resolve(name).apply {
            writeText("#!/bin/sh\n$body\n")
            setPosixFilePermissions(permissions("rwx------"))
        }

    @Test
    fun `a relative command with a slash is not looked up in doctor's working folder but warned about`() {
        val (check, path) = RunnerDoctor.cli("bin/claude", env, "install it")

        assertNull(path)
        assertEquals(Status.WARN, check.status)
        assertEquals(RunnerDoctor.CLI, check.name)
        assertEquals(
            "bin/claude is a relative path, which the runner resolves in the workspace of each issue, so it cannot be " +
                "checked before a run",
            check.found,
        )
    }

    @Test
    fun `an absolute command is found as it is`() {
        val cli = script("claude", "exit 0")

        val (check, path) = RunnerDoctor.cli(cli.toString(), env, "install it")

        assertEquals(Status.OK, check.status)
        assertEquals(cli, path)
    }

    @Test
    fun `a probe that times out stops its whole process tree`() {
        val pidFile = root.resolve("grandchild.pid")
        val probe = script("hangs", "sleep 60 &\necho \$! > '$pidFile'\nwait")

        val result = RunnerDoctor.probe(listOf(probe.toString()), env, 2.seconds)

        assertNull(result, "a probe past its timeout counts as not run")
        assertTrue(pidFile.exists())
        val grandchild = pidFile.readText().trim().toLong()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (ProcessHandle.of(grandchild).map { it.isAlive }.orElse(false) && System.nanoTime() < deadline) Thread.sleep(50)
        assertFalse(ProcessHandle.of(grandchild).map { it.isAlive }.orElse(false), "the grandchild $grandchild still runs")
    }

    @Test
    fun `a probe that prints past the cap ends, with each output cut at the cap`() {
        val probe = script("loud", "head -c 300000 /dev/zero | tr '\\0' o\nhead -c 300000 /dev/zero | tr '\\0' e >&2\nexit 3")

        val result = assertNotNull(RunnerDoctor.probe(listOf(probe.toString()), env, 10.seconds))

        assertEquals(3, result.exitCode)
        assertEquals(RunnerDoctor.OUTPUT_LIMIT, result.stdout.length)
        assertEquals(RunnerDoctor.OUTPUT_LIMIT, result.stderr.length)
    }

    @Test
    fun `a probe that fills stderr before it closes stdout does not wait for the timeout, even with the common pool busy`() {
        val probe = script("stderr-first", "head -c 200000 /dev/zero | tr '\\0' e >&2\necho done")
        val pool = ForkJoinPool.commonPool()
        val release = CountDownLatch(1)
        val busy = (1..pool.parallelism).map { pool.submit { release.await() } }
        try {
            val started = System.nanoTime()
            val result = assertNotNull(RunnerDoctor.probe(listOf(probe.toString()), env, 10.seconds))
            val took = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)

            assertEquals(0, result.exitCode)
            assertEquals("done\n", result.stdout)
            assertTrue(took < 5, "the probe took $took seconds")
        } finally {
            release.countDown()
            busy.forEach { it.join() }
        }
    }
}
