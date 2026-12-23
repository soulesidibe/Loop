package loop.cli.starter

import loop.cli.InitCommandFixture
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** What `loop init` writes for a project of [XcodeProject]. */
internal class XcodeProjectTest : InitCommandFixture() {
    @Test
    fun `an Xcode project gets the placeholder that fails`() {
        project
            .resolve("Widgets.xcodeproj")
            .createDirectories()
            .resolve("project.pbxproj")
            .writeText("")
        gitRepository()

        init("--yes")

        val text = written()
        assertContains(text, PLACEHOLDER)
        assertContains(text, "xcodebuild test")
        assertLoads(MAC)
        // The placeholder fails, naming what to do, so a first run never passes by accident.
        val run = ProcessBuilder("sh", "-c", "echo 'set the check command' >&2; exit 1").redirectErrorStream(true).start()
        assertEquals(
            "set the check command",
            run.inputStream
                .bufferedReader()
                .readText()
                .trim(),
        )
        assertEquals(1, run.waitFor())
    }

    @Test
    fun `an Xcode project has no protected paths of its own, since it gets no auto merge`() {
        val check = starterCheck("Widgets.xcodeproj/project.pbxproj" to "")

        assertContains(check.comment.joinToString(), "xcodebuild test")
        assertEquals(emptyList(), check.protectedPaths)
    }
}
