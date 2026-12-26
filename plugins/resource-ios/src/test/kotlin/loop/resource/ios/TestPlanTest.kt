package loop.resource.ios

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Which `.xctestrun` a whole [ConfinedIosTestRunner] run gives `xcodebuild` when the build left several, one for each test
 * plan of the scheme. The fake `xcodebuild` prints the `Marker` of the file it gets.
 */
@EnabledOnOs(OS.MAC)
class TestPlanTest {
    @TempDir
    lateinit var root: Path

    private val spec =
        IosTestSpec(project = "App.xcodeproj", scheme = "App", sandboxed = false, deviceType = "iPhone 17", timeoutMs = 60_000L)

    @Test
    fun `the default test plan runs, not the plan written last`() {
        val outcome = run(spec, plan("App", isDefault = true), plan("Arabic"), plan("CI"))

        assertNull(outcome.startError, outcome.toString())
        assertContains(outcome.output, "ran App")
    }

    @Test
    fun `the plan of test_plan runs in place of the default one`() {
        val outcome = run(spec.copy(testPlan = "Arabic"), plan("Arabic"), plan("App", isDefault = true))

        assertNull(outcome.startError, outcome.toString())
        assertContains(outcome.output, "ran Arabic")
    }

    @Test
    fun `a single file runs whatever it says of a plan`() {
        assertContains(run(spec, plan("CI")).output, "ran CI")
        assertContains(run(spec, "App" to marker("no plan")).output, "ran no plan")
    }

    @Test
    fun `several plans with no default one, or two, run no test and name the plans`() {
        for (isDefault in listOf(false, true)) {
            val outcome = run(spec, plan("CI", isDefault), plan("Arabic", isDefault))

            assertNull(outcome.exitCode, outcome.toString())
            assertEquals(
                "the build has 2 .xctestrun files and the test plans Arabic, CI, with no single default one: set test_plan",
                outcome.startError,
            )
        }
    }

    @Test
    fun `a build without the plan of test_plan runs no test`() {
        assertEquals(
            "the build has the test plans App, not one named CI: correct test_plan",
            run(spec.copy(testPlan = "CI"), plan("App", isDefault = true)).startError,
        )
        assertEquals(
            "the build has no test plan, not one named CI: correct test_plan",
            run(spec.copy(testPlan = "CI"), "App" to marker("no plan")).startError,
        )
    }

    /** The outcome of [spec] after a build that left [files], each a name and its plist entries, the last one the newest. */
    private fun run(
        spec: IosTestSpec,
        vararg files: Pair<String, String>,
    ): IosTestOutcome =
        runBlocking {
            val home = Files.createTempDirectory(root, "run")
            val xcrun = FakeXcrun(home)
            home.resolve("bin/xcodebuild").also {
                it.writeText(FAKE_XCODEBUILD)
                it.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
            }
            val workspace = home.resolve("workspace").createDirectories()
            ConfinedIosTestRunner(hostHome = home, hostEnv = xcrun.environment(), stageRoot = home.resolve("stage"))
                .run(spec, workspace, emptyMap()) { _, _, _, _ ->
                    val products = workspace.resolve(".build/DerivedData/Build/Products")
                    val bundle = products.resolve("Debug-iphonesimulator/AppTests.xctest").createDirectories()
                    bundle.resolve("AppTests").writeText("tests")
                    bundle.resolve("Info.plist").writeText(plist("<key>CFBundleExecutable</key><string>AppTests</string>"))
                    files.forEachIndexed { index, (name, entries) ->
                        val file = products.resolve("App_$name.xctestrun").also { it.writeText(plist(entries)) }
                        Files.setLastModifiedTime(file, FileTime.fromMillis(1_000_000L + index * 1_000L))
                    }
                    IosBuildOutcome(0, "")
                }
        }

    private fun plan(
        name: String,
        isDefault: Boolean = false,
    ): Pair<String, String> =
        name to "${marker(name)}<key>TestPlan</key><dict><key>IsDefault</key><$isDefault/><key>Name</key><string>$name</string></dict>"

    private fun marker(text: String) = "<key>Marker</key><string>$text</string>"

    private fun plist(entries: String) = """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>$entries</dict></plist>"""

    private companion object {
        val FAKE_XCODEBUILD =
            """
            |#!/bin/sh
            |while [ "${'$'}1" != "-xctestrun" ]; do shift; done
            |echo "Test Case 'ran ${'$'}(/usr/bin/plutil -extract Marker raw -o - "${'$'}2")' passed (0.001 seconds)."
            |echo "Executed 1 test, with 0 failures (0 unexpected) in 0.001 (0.001) seconds"
            |
            """.trimMargin()
    }
}
