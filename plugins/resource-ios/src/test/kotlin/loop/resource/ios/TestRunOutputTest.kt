package loop.resource.ios

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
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
        val runner =
            ConfinedIosTestRunner(hostHome = root, hostEnv = fake.environment(), stageRoot = stages, sandboxExec = testSandboxExec(root))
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

    /** The end of an `xcodebuild` whose test passed: with no test in its output, the run would not pass. */
    private val passes = "echo 'Executed 1 test, with 0 failures (0 unexpected) in 0.100 (0.101) seconds'\nexit 0"

    /** `xcodebuild` wrote both outputs in one staging folder, and nothing of it is left. */
    private fun assertOutputGone() {
        val (derived, result) = written.readLines().map(Path::of)
        assertEquals(stages, derived.parent.parent)
        assertEquals(derived.parent, result.parent)
        assertEquals(emptyList(), stages.listDirectoryEntries())
    }

    @Test
    fun `a run that passes leaves no output`() {
        val outcome = runBlocking { run(passes) }
        assertEquals(0, outcome.exitCode, outcome.toString())
        assertEquals(null, outcome.startError)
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
        // The timeout covers the staging too: on a loaded machine it may end before `xcodebuild` wrote anything.
        for (timeoutMs in listOf(5_000L, 20_000L, 60_000L)) {
            val outcome = runBlocking { run("exec sleep 90", timeoutMs) }
            assertTrue(outcome.timedOut, outcome.toString())
            if (written.exists()) break
        }
        assertOutputGone()
    }

    @Test
    fun `the output of a run does not name its deleted result bundle`() {
        val start = """printf 'Writing result bundle at path:\n\t%s\n\n' "${'$'}result""""
        val banner = """printf 'Testing failed:\n\tNo bundle ID.\nTest session results, code coverage, and logs:\n\t%s\n' "${'$'}result""""
        val outcome = runBlocking { run("$start\n$banner\nexit 65") }
        assertEquals("Testing failed:\n\tNo bundle ID.", outcome.output)
    }

    @Test
    fun `a run names the staging folder it could not delete`() {
        assumeTrue(System.getProperty("user.name") != "root", "root deletes from a read only folder")
        val outcome = runBlocking { run("chmod 500 \"${'$'}result/Data\"\n$passes") }
        val stage = stages.listDirectoryEntries().single()
        stage.resolve("result.xcresult/Data").setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        assertEquals(0, outcome.exitCode, outcome.toString())
        assertEquals(null, outcome.startError)
        assertTrue(outcome.output.endsWith("Loop could not delete its folder $stage"), outcome.output)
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
