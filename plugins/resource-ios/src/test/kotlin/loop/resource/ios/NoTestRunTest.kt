package loop.resource.ios

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** A whole [ConfinedIosTestRunner] run over a fake `xcrun` and a fake `xcodebuild` that exits 0. */
@EnabledOnOs(OS.MAC)
class NoTestRunTest {
    @TempDir
    lateinit var root: Path

    private val spec = IosTestSpec("App.xcodeproj", scheme = "App", sandboxed = false, deviceType = "iPhone 17", timeoutMs = 60_000L)

    @Test
    fun `a run whose filters match no test gives a start error though xcodebuild exits 0`() {
        assertEquals("no test ran: the scheme or only_testing matches none", startError("counts 0 0 0"))
        assertEquals("no test ran: the test plan CI or only_testing matches none", startError("counts 0 0 0", testPlan = "CI"))
    }

    @Test
    fun `what the app prints counts for no test`() {
        val prints = "echo 'Executed 1 test, with 0 failures (0 unexpected) in 0.1 (0.1) seconds'\necho \"Test case 'a' passed\""
        assertEquals("no test ran: the scheme or only_testing matches none", startError("$prints\ncounts 0 0 0"))
    }

    @Test
    fun `a run that skips every test proves nothing, one that skips some does`() {
        assertEquals("no test ran: each of the 2 selected tests was skipped", startError("counts 0 0 2"))
        assertEquals(null, startError("counts 1 0 2"))
        assertEquals("xcodebuild exited 0, but no test passed and 1 failed", startError("counts 0 1 2"))
    }

    @Test
    fun `a run with no result that Loop can read proves nothing`() {
        val missing = startError("echo 'Executed 1 test'").orEmpty()
        assertContains(missing, "cannot read which tests ran: ")
        assertContains(missing, "--path <staged>/result.xcresult")
        val other = "mkdir -p \"${'$'}result\"\necho '{\"title\":\"Test\"}' >\"${'$'}result/counts.json\""
        assertEquals("cannot read which tests ran: xcresulttool printed no test counts", startError(other))
    }

    /** The start error of a run of an `xcodebuild` that does [script] and exits 0. */
    private fun startError(
        script: String,
        testPlan: String? = null,
    ): String? =
        runBlocking {
            val home = Files.createTempDirectory(root, "run")
            val xcrun = FakeXcrun(home).also { it.xcodebuild(script) }
            val workspace = home.resolve("workspace").createDirectories()
            val outcome =
                runner(home, xcrun).run(spec.copy(testPlan = testPlan), workspace, emptyMap()) { _, _, _, _ ->
                    val products = workspace.resolve(".build/DerivedData/Build/Products")
                    val bundle = products.resolve("Debug-iphonesimulator/AppTests.xctest").createDirectories()
                    bundle.resolve("AppTests").writeText("tests")
                    bundle.resolve("Info.plist").writeText(plist("<key>CFBundleExecutable</key><string>AppTests</string>"))
                    val plan = testPlan?.let { "<key>TestPlan</key><dict><key>Name</key><string>$it</string></dict>" }.orEmpty()
                    products.resolve("App.xctestrun").writeText(plist(target("Debug-iphonesimulator/AppTests.xctest") + plan))
                    IosBuildOutcome(0, "")
                }
            assertEquals(0, outcome.exitCode, outcome.toString())
            assertEquals(emptyList(), xcrun.simulators())
            outcome.startError
        }

    @Test
    fun `a run stages the products that its xctestrun names, not those of another configuration`() =
        runBlocking {
            val xcrun = FakeXcrun(root).also { it.xcodebuild("ls \"$(dirname \"${'$'}xctestrun\")\"\ncounts 1 0 0") }
            val workspace = root.resolve("workspace").createDirectories()
            val products = workspace.resolve(".build/DerivedData/Build/Products")

            suspend fun outcome(vararg folders: String) =
                runner(root, xcrun).run(spec, workspace, emptyMap()) { _, _, _, _ ->
                    for (folder in listOf("Debug-iphonesimulator", "My Staging-iphonesimulator")) {
                        val app = products.resolve("$folder/App.app").createDirectories()
                        app.resolve("Info.plist").writeText(plist(""))
                    }
                    products.resolve("App.xctestrun").writeText(plist(folders.joinToString("") { target("$it/App.app") }))
                    IosBuildOutcome(0, "")
                }

            val staged = outcome("My Staging-iphonesimulator", "Debug-watchsimulator")
            assertEquals(null, staged.startError, staged.toString())
            assertEquals(listOf("My Staging-iphonesimulator"), staged.output.lines().filter { "simulator" in it })

            val choose = "cannot choose the .xctestrun to run"
            val none = "$choose: the chosen one names 0 folders of simulator products, not one"
            assertEquals(none, outcome("Debug-watchsimulator").startError)
            val gone = "$choose: the build has no products folder Release-iphonesimulator"
            assertEquals(gone, outcome("Release-iphonesimulator").startError)
        }

