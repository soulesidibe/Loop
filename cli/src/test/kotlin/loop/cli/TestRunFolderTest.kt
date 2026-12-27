package loop.cli

import loop.buildlogic.testtemp.TestRunFolder
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/** The temporary folder of a test run, deleted at its end or by the next run, compiled here from `build-logic`. */
class TestRunFolderTest {
    @TempDir
    lateinit var dir: Path

    private val base: Path by lazy { dir.toRealPath().resolve("base").createDirectories() }
    private val records: Path by lazy { dir.toRealPath().resolve("build/test-runs") }

    private fun open(): TestRunFolder = TestRunFolder.open(base, records)

    private fun recorded(): List<Path> = records.listDirectoryEntries("*.run")

    /** A folder and its record as a killed build leaves them, with no lock. */
    private fun left(
        name: String,
        folder: Path = base.resolve(name),
    ): Path {
        folder.createDirectories().resolve("file").writeText("left")
        records.createDirectories().resolve("$name.run").writeText("$folder\n${key(folder)}")
        return folder
    }

    private fun key(folder: Path): String = Files.readAttributes(folder, BasicFileAttributes::class.java).fileKey().toString()

    @Test
    fun `a run gets a short folder of its own, private to the user, and its end deletes the folder and the record`() {
        val run = open()

        assertTrue(Regex("lt-[a-z0-9]{4}").matches(run.path.name), run.path.name)
        assertEquals(base, run.path.parent)
        assertEquals(permissions("rwx------"), Files.getPosixFilePermissions(run.path))
        assertEquals("${run.path}\n${key(run.path)}", recorded().single().readText())
        run.path
            .resolve("junit-1/deep/er")
            .createDirectories()
            .resolve("file")
            .writeText("x")

        run.close()

        assertEquals(emptyList(), base.listDirectoryEntries())
        assertEquals(emptyList(), recorded())
    }

    @Test
    fun `the base is the shared folder, and the TMPDIR of the build where a sandbox closes the shared one`() {
        val shared = dir.resolve("shared").createDirectory()
        val closed = dir.resolve("no-such-folder")

        assertEquals(shared, TestRunFolder.base(base.toString(), shared))
        assertEquals(emptyList(), shared.listDirectoryEntries())
        assertEquals(base, TestRunFolder.base(base.toString(), closed))
        val ofTheJvm = Path.of(System.getProperty("java.io.tmpdir"))
        listOf(null, " ", closed.toString()).forEach { assertEquals(ofTheJvm, TestRunFolder.base(it, closed), "TMPDIR=$it") }
    }

    @Test
    fun `a link is deleted, never what it leads to, and a folder with no permission is opened first`() {
        val outside = dir.resolve("outside").createDirectory()
        val kept = outside.resolve("kept").also { it.writeText("kept") }
        val run = open()
        Files.createSymbolicLink(run.path.resolve("folder-link"), outside)
        Files.createSymbolicLink(run.path.resolve("file-link"), kept)
        Files.createSymbolicLink(run.path.resolve("dead-link"), dir.resolve("nowhere"))
        val closed = run.path.resolve("closed").createDirectory()
        closed.resolve("file").writeText("x")
        closed.setPosixFilePermissions(permissions("---------"))

        run.close()

        assertFalse(run.path.exists(NOFOLLOW_LINKS))
        assertEquals("kept", kept.readText())
    }

    @Test
    fun `the next run deletes the folder a killed run left, and its record`() {
        val old = left("lt-ab12")

        open().use { run ->
            assertFalse(old.exists())
            assertEquals(listOf(run.path), base.listDirectoryEntries())
            assertEquals(1, recorded().size)
        }
    }

    @Test
    fun `a record does not delete a later folder that has the same name`() {
        val other = left("lt-ab12")
        records.resolve("lt-ab12.run").writeText("$other\nthe key of the folder that is gone")

        open().close()

        assertTrue(other.resolve("file").exists(), "the folder of another checkout was deleted")
        assertEquals(emptyList(), recorded())
    }

    @Test
    fun `a run in progress in this process keeps its folder`() {
        open().use { first ->
            open().use { second ->
                assertTrue(first.path.exists())
                assertTrue(second.path.exists())
            }
            assertTrue(first.path.exists())
        }
    }

    @Test
    fun `a run in progress in another process keeps its folder until that process is killed`() {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classPath = System.getProperty("java.class.path")
        val process =
            ProcessBuilder(java, "-cp", classPath, TestRunFolderHolder::class.java.name, base.toString(), records.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        try {
            val folder = Path.of(process.inputStream.bufferedReader().readLine())
            open().close()
            assertTrue(folder.exists(), "the folder of a live run was deleted")

            process.destroyForcibly()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertTrue(folder.exists(), "a killed run deletes nothing itself")
            open().close()
            assertFalse(folder.exists(), "the folder of the killed run stays")
        } finally {
            process.destroyForcibly()
        }
        assertEquals(emptyList(), recorded())
    }

    @Test
    fun `a record never deletes a folder outside the base or with another name`() {
        val outside = left("lt-ab12", dir.resolve("other/lt-ab12"))
        val named = left("lt-cd34", base.resolve("important"))
        val inner = left("lt-ef56", base.resolve("important/lt-ef56"))
        val itself = left("lt-gh78", base)
        records.resolve("lt-ij90.run").writeText("$base/lt-ij90/../important")

        open().close()

        listOf(outside, named, inner, itself).forEach { assertTrue(it.resolve("file").exists(), "$it was deleted") }
    }

    @Test
    fun `a record of a folder that is gone goes, and so does an empty one`() {
        records.createDirectories()
        records.resolve("lt-ab12.run").writeText(base.resolve("lt-ab12").toString())
        records.resolve("lt-cd34.run").writeText(dir.resolve("gone/lt-cd34").toString())
        records.resolve("lt-ef56.run").writeText("")

        open().close()

        assertEquals(emptyList(), recorded())
    }
}

/** Opens a run's folder in a process of its own, prints it and waits to be killed. */
internal object TestRunFolderHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        println(TestRunFolder.open(Path.of(args[0]), Path.of(args[1])).path)
        Thread.sleep(TimeUnit.MINUTES.toMillis(2))
    }
}
