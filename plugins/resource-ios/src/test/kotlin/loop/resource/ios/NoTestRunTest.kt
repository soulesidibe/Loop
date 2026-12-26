package loop.resource.ios

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** A whole [ConfinedIosTestRunner] run over a fake `xcrun` and a fake `xcodebuild` that exits 0 after no test. */
@EnabledOnOs(OS.MAC)
class NoTestRunTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a run whose filters match no test gives a start error though xcodebuild exits 0`() =
        runBlocking {
            val xcrun = FakeXcrun(root)
            root.resolve("bin/xcodebuild").also {
                it.writeText("#!/bin/sh\necho 'Executed 0 tests, with 0 failures (0 unexpected) in 0.000 (0.001) seconds'\n")
                it.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
            }
            val workspace = root.resolve("workspace").createDirectories()
            val spec =
                IosTestSpec(
                    project = "App.xcodeproj",
                    scheme = "App",
                    sandboxed = false,
                    deviceType = "iPhone 17",
                    timeoutMs = 60_000L,
                )
            val runner =
                ConfinedIosTestRunner(
                    hostHome = root,
                    hostEnv = xcrun.environment(),
                    stageRoot = root.resolve("stage"),
                    sandboxExec = testSandboxExec(root),
                )

            val outcome =
                runner.run(spec, workspace, emptyMap()) { _, _, _, _ ->
                    val products = workspace.resolve(".build/DerivedData/Build/Products")
                    val bundle = products.resolve("Debug-iphonesimulator/AppTests.xctest").createDirectories()
                    bundle.resolve("AppTests").writeText("tests")
                    bundle.resolve("Info.plist").writeText(plist("<key>CFBundleExecutable</key><string>AppTests</string>"))
                    products.resolve("App.xctestrun").writeText(plist(""))
                    IosBuildOutcome(0, "")
                }

            assertEquals(0, outcome.exitCode, outcome.toString())
            assertEquals("no test ran: the scheme or only_testing matches none", outcome.startError, outcome.toString())
            assertEquals(emptyList(), xcrun.simulators())
        }

    @Test
    fun `a copy that fails halfway leaves no staging folder, also with a read only folder in it`() =
        runBlocking {
            val xcrun = FakeXcrun(root)
            val workspace = root.resolve("workspace").createDirectories()
            val stages = root.resolve("stage")
            val runner =
                ConfinedIosTestRunner(
                    hostHome = root,
                    hostEnv = xcrun.environment(),
                    stageRoot = stages,
                    sandboxExec = testSandboxExec(root),
                )
            val spec = IosTestSpec("App.xcodeproj", scheme = "App", sandboxed = false, deviceType = "iPhone 17", timeoutMs = 60_000L)
            val products = workspace.resolve(".build/DerivedData/Build/Products")
            val closed = products.resolve("Debug-iphonesimulator/App.app/closed")

            val outcome =
                try {
                    runner.run(spec, workspace, emptyMap()) { _, _, _, _ ->
                        closed.createDirectories().resolve("file").writeText("x")
                        closed.setPosixFilePermissions(PosixFilePermissions.fromString("r-xr-xr-x"))
                        val unreadable = closed.resolveSibling("unreadable").also { it.writeText("x") }
                        unreadable.setPosixFilePermissions(emptySet())
                        products.resolve("App.xctestrun").writeText(plist(""))
                        IosBuildOutcome(0, "")
                    }
                } finally {
                    closed.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
                }

            assertContains(outcome.startError.orEmpty(), "cannot copy the products of the build")
            assertEquals(emptyList(), stages.listDirectoryEntries())
        }

    private fun plist(entries: String) = """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>$entries</dict></plist>"""
}
