package loop.cli.starter

import loop.cli.InitCommandFixture
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What `loop init` writes for a project of [MavenProject]. */
internal class MavenProjectTest : InitCommandFixture() {
    @Test
    fun `a Maven project checks with mvn verify, with a Maven folder of its own and Maven's host`() {
        pom()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertFalse(SET_CHECK in result.stdout, result.output)
        assertContains(written(), """- { type: command, run: "mvn -B verify" }""")
        assertContains(sandboxBlock(), "  env:\n    MAVEN_USER_HOME: ~/.m2-loop\n")
        assertContains(sandboxBlock(), "  writable:\n    - ~/.m2-loop\n")
        assertContains(sandboxBlock(), "  read_home:\n    - ~/Library/Java/JavaVirtualMachines\n")
        assertContains(sandboxBlock(), "      - repo.maven.apache.org:443")
        assertFalse("- ~/.m2\n" in sandboxBlock(), "the user's Maven folder can hold passwords")
        assertLoads(MAC)
    }

    @Test
    fun `a Maven project with the wrapper checks with it`() {
        pom()
        project.resolve("mvnw").writeText("#!/bin/sh\n")

        init("--yes")

        assertContains(written(), """- { type: command, run: "./mvnw -B verify" }""")
        assertLoads(MAC)
    }

    @Test
    fun `on Linux a Maven project gets the check and no sandbox setup`() {
        pom()

        init("--yes", osName = LINUX)

        assertContains(written(), """- { type: command, run: "mvn -B verify" }""")
        assertFalse("MAVEN_USER_HOME" in written())
    }

    @Test
    fun `a project with a Gradle build and a pom stays a Gradle project`() {
        pom()
        project.resolve("build.gradle").writeText("")

        init("--yes")

        assertContains(written(), """run: "./gradlew build" }""")
    }

    @Test
    fun `Maven and Java under the home folder are readable, each as a whole`() {
        pom()
        val maven = installed("maven/3.9.16", "mvn", "boot")
        val java = installed("java/21.0.5-tem", "java", "release")

        init("--yes", toolPaths = mapOf("mvn" to maven, "java" to java))

        listOf("maven/current/bin", "maven/3.9.16", "java/current/bin", "java/21.0.5-tem").forEach {
            assertContains(sandboxBlock(), "    - ~/.sdkman/candidates/$it\n")
        }
        assertFalse("- ~/.sdkman\n" in sandboxBlock(), sandboxBlock())
        assertLoads(MAC)
    }

    @Test
    fun `a folder that YAML would cut or refuse is quoted, the one of the agent CLI too, and written once`() {
        pom()
        val bin = home.resolve("dev #1/bin").createDirectories()
        val tools = listOf("mvn", "java", "claude").associateWith { bin.resolve(it).createFile() }

        init("--yes", toolPaths = tools)

        assertContains(sandboxBlock(), "  read_home:\n    - \"~/dev #1/bin\"\n    - ~/Library/Java/JavaVirtualMachines\n")
        assertFalse("- ~/dev" in sandboxBlock(), "YAML reads it as ~/dev, which opens much more")
        assertEquals(1, Regex("dev #1").findAll(sandboxBlock()).count(), sandboxBlock())
        assertLoads(MAC)
    }

    @Test
    fun `a typed Maven command keeps the Maven sandbox setup, and another one does not`() {
        val returned = answered("pom.xml", "\n\n")

        listOf("mvn -B test", "./mvnw test").forEach { typed ->
            assertEquals(returned.replace("mvn -B verify", typed), answered("pom.xml", "\n$typed\n"))
        }
        assertFalse("MAVEN_USER_HOME" in answered("pom.xml", "\nmake test\n"))
    }

    /** [name] as SDKMAN installs it: in a folder of its version, with a `current` link beside that folder. */
    private fun installed(
        version: String,
        name: String,
        mark: String,
    ): Path {
        val folder = home.resolve(".sdkman/candidates/$version").createDirectories()
        folder.resolve(mark).createFile()
        folder
            .resolve("bin")
            .createDirectories()
            .resolve(name)
            .createFile()
        val current = Files.createSymbolicLink(folder.resolveSibling("current"), folder)
        return current.resolve("bin/$name")
    }

    private fun pom() {
        project.resolve("pom.xml").writeText("<project/>\n")
        gitRepository()
    }

    @Test
    fun `a change to what steers the build or the tests of a Maven project holds an auto merge`() {
        val check = starterCheck("pom.xml" to "<project/>")
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "pom.xml",
                        "core/pom.xml",
                        "mvnw",
                        "mvnw.cmd",
                        ".mvn/wrapper/maven-wrapper.properties",
                        ".mvn/maven.config",
                        "core/src/test/resources/junit-platform.properties",
                        "src/test/resources/kotest.properties",
                        "src/test/resources/testng.xml",
                    ),
            free =
                listOf(
                    "src/main/java/widgets/Widget.java",
                    "core/src/test/java/widgets/WidgetTest.java",
                    "src/main/resources/application.yml",
                    "src/main/resources/logback.xml",
                ),
        )
    }
}
