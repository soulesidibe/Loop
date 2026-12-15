package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The folder JNA unpacks its native library into (Loop-416). On Java 21 Mordant's FFM backend declines the runtime and
 * loads JNA, which by default unpacks into `~/Library/Caches/JNA/temp`, closed by every Seatbelt profile, then falls
 * back to `java.io.tmpdir`, which it lists, and warns on stderr when that is not writable either. Loop points it at a
 * folder of `TMPDIR`, the attempt's own temporary folder in every profile.
 */
class JnaTempTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `the jna folder of TMPDIR`() {
        assertEquals(Path("/t/x/jna").toString(), jnaTempDir(mapOf("TMPDIR" to "/t/x"), jnaTmpdir = null))
    }

    @Test
    fun `a jna tmpdir already set is kept`() {
        assertNull(jnaTempDir(mapOf("TMPDIR" to "/t/x"), jnaTmpdir = "/given"))
    }

    @Test
    fun `no TMPDIR, or a blank one, leaves JNA its default`() {
        assertNull(jnaTempDir(emptyMap(), jnaTmpdir = null))
        assertNull(jnaTempDir(mapOf("TMPDIR" to " "), jnaTmpdir = null))
    }

    /**
     * The installed launcher on the tests' Java, the build's toolchain, Java 21, where JNA loads. With `java.io.tmpdir`
     * and the home folder's caches unwritable, as under the reviewer's profile, `loop --version` prints only the version
     * and unpacks JNA in `TMPDIR` alone.
     */
    @Test
    fun `loop --version unpacks JNA in TMPDIR, with no warning when java io tmpdir is unwritable`() {
        val readOnly = root.resolve("read-only").createDirectories()
        val home = root.resolve("home").createDirectories()
        listOf(readOnly, home).forEach { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("r-xr-xr-x")) }
        val temp = root.resolve("temp").createDirectories()
        try {
            val process =
                ProcessBuilder(System.getProperty("loop.launcher"), "--version")
                    .apply {
                        environment()["JAVA_HOME"] = System.getProperty("java.home")
                        environment()["TMPDIR"] = temp.toString()
                        environment()["JAVA_OPTS"] = "-Djava.io.tmpdir=$readOnly -Duser.home=$home"
                        environment().remove("LOOP_OPTS")
                    }.start()
            val stdout = process.inputStream.bufferedReader().readText()
            val stderr = process.errorStream.bufferedReader().readText()
            check(process.waitFor(60, TimeUnit.SECONDS)) { "bin/loop did not exit" }

            assertEquals(0, process.exitValue(), stderr)
            assertTrue(stdout.startsWith("loop "), stdout)
            assertEquals("", stderr)
            // Java 22 and later keep Mordant's FFM backend and never load JNA.
            if (Runtime.version().feature() < 22) assertTrue(temp.resolve("jna").exists(), "JNA's folder in TMPDIR")
            assertFalse(home.resolve("Library").exists())
        } finally {
            listOf(readOnly, home).forEach { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwxr-xr-x")) }
        }
    }
}
