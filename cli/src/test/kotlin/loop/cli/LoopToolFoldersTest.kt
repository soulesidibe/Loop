package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/** The folders an agent's profile opens so the agent can start Loop's own launcher, and those it never opens. */
class LoopToolFoldersTest {
    @TempDir
    lateinit var tempDir: Path

    private val root: Path by lazy { tempDir.toRealPath() }
    private val home: Path by lazy { root.resolve("home").createDirectories() }

    /** An install at [folder], its launcher returned. */
    private fun install(folder: Path): Path {
        folder.resolve("lib").createDirectories()
        folder.resolve("lib/cli.jar").writeText("")
        folder.resolve("bin").createDirectories()
        return executable(folder.resolve("bin/loop"))
    }

    private fun java(folder: Path): Path {
        folder.resolve("lib").createDirectories()
        folder.resolve("lib/modules").writeText("")
        folder.resolve("bin").createDirectories()
        executable(folder.resolve("bin/java"))
        return folder
    }

    private fun executable(file: Path): Path {
        file.writeText("#!/bin/sh\n")
        file.toFile().setExecutable(true)
        return file
    }

    private fun folders(
        launcher: Path?,
        java: Path,
        loopHome: Path = home.resolve(".loop"),
    ): List<Path> =
        loopToolFolders(
            Host(
                env = mapOf("HOME" to home.toString(), "LOOP_HOME" to loopHome.toString()),
                launcherProperty = launcher?.toString(),
                userHome = home.toString(),
                javaHome = java,
            ),
        )

    @Test
    fun `an install and a Java in the home folder are named by their real paths`() {
        val launcher = install(home.resolve("tools/loop-build"))
        val jdk = java(home.resolve("Library/Java/jdk-26/Contents/Home"))
        val link = home.resolve("current-java")
        Files.createSymbolicLink(link, jdk)
        val bin = home.resolve(".local/bin").createDirectories()
        Files.createSymbolicLink(bin.resolve("loop"), launcher)

        assertEquals(listOf(home.resolve("tools/loop-build"), jdk), folders(bin.resolve("loop"), link))
    }

    @Test
    fun `what sits outside the home folder and LOOP_HOME is readable already, and is not named`() {
        val launcher = install(root.resolve("opt/loop"))
        val jdk = java(root.resolve("opt/jdk"))

        assertEquals(emptyList(), folders(launcher, jdk))
    }

    @Test
    fun `an install in a LOOP_HOME outside the home folder is named`() {
        val loopHome = root.resolve("volume/loop-home").createDirectories()
        val launcher = install(loopHome.resolve("install"))

        assertEquals(listOf(loopHome.resolve("install")), folders(launcher, java(root.resolve("opt/jdk")), loopHome))
    }

    @Test
    fun `a folder other tools share, one with no Loop in it and one that holds the home are never named`() {
        val shared = install(home.resolve(".local"))
        executable(home.resolve(".local/bin/other-tool"))
        val script = executable(home.resolve("scripts/bin").createDirectories().resolve("loop"))
        val jdk = java(root.resolve("opt/jdk"))

        assertEquals(emptyList(), folders(shared, jdk), "a folder with other tools")
        assertEquals(emptyList(), folders(script, jdk), "a folder with no lib/cli.jar")
        assertEquals(emptyList(), folders(install(home), jdk), "the home folder itself")
        assertEquals(emptyList(), folders(install(root), jdk), "a folder that holds the home")
        assertEquals(emptyList(), folders(null, home.resolve("not-a-java").createDirectories()), "no launcher and no Java")
    }
}
