package loop.runner.process

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackupExclusionTest {
    private val base: Path = Files.createTempDirectory("backup-exclusion").toRealPath()

    @AfterTest
    fun tearDown() {
        SafeTree.deleteTree(base, "cleanup")
    }

    @Test
    fun `fast path writes xattr and confirms with tmutil isexcluded without calling addexclusion`() {
        val dir = base.resolve("home").createDirectories()
        val calls = mutableListOf<List<String>>()
        val runner =
            BackupExclusion.CommandRunner { argv, _ ->
                calls += argv
                when {
                    argv.first().endsWith("/xattr") -> BackupExclusion.CommandResult(0, "")
                    argv.getOrNull(1) == "isexcluded" -> BackupExclusion.CommandResult(0, "[Excluded]  $dir\n")
                    else -> error("unexpected command: $argv")
                }
            }

        BackupExclusion.exclude(dir, runner).getOrThrow()

        assertEquals(2, calls.size)
        assertTrue(calls[0].first().endsWith("/xattr"))
        assertEquals("isexcluded", calls[1][1])
    }

    @Test
    fun `falls back to tmutil addexclusion when xattr fails`() {
        val dir = base.resolve("home").createDirectories()
        val calls = mutableListOf<List<String>>()
        val runner =
            BackupExclusion.CommandRunner { argv, _ ->
                calls += argv
                when {
                    argv.first().endsWith("/xattr") -> BackupExclusion.CommandResult(1, "xattr failed")
                    argv.getOrNull(1) == "addexclusion" -> BackupExclusion.CommandResult(0, "")
                    else -> error("unexpected command: $argv")
                }
            }

        BackupExclusion.exclude(dir, runner).getOrThrow()

        assertEquals(2, calls.size)
        assertEquals("addexclusion", calls[1][1])
    }

    @Test
    fun `falls back to tmutil addexclusion when xattr throws IOException`() {
        val dir = base.resolve("home").createDirectories()
        val calls = mutableListOf<List<String>>()
        val runner =
            BackupExclusion.CommandRunner { argv, _ ->
                calls += argv
                when {
                    argv.first().endsWith("/xattr") -> throw IOException("xattr missing")
                    argv.getOrNull(1) == "addexclusion" -> BackupExclusion.CommandResult(0, "")
                    else -> error("unexpected command: $argv")
                }
            }

        BackupExclusion.exclude(dir, runner).getOrThrow()

        assertEquals(2, calls.size)
        assertEquals("addexclusion", calls[1][1])
    }

    @Test
    fun `falls back to tmutil addexclusion when isexcluded does not confirm exclusion`() {
        val dir = base.resolve("home").createDirectories()
        val calls = mutableListOf<List<String>>()
        val runner =
            BackupExclusion.CommandRunner { argv, _ ->
                calls += argv
                when {
                    argv.first().endsWith("/xattr") -> BackupExclusion.CommandResult(0, "")
                    argv.getOrNull(1) == "isexcluded" -> BackupExclusion.CommandResult(0, "[Included]  $dir\n")
                    argv.getOrNull(1) == "addexclusion" -> BackupExclusion.CommandResult(0, "")
                    else -> error("unexpected command: $argv")
                }
            }

        BackupExclusion.exclude(dir, runner).getOrThrow()

        assertEquals(3, calls.size)
        assertEquals("addexclusion", calls[2][1])
    }

    @Test
    fun `fails naming tmutil addexclusion when fallback fails`() {
        val dir = base.resolve("home").createDirectories()
        val runner =
            BackupExclusion.CommandRunner { argv, _ ->
                when {
                    argv.first().endsWith("/xattr") -> BackupExclusion.CommandResult(1, "nope")
                    else -> BackupExclusion.CommandResult(1, "permission denied")
                }
            }

        val failure = BackupExclusion.exclude(dir, runner).exceptionOrNull()

        assertContains(failure?.message.orEmpty(), "tmutil addexclusion failed")
        assertContains(failure?.message.orEmpty(), "permission denied")
    }

    @Test
    fun `refuses to exclude a symbolic link`() {
        val target = base.resolve("target").createDirectories()
        val link = Files.createSymbolicLink(base.resolve("link"), target)

        val failure = BackupExclusion.exclude(link, BackupExclusion.CommandRunner { _, _ -> error("should not run") }).exceptionOrNull()

        assertContains(failure?.message.orEmpty(), "is a link")
    }

    @Test
    fun `refuses to exclude a regular file`() {
        val file = base.resolve("plain.txt").also { it.writeText("x") }

        val failure = BackupExclusion.exclude(file, BackupExclusion.CommandRunner { _, _ -> error("should not run") }).exceptionOrNull()

        assertContains(failure?.message.orEmpty(), "is not a folder")
    }

    @Test
    fun `real macOS exclusion marks folder excluded quickly`() {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/tmutil")), "tmutil is macOS only")
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/xattr")), "xattr is macOS only")
        val dir = base.resolve("real-home").createDirectories()

        val started = System.nanoTime()
        BackupExclusion.exclude(dir).getOrThrow()
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        val check =
            ProcessBuilder("/usr/bin/tmutil", "isexcluded", dir.toString())
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .start()
        val output = check.inputStream.readAllBytes().decodeToString()
        assertTrue(check.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, check.exitValue(), output)
        assertContains(output, "[Excluded]")
        assertTrue(elapsedMillis < 5_000, "expected fast exclusion under 5s, took ${elapsedMillis}ms")
    }
}
