package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The generated start script's choice of Java (bl-159): `$APP_HOME/runtime/bin/java` first, then LOOP_JAVA_HOME, which
 * `loop run` gives its agents, then JAVA_HOME, then java on the PATH, and JAVA_HOME never exported, since agents inherit Loop's environment. Runs a copy of the
 * installed `bin/loop` against fake java executables that print which one ran and the JAVA_HOME they saw. Also the
 * check of the Java version (r1-02, #233), read from the `release` file beside the fake java's `bin/`.
 */
class StartScriptTest {
    @TempDir
    lateinit var root: Path

    private val appHome: Path by lazy {
        root.resolve("app").also { home ->
            val script = home.resolve("bin/loop")
            script.parent.createDirectories()
            Files.copy(Path(System.getProperty("loop.launcher")), script)
            executable(script)
        }
    }

    private fun executable(file: Path) {
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    /** A fake `java` at [file] that prints [label] and the JAVA_HOME it inherited. */
    private fun fakeJava(
        file: Path,
        label: String,
    ): Path {
        file.parent.createDirectories()
        file.writeText("#!/bin/sh\necho \"java=$label JAVA_HOME=\${JAVA_HOME-unset}\"\n")
        executable(file)
        return file
    }

    /** A `release` file in the Java home of [java] (its `bin/` folder's parent), declaring [version]. */
    private fun release(
        java: Path,
        version: String,
    ) {
        java.parent.parent
            .resolve("release")
            .writeText("IMPLEMENTOR=\"Test\"\nJAVA_VERSION=\"$version\"\nOS_NAME=\"Test\"\n")
    }

    /** `bin/loop --version` that must exit 0, returning its trimmed output. */
    private fun launch(
        javaHome: Path? = null,
        pathFirst: Path? = null,
        loopJavaHome: Path? = null,
    ): String {
        val (exit, output) = run(javaHome, pathFirst, loopJavaHome = loopJavaHome)
        assertEquals(0, exit, output)
        return output.trim()
    }

    /**
     * `bin/loop --version` with only PATH ([pathFirst], then the system folders unless [systemPath] is false) and, when
     * given, JAVA_HOME and LOOP_JAVA_HOME.
     */
    private fun run(
        javaHome: Path? = null,
        pathFirst: Path? = null,
        systemPath: Boolean = true,
        loopJavaHome: Path? = null,
    ): Pair<Int, String> {
        val system = if (systemPath) listOf("/usr/bin", "/bin") else emptyList()
        val process =
            ProcessBuilder(appHome.resolve("bin/loop").absolutePathString(), "--version")
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment()["PATH"] = (listOfNotNull(pathFirst?.absolutePathString()) + system).joinToString(":")
                    if (javaHome != null) environment()["JAVA_HOME"] = javaHome.absolutePathString()
                    if (loopJavaHome != null) environment()["LOOP_JAVA_HOME"] = loopJavaHome.absolutePathString()
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS)) { "bin/loop did not exit" }
        return process.exitValue() to output
    }

    @Test
    fun `the runtime folder's java comes first, with JAVA_HOME unset`() {
        fakeJava(appHome.resolve("runtime/bin/java"), "runtime")

        assertEquals("java=runtime JAVA_HOME=unset", launch())
    }

    @Test
    fun `without a runtime folder JAVA_HOME's java runs`() {
        val jdk = root.resolve("jdk")
        fakeJava(jdk.resolve("bin/java"), "java_home")

        assertEquals("java=java_home JAVA_HOME=$jdk", launch(javaHome = jdk))
    }

    @Test
    fun `LOOP_JAVA_HOME wins over JAVA_HOME, which reaches the child unchanged, and the runtime folder wins over it`() {
        val jdk = root.resolve("jdk")
        release(fakeJava(jdk.resolve("bin/java"), "java_home"), "17.0.2")
        val loops = root.resolve("loops-jdk")
        fakeJava(loops.resolve("bin/java"), "loop_java_home")

        assertEquals("java=loop_java_home JAVA_HOME=$jdk", launch(javaHome = jdk, loopJavaHome = loops))

        fakeJava(appHome.resolve("runtime/bin/java"), "runtime")
        assertEquals("java=runtime JAVA_HOME=$jdk", launch(javaHome = jdk, loopJavaHome = loops))
    }

    @Test
    fun `a LOOP_JAVA_HOME with no java is left for JAVA_HOME, and an old one stops naming it`() {
        val jdk = root.resolve("jdk")
        fakeJava(jdk.resolve("bin/java"), "java_home")
        val loops = root.resolve("loops-jdk")

        assertEquals("java=java_home JAVA_HOME=$jdk", launch(javaHome = jdk, loopJavaHome = loops))

        release(fakeJava(loops.resolve("bin/java"), "loop_java_home"), "17.0.2")
        val (exit, output) = run(javaHome = jdk, loopJavaHome = loops)
        assertEquals(1, exit, output)
        assertEquals("Loop needs Java 21 or later, found 17.0.2 at $loops/bin/java (from LOOP_JAVA_HOME)", output.trim())
    }

    @Test
    fun `without a runtime folder or JAVA_HOME the java on the PATH runs`() {
        val bin = root.resolve("path-bin")
        fakeJava(bin.resolve("java"), "path")

        assertEquals("java=path JAVA_HOME=unset", launch(pathFirst = bin))
    }

    @Test
    fun `the runtime folder wins over JAVA_HOME, which reaches the child unchanged`() {
        fakeJava(appHome.resolve("runtime/bin/java"), "runtime")
        val jdk = root.resolve("jdk")
        fakeJava(jdk.resolve("bin/java"), "java_home")

        assertEquals("java=runtime JAVA_HOME=$jdk", launch(javaHome = jdk))
    }

    @Test
    fun `a Java 25 runtime folder starts while JAVA_HOME is a Java 20 home, which reaches the child unchanged`() {
        release(fakeJava(appHome.resolve("runtime/bin/java"), "runtime"), "25.0.1")
        val jdk = root.resolve("jdk")
        release(fakeJava(jdk.resolve("bin/java"), "java_home"), "20.0.2")

        assertEquals("java=runtime JAVA_HOME=$jdk", launch(javaHome = jdk))
    }

    @Test
    fun `a JAVA_HOME older than Java 21 stops with the version, its path and where it came from`() {
        val jdk = root.resolve("jdk")
        release(fakeJava(jdk.resolve("bin/java"), "java_home"), "17.0.2")

        val (exit, output) = run(javaHome = jdk)

        assertEquals(1, exit, output)
        assertEquals("Loop needs Java 21 or later, found 17.0.2 at $jdk/bin/java (from JAVA_HOME)", output.trim())
    }

    @Test
    fun `a Java 8 runtime folder, numbered 1 dot 8, stops`() {
        val java = fakeJava(appHome.resolve("runtime/bin/java"), "runtime")
        release(java, "1.8.0_402")

        val (exit, output) = run()

        assertEquals(1, exit, output)
        assertEquals("Loop needs Java 21 or later, found 1.8.0_402 at ${java.toRealPath()} (from runtime)", output.trim())
    }

    @Test
    fun `a java on the PATH is followed through its symlink to the release file of its home`() {
        val jdk = root.resolve("jdk")
        val java = fakeJava(jdk.resolve("bin/java"), "path")
        release(java, "11.0.25")
        val bin = root.resolve("path-bin")
        bin.createDirectories()
        Files.createSymbolicLink(bin.resolve("java"), java)

        val (exit, output) = run(pathFirst = bin)

        assertEquals(1, exit, output)
        assertEquals("Loop needs Java 21 or later, found 11.0.25 at ${bin.resolve("java")} (from PATH)", output.trim())
    }

    @Test
    fun `with no readlink on the PATH a symlinked java is still followed, with no command not found`() {
        val jdk = root.resolve("jdk")
        val java = fakeJava(jdk.resolve("bin/java"), "path")
        release(java, "11.0.25")
        // The PATH holds the tools the start script needs and the java link, never readlink.
        val bin = root.resolve("path-bin")
        bin.createDirectories()
        listOf("ls", "sed", "tr", "uname", "xargs").forEach { tool ->
            Files.createSymbolicLink(bin.resolve(tool), Path("/usr/bin/$tool").takeIf { Files.exists(it) } ?: Path("/bin/$tool"))
        }
        Files.createSymbolicLink(bin.resolve("java"), java)

        val (exit, output) = run(pathFirst = bin, systemPath = false)

        assertEquals(1, exit, output)
        assertEquals("Loop needs Java 21 or later, found 11.0.25 at ${bin.resolve("java")} (from PATH)", output.trim())
    }

    @Test
    fun `Java 21 and later start, early access builds included`() {
        val jdk = root.resolve("jdk")
        val java = fakeJava(jdk.resolve("bin/java"), "java_home")

        release(java, "21.0.10")
        assertEquals("java=java_home JAVA_HOME=$jdk", launch(javaHome = jdk))
        release(java, "25-ea")
        assertEquals("java=java_home JAVA_HOME=$jdk", launch(javaHome = jdk))
    }
}