    @Test
    fun `each library, helper and bundle of the staged products gets a signature`() =
        runBlocking {
            val verify =
                "cd \"$(dirname \"${'$'}xctestrun\")/Debug-iphonesimulator\"\n" +
                    "codesign --verify --deep --strict Shown.app && echo valid"
            val signed = "for f in Shown.app/tool Shown.app/Frameworks/K.framework; do codesign -dv ${'$'}f 2>&1 | grep Signature; done"
            val xcrun = FakeXcrun(root).also { it.xcodebuild("$verify\n$signed\ncounts 1 0 0") }
            val workspace = root.resolve("workspace").createDirectories()

            val outcome =
                runner(root, xcrun).run(spec, workspace, emptyMap()) { _, _, _, _ ->
                    val products = workspace.resolve(".build/DerivedData/Build/Products")
                    // The executable has another name than its bundle, as PRODUCT_NAME can give it.
                    val app = products.resolve("Debug-iphonesimulator/Shown.app").createDirectories()
                    val framework = app.resolve("Frameworks/K.framework").createDirectories()
                    for ((bundle, name) in listOf(app to "Real", framework to "K")) {
                        val id = "<key>CFBundleIdentifier</key><string>loop.$name</string>"
                        bundle.resolve("Info.plist").writeText(plist("$id<key>CFBundleExecutable</key><string>$name</string>"))
                        Files.copy(Path.of("/usr/bin/true"), bundle.resolve(name))
                    }
                    Files.copy(Path.of("/usr/bin/true"), app.resolve("tool"))
                    products.resolve("App.xctestrun").writeText(plist(target("Debug-iphonesimulator/Shown.app")))
                    IosBuildOutcome(0, "")
                }

            assertEquals(null, outcome.startError, outcome.toString())
            assertEquals("valid\nSignature=adhoc\nSignature=adhoc", outcome.output)
        }

    @Test
    fun `a copy that fails halfway leaves no staging folder, also with a read only folder in it`() =
        runBlocking {
            val xcrun = FakeXcrun(root)
            val workspace = root.resolve("workspace").createDirectories()
            val products = workspace.resolve(".build/DerivedData/Build/Products")
            val closed = products.resolve("Debug-iphonesimulator/App.app/closed")

            val outcome =
                try {
                    runner(root, xcrun).run(spec, workspace, emptyMap()) { _, _, _, _ ->
                        closed.createDirectories().resolve("file").writeText("x")
                        closed.setPosixFilePermissions(PosixFilePermissions.fromString("r-xr-xr-x"))
                        val unreadable = closed.resolveSibling("unreadable").also { it.writeText("x") }
                        unreadable.setPosixFilePermissions(emptySet())
                        products.resolve("App.xctestrun").writeText(plist(target("Debug-iphonesimulator/App.app")))
                        IosBuildOutcome(0, "")
                    }
                } finally {
                    closed.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
                }

            assertContains(outcome.startError.orEmpty(), "cannot copy the products of the build")
            assertEquals(emptyList(), root.resolve("stage").listDirectoryEntries())
        }

    private fun runner(
        home: Path,
        xcrun: FakeXcrun,
    ) = ConfinedIosTestRunner(
        hostHome = home,
        hostEnv = xcrun.environment(),
        stageRoot = home.resolve("stage"),
        sandboxExec = testSandboxExec(home),
    )

    /** A test target of an `.xctestrun` whose bundle is at [path] among the products. */
    private fun target(path: String): String {
        val name = path.replace('/', '.')
        return "<key>$name</key><dict><key>TestBundlePath</key><string>__TESTROOT__/$path</string></dict>"
    }

    private fun plist(entries: String) = """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>$entries</dict></plist>"""
}
