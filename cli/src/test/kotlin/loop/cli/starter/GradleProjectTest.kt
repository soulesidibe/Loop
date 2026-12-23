package loop.cli.starter

import loop.cli.InitCommandFixture
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What `loop init` writes for a project of [GradleProject]. */
internal class GradleProjectTest : InitCommandFixture() {
    @Test
    fun `a Gradle project checks with gradlew build`() {
        project.resolve("build.gradle.kts").writeText("")
        gitRepository()

        val result = init("--yes")

        val text = written()
        assertContains(text, """- { type: command, run: "./gradlew build" }""")
        // A check command found needs no setting first.
        assertFalse(SET_CHECK in result.stdout, result.output)
        // The sandboxed builds get a Gradle home of their own and reach the Gradle hosts.
        assertContains(text, "GRADLE_USER_HOME: ~/.gradle-loop")
        assertContains(text, "repo.maven.apache.org:443")
        assertLoads(MAC)
    }

    @Test
    fun `Loop-544 typing the detected Gradle check gives the same workflow as Return`() {
        val returned = answered("build.gradle.kts", "\n\n")
        val typed = answered("build.gradle.kts", "\n./gradlew build\n")

        assertEquals(returned, typed)
        assertContains(typed, "GRADLE_USER_HOME: ~/.gradle-loop")
    }

    @Test
    fun `Loop-544 a typed gradlew variant keeps the Gradle sandbox setup`() {
        val returned = answered("build.gradle.kts", "\n\n")
        val typed = answered("build.gradle.kts", "\n./gradlew check\n")

        assertContains(typed, """- { type: command, run: "./gradlew check" }""")
        assertEquals(returned.replace("./gradlew build", "./gradlew check"), typed)
        assertLoads(MAC)
    }

    @Test
    fun `a change to what steers the build or the tests of a Gradle project holds an auto merge`() {
        val check = starterCheck("build.gradle.kts" to "")
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "buildSrc/src/main/kotlin/Conventions.kt",
                        "app/lint.xml",
                        "app/proguard-rules.pro",
                        "config/checkstyle/checkstyle.xml",
                        "core/config/pmd/rules.xml",
                        "config/codenarc/codenarc.xml",
                        "config/detekt/detekt.yml",
                        ".editorconfig",
                        "app/src/test/resources/junit-platform.properties",
                        "core/src/test/resources/kotest.properties",
                        "app/src/test/resources/testng.xml",
                    ),
            free =
                listOf(
                    "app/src/main/kotlin/widgets/Widget.kt",
                    "app/src/main/AndroidManifest.xml",
                    "app/src/main/res/layout/main.xml",
                    "core/src/test/kotlin/widgets/WidgetTest.kt",
                    "app/src/main/resources/application.properties",
                    "app/src/main/kotlin/widgets/config/Settings.kt",
                    "README.md",
                ),
        )
    }
}
