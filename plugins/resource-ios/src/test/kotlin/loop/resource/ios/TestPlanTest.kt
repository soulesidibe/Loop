package loop.resource.ios

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        assertContains(run(spec, Xctestrun("App", marker("no plan"))).output, "ran no plan")
    }

    @Test
    fun `several plans with no default one, or two, run no test and name the plans`() {
        for (isDefault in listOf(false, true)) {
            val outcome = run(spec, plan("CI", isDefault), plan("Arabic", isDefault))

            assertNull(outcome.exitCode, outcome.toString())
            assertEquals(
                "cannot choose the .xctestrun to run: the build has 2 .xctestrun files and the test plans Arabic, CI, with no single default one: set test_plan",
                outcome.startError,
            )
        }
    }

    @Test
    fun `a build without the plan of test_plan runs no test`() {
        assertEquals(
            "cannot choose the .xctestrun to run: the build has the test plans App, not one named CI: correct test_plan",
            run(spec.copy(testPlan = "CI"), plan("App", isDefault = true)).startError,
        )
        assertEquals(
            "cannot choose the .xctestrun to run: the build has no test plan, not one named CI: correct test_plan",
            run(spec.copy(testPlan = "CI"), Xctestrun("App", marker("no plan"))).startError,
        )
    }

    @Test
    fun `a file with no plan beside the default one does not count, and one that cannot be read runs no test`() {
        assertContains(run(spec, Xctestrun("App", marker("no plan")), plan("CI", isDefault = true)).output, "ran CI")

        val broken = run(spec, plan("App", isDefault = true), Xctestrun("CI", "<key>"))
        assertNull(broken.exitCode, broken.toString())
        assertContains(broken.startError.orEmpty(), "cannot choose the .xctestrun to run: ")
    }

    @Test
    fun `too many files run no test, and a plan name is kept to one short line`() {
        val many = run(spec, *Array(51) { plan("P$it") })
        assertEquals("cannot choose the .xctestrun to run: the build has 51 .xctestrun files, more than 50", many.startError)

        val long = run(spec, plan("x\n${"y".repeat(500)}", file = "a"), plan("CI")).startError.orEmpty()
        assertContains(long, "the test plans CI, x${"y".repeat(99)}, with")
    }

    @Test
    fun `two files of the plan of test_plan run no test`() {
        assertEquals(
            "cannot choose the .xctestrun to run: the build has 2 .xctestrun files of the test plan CI",
            run(spec.copy(testPlan = "CI"), plan("CI", file = "a"), plan("CI", file = "b")).startError,
        )
    }

    @Test
    fun `a reason names at most ten plans`() {
        val reason = run(spec, *Array(12) { plan("P${10 + it}") }).startError.orEmpty()

        assertContains(reason, "P19, ..., with no single default one")
        assertFalse("P20" in reason, reason)
    }

    @Test
    fun `a file that is large, or that plutil makes large, runs no test`() {
        val large = run(spec, plan("App", isDefault = true), Xctestrun("CI", marker("y".repeat(5_000_000)))).startError.orEmpty()
        assertContains(large, "App_CI.xctestrun is larger than")

        // In JSON, plutil writes each slash as two characters.
        val grows = run(spec, plan("App", isDefault = true), Xctestrun("CI", marker("/".repeat(3_000_000)))).startError.orEmpty()
        assertContains(grows, "plutil wrote more than")
    }

    @Test
    fun `a cancelled read leaves no plutil`() {
        // Nothing ever writes this pipe, so plutil waits for it.
        val pipe = root.resolve("pipe.xctestrun")
        assertEquals(0, ProcessBuilder("/usr/bin/mkfifo", "$pipe").start().waitFor())

        fun plutils() =
            ProcessHandle
                .current()
                .children()
                .toList()
                .filter { "plutil" in it.info().command().orElse("") }
        val reader = Thread { runCatching { XctestrunSanitizer.testPlanOf(pipe) } }.apply { start() }
        val started = System.nanoTime()
        while (plutils().isEmpty() && System.nanoTime() - started < 5_000_000_000L) Thread.sleep(10)
        val plutil = plutils().single()

        reader.interrupt()

        reader.join(5_000L)
        assertFalse(reader.isAlive)
        plutil.onExit().get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `a plan that the scheme does not have is a wrong setting, not a failed build`() {
        val refused =
            "xcodebuild: error: Failed to build project App with scheme App.: " +
                "Scheme “App” does not have an associated test plan named “CI”."

        fun outcome(
            exitCode: Int,
            testPlan: String?,
        ) = runBlocking {
            ConfinedIosTestRunner(hostHome = root, hostEnv = emptyMap())
                .run(spec.copy(testPlan = testPlan), root, emptyMap()) { _, _, _, _ -> IosBuildOutcome(exitCode, refused) }
        }

        val wrong = outcome(64, "CI")
        assertNull(wrong.exitCode)
        assertEquals("the scheme App has no test plan named CI: correct test_plan", wrong.startError)
        // A build that ran can print this line too, and its failure stays one.
        assertEquals(65, outcome(65, "CI").exitCode)
        assertEquals(64, outcome(64, null).exitCode)
    }

    /** The outcome of [spec] after a build that left [files], the last one the newest. */
    private fun run(
        spec: IosTestSpec,
        vararg files: Xctestrun,
    ): IosTestOutcome =
        runBlocking {
            val home = Files.createTempDirectory(root, "run")
            val xcrun = FakeXcrun(home)
            home.resolve("bin/xcodebuild").also {
                it.writeText(FAKE_XCODEBUILD)
                it.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
            }
            val workspace = home.resolve("workspace").createDirectories()
            ConfinedIosTestRunner(
                hostHome = home,
                hostEnv = xcrun.environment(),
                stageRoot = home.resolve("stage"),
                sandboxExec = testSandboxExec(home),
            ).run(spec, workspace, emptyMap()) { _, _, _, _ ->
                val products = workspace.resolve(".build/DerivedData/Build/Products")
                val bundle = products.resolve("Debug-iphonesimulator/AppTests.xctest").createDirectories()
                bundle.resolve("AppTests").writeText("tests")
                bundle.resolve("Info.plist").writeText(plist("<key>CFBundleExecutable</key><string>AppTests</string>"))
                files.forEachIndexed { index, file ->
                    val path = products.resolve("App_${file.name}.xctestrun").also { it.writeText(plist(file.entries)) }
                    Files.setLastModifiedTime(path, FileTime.fromMillis(1_000_000L + index * 1_000L))
                }
                IosBuildOutcome(0, "")
            }
        }

    private fun plan(
        name: String,
        isDefault: Boolean = false,
        file: String = name,
    ) = Xctestrun(
        file,
        "${marker(name)}<key>TestPlan</key><dict><key>IsDefault</key><$isDefault/><key>Name</key><string>$name</string></dict>",
    )

    private fun marker(text: String) = "<key>Marker</key><string>$text</string>"

    private fun plist(entries: String) = """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>$entries</dict></plist>"""

    /** An `.xctestrun` of a build, by the [entries] of its plist. */
    private data class Xctestrun(
        val name: String,
        val entries: String,
    )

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
