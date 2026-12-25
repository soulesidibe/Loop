package loop.resource.ios

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * What `xcodebuild test-without-building` writes goes to the staging folder of the run, which goes with the run however it
 * ends. The whole [ConfinedIosTestRunner.run] runs over a fake `xcrun` and `xcodebuild`; staging needs `plutil` and `codesign`.
 */
@EnabledOnOs(OS.MAC)
class TestRunOutputTest {
    @TempDir
    lateinit var temp: Path

    // The runner resolves the links of its staging folder, and a temporary folder of macOS has one.
    private val root by lazy { temp.toRealPath() }
    private val stages by lazy { root.resolve("stages").createDirectories() }
    private val workspace by lazy { root.resolve("workspace").createDirectories() }
    private val fake by lazy { FakeXcrun(root.resolve("fake")) }

    /** The two output paths `xcodebuild` got, written once it filled them. */
    private val written by lazy { root.resolve("written") }

    @BeforeEach
    fun products() {
        val products = workspace.resolve(".build/DerivedData/Build/Products").createDirectories()
        val app = products.resolve("Debug-iphonesimulator/App.app").createDirectories()
        app.resolve("Info.plist").writeText(plist("<key>CFBundleExecutable</key><string>App</string>"))
        app.resolve("App").executable("#!/bin/sh\n")
    }

    private fun plist(entries: String) = """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>$entries</dict></plist>"""

    private fun Path.executable(text: String) {
        writeText(text)
        setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    /** Runs the pipeline with an `xcodebuild` that fills the output paths it is given, then does [end]. */
    private suspend fun run(
        end: String,
        timeoutMs: Long = 60_000L,
    ): IosTestOutcome {
        root.resolve("fake/bin/xcodebuild").also { it.parent.createDirectories() }.executable(
            """
            |#!/bin/sh
            |while [ ${'$'}# -gt 0 ]; do
            |  case "${'$'}1" in
            |    -derivedDataPath) derived="${'$'}2" ;;
            |    -resultBundlePath) result="${'$'}2" ;;
            |  esac
            |  shift
            |done
            |mkdir -p "${'$'}derived/Logs/Test" "${'$'}result/Data"
            |echo log >"${'$'}derived/Logs/Test/run.log"
            |echo data >"${'$'}result/Data/data"
            |printf '%s\n%s\n' "${'$'}derived" "${'$'}result" >"$written.part"
            |mv "$written.part" "$written"
            |$end
            |
            """.trimMargin(),
        )
        val runner = ConfinedIosTestRunner(hostHome = root, hostEnv = fake.environment(), stageRoot = stages)
        val spec =
            IosTestSpec(
                project = "App.xcodeproj",
                scheme = "App",
                sandboxed = false,
                deviceType = "iPhone 17",
                timeoutMs = timeoutMs,
            )
        return runner.run(spec, workspace, emptyMap()) { _, _, _, _ ->
            val target = "<key>App</key><dict><key>TestBundlePath</key><string>__TESTROOT__/Debug-iphonesimulator/App.app</string></dict>"
            workspace.resolve(".build/DerivedData/Build/Products/App.xctestrun").writeText(plist(target))
            IosBuildOutcome(0, "")
        }
    }

    /** `xcodebuild` wrote both outputs in one staging folder, and nothing of it is left. */
    private fun assertOutputGone() {
        val (derived, result) = written.readLines().map(Path::of)
        assertEquals(stages, derived.parent.parent)
        assertEquals(derived.parent, result.parent)
        assertEquals(emptyList(), stages.listDirectoryEntries())
    }

    @Test
    fun `a run that passes leaves no output`() {
        val outcome = runBlocking { run("exit 0") }
        assertEquals(0, outcome.exitCode, outcome.toString())
        assertOutputGone()
    }

    @Test
    fun `a run that fails leaves no output`() {
        val outcome = runBlocking { run("exit 65") }
        assertEquals(65, outcome.exitCode, outcome.toString())
        assertOutputGone()
    }

    @Test
    fun `a run past its timeout leaves no output`() {
        val outcome = runBlocking { run("exec sleep 90", timeoutMs = 10_000L) }
        assertTrue(outcome.timedOut, outcome.toString())
        assertOutputGone()
    }

    @Test
    fun `a cancelled run leaves no output`() {
        runBlocking {
            val run = async(Dispatchers.Default) { run("exec sleep 90") }
            withTimeout(1.minutes) { while (!written.exists() && run.isActive) delay(50.milliseconds) }
            run.cancelAndJoin()
        }
        assertOutputGone()
    }
}
