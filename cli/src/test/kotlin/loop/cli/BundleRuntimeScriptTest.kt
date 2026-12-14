package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The module check of `scripts/release/bundle-runtime.sh` (r1-03, #237): the release archives bundle a jlink runtime
 * of a fixed module list, and the check fails when a jar needs a module outside it, so a new dependency breaks the
 * build here instead of a user's run. Runs on the JDK the tests run on, which has jdeps.
 */
class BundleRuntimeScriptTest {
    @TempDir
    lateinit var root: Path

    private val script: Path =
        Path(System.getProperty("loop.releaseScriptsDir") ?: fail("system property loop.releaseScriptsDir is not set"))
            .resolve("bundle-runtime.sh")

    private val jdk: String = System.getProperty("java.home")

    /** `bundle-runtime.sh check-modules` on [lib], returning its exit code and output. */
    private fun checkModules(lib: Path): Pair<Int, String> {
        val process =
            ProcessBuilder("sh", script.absolutePathString(), "check-modules", jdk, lib.absolutePathString())
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(120, TimeUnit.SECONDS)) { "bundle-runtime.sh did not exit" }
        return process.exitValue() to output
    }

    /** A jar in [lib] holding one class compiled from [source], a public class named [name] in the default package. */
    private fun jar(
        lib: Path,
        name: String,
        source: String,
    ) {
        val src = root.resolve("src/$name.java")
        src.parent.createDirectories()
        src.writeText(source)
        val classes = root.resolve("classes/$name").createDirectories()
        val compiler = ToolProvider.getSystemJavaCompiler() ?: fail("the tests' Java has no compiler")
        assertEquals(0, compiler.run(null, null, null, "--release", "21", "-d", classes.toString(), src.toString()))
        lib.createDirectories()
        JarOutputStream(Files.newOutputStream(lib.resolve("$name.jar"))).use { out ->
            out.putNextEntry(JarEntry("$name.class"))
            out.write(classes.resolve("$name.class").readBytes())
            out.closeEntry()
        }
    }

    @Test
    fun `the jars Loop ships need only modules the bundled runtime holds`() {
        val lib = Path(System.getProperty("loop.launcher")).parent.parent.resolve("lib")
        assertTrue(File(lib.toString()).isDirectory, "no installed lib folder at $lib")

        val (exit, output) = checkModules(lib)

        assertEquals(0, exit, output)
        assertTrue("jdeps modules all in the runtime: java.base" in output, output)
    }

    @Test
    fun `a jar that needs a module outside the list fails and names it`() {
        val lib = root.resolve("lib")
        jar(lib, "Plain", "public class Plain { public static String hi() { return \"hi\"; } }")
        jar(
            lib,
            "UsesCompiler",
            "public class UsesCompiler { public static Object c() { return javax.tools.ToolProvider.getSystemJavaCompiler(); } }",
        )

        val (exit, output) = checkModules(lib)

        assertEquals(1, exit, output)
        assertTrue("need modules the bundled runtime leaves out: java.compiler." in output, output)
    }

    @Test
    fun `jars that need only listed modules pass`() {
        val lib = root.resolve("lib")
        jar(lib, "UsesSql", "public class UsesSql { public static Object d() { return java.sql.Date.valueOf(\"2026-12-14\"); } }")

        val (exit, output) = checkModules(lib)

        assertEquals(0, exit, output)
        assertTrue("jdeps modules all in the runtime: java.base,java.sql" in output, output)
    }
}
