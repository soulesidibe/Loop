package loop.resource.ios

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Unit tests for [ConfinedIosTestRunner] command generation, profile rendering, output trimming, and fail-fast build errors. */
class ConfinedIosTestRunnerTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `buildForTestingArgs includes closed-sandbox flags, scmProvider system, and headerpad`() {
        val spec = IosTestSpec(project = "App.xcodeproj", scheme = "App")
        val args = ConfinedIosTestRunner.buildForTestingArgs(spec, root.resolve("DerivedData"), hostArch = "arm64")

        assertEquals("xcodebuild", args[0])
        assertEquals("build-for-testing", args[1])
        assertTrue("-project" in args && "App.xcodeproj" in args)
        assertTrue("-scheme" in args && "App" in args)
        assertTrue("-scmProvider" in args && "system" in args)
        assertTrue("-IDEPackageSupportDisableManifestSandbox=YES" in args)
        assertTrue("-IDEPackageSupportDisablePluginExecutionSandbox=YES" in args)
        assertTrue("-skipMacroValidation" in args)
        assertTrue("-skipPackagePluginValidation" in args)
        assertTrue("ARCHS=arm64" in args)
        assertTrue("ENABLE_DEBUG_DYLIB=NO" in args)
        assertTrue("CODE_SIGNING_ALLOWED=NO" in args)
        assertTrue("OTHER_LDFLAGS=\$(inherited) -Wl,-headerpad,0x400" in args)
        assertTrue("OTHER_SWIFT_FLAGS=\$(inherited) -Xfrontend -disable-sandbox" in args)
    }

    @Test
    fun `buildForTestingArgs names a test plan only when the check has one`() {
        val spec = IosTestSpec(project = "App.xcodeproj", scheme = "App")
        val plain = ConfinedIosTestRunner.buildForTestingArgs(spec, root, hostArch = "arm64")
        val planned = ConfinedIosTestRunner.buildForTestingArgs(spec.copy(testPlan = "Smoke tests"), root, hostArch = "arm64")

        assertFalse("-testPlan" in plain)
        assertEquals("Smoke tests", planned[planned.indexOf("-testPlan") + 1])
        assertEquals(plain, planned - "-testPlan" - "Smoke tests")
    }

    @Test
    fun `testWithoutBuildingArgs uses only xctestrun, destination udid, Loop's output folder, and validated only-testing filters`() {
        val xctestrun = root.resolve("run.xctestrun")
        val args =
            ConfinedIosTestRunner.testWithoutBuildingArgs(
                xctestrun,
                "11111111-2222-3333-4444-555555555555",
                root,
                listOf("AppUITests/HomeTests/testTap", "AppTests"),
            )

        assertEquals(
            listOf(
                "xcodebuild",
                "test-without-building",
                "-xctestrun",
                xctestrun.toString(),
                "-destination",
                "id=11111111-2222-3333-4444-555555555555",
                "-derivedDataPath",
                root.resolve("DerivedData").toString(),
                "-resultBundlePath",
                root.resolve("result.xcresult").toString(),
                "-parallel-testing-enabled",
                "NO",
                "-only-testing:AppUITests/HomeTests/testTap",
                "-only-testing:AppTests",
            ),
            args,
        )
    }

    @Test
    fun `SimboxBuilder renders localhost rule only when allowLocalhost is true`() {
        val template = SimboxBuilder.readResource("app_confined.sb")
        val closed = SimboxBuilder.renderProfile(template, allowLocalhost = false)
        assertFalse("localhost:*" in closed)
        assertTrue("/private/etc/shells" in closed)

        val local = SimboxBuilder.renderProfile(template, allowLocalhost = true)
        assertTrue("""(allow network* (remote ip "localhost:*") (local ip "localhost:*"))""" in local)
    }

    @Test
    fun `failed closed build returns immediately without starting any simulator`() =
        runTest {
            val runner = ConfinedIosTestRunner(hostHome = root, hostEnv = emptyMap())
            val spec = IosTestSpec(project = "App.xcodeproj", scheme = "App")
            val outcome =
                runner.run(spec, root, emptyMap()) { _, _, _, _ ->
                    IosBuildOutcome(
                        exitCode = 65,
                        output = "App/View.swift:12:5: error: cannot find 'foo' in scope\n** TEST BUILD FAILED **\n",
                    )
                }

            assertEquals(65, outcome.exitCode)
            assertTrue("cannot find 'foo' in scope" in outcome.output, outcome.output)
        }

    @Test
    fun `auditAndInject reads each binary in its place, so only an extension may search the frameworks of its app`() {
        val runner = ConfinedIosTestRunner(hostHome = root)
        val climbing = syntheticMachO(rpaths = listOf(EXTENSION_RPATH))

        fun stage(vararg binaries: String): Path {
            val products = Files.createTempDirectory(root, "products")
            for (binary in binaries) products.resolve(binary).also { it.parent.createDirectories() }.writeBytes(climbing)
            return products
        }

        val good = stage("App.app/PlugIns/W.appex/W")
        runner.auditAndInject(good)
        val widget = Path.of("App.app/PlugIns/W.appex/W")
        assertTrue(MachO.SIMBOX_INSTALL_NAME in MachO.audit(good.resolve(widget), widget).getOrThrow().strongDylibs)

        for (binary in listOf("App.app/App", "App.app/W.appex/W")) {
            val failure = assertFailsWith<IOException> { runner.auditAndInject(stage("App.app/PlugIns/W.appex/W", binary)) }
            assertTrue("$binary: disallowed LC_RPATH" in failure.message.orEmpty(), failure.message)
        }
    }

    @Test
    fun `auditLinks refuses a link from one bundle to its neighbour`() {
        val runner = ConfinedIosTestRunner(hostHome = root)
        val products = root.resolve("products")
        // No .app holds the link, so only the audit of each bundle on its own sees that it leaves one.
        val tests = products.resolve("Tests.xctest/Real").createDirectories().parent
        products.resolve("Kit.framework").createDirectories()
        Files.createSymbolicLink(tests.resolve("Inside"), Path.of("Real"))
        runner.auditLinks(products)

        Files.createSymbolicLink(tests.resolve("Frameworks"), Path.of("../Kit.framework"))
        assertTrue(MachO.auditBundleSymlinks(products).isSuccess)
        val failure = assertFailsWith<IOException> { runner.auditLinks(products) }
        assertTrue("escapes" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `an xctestrun of an earlier build never stands for this one's`() =
        runTest {
            val products = root.resolve(".build/DerivedData/Build/Products").createDirectories()
            val stale = products.resolve("App_old.xctestrun").also { it.writeText("stale") }
            val outcome =
                ConfinedIosTestRunner(hostHome = root, hostEnv = emptyMap(), sandboxExec = testSandboxExec(root))
                    .run(IosTestSpec(project = "App.xcodeproj", scheme = "App"), root, emptyMap()) { _, _, _, _ -> IosBuildOutcome(0, "") }

            assertFalse(stale.exists())
            assertTrue("produced no .xctestrun" in outcome.startError.orEmpty(), outcome.toString())
        }

    @Test
    fun `a products folder linked out of the workspace is refused and nothing in it is deleted`() =
        runTest {
            val outside = root.resolve("outside").createDirectories()
            val other = outside.resolve("Other.xctestrun").also { it.writeText("theirs") }
            val workspace = root.resolve("workspace").createDirectories()
            val build = workspace.resolve(".build/DerivedData/Build").createDirectories()
            Files.createSymbolicLink(build.resolve("Products"), outside)
            val outcome =
                ConfinedIosTestRunner(hostHome = root, hostEnv = emptyMap())
                    .run(IosTestSpec(project = "App.xcodeproj", scheme = "App"), workspace, emptyMap()) { _, _, _, _ ->
                        IosBuildOutcome(0, "")
                    }

            assertTrue(other.exists())
            assertTrue("inside the workspace" in outcome.startError.orEmpty(), outcome.toString())
        }

    @Test
    fun `both profiles open no host socket and signal no host process`() {
        for (name in listOf("app_confined.sb", "sim_device.sb")) {
            val profile = SimboxBuilder.renderProfile(SimboxBuilder.readResource(name), allowLocalhost = false)
            assertFalse("(remote unix)" in profile, name)
            assertTrue("(deny signal)\n(allow signal (target same-sandbox))" in profile, name)
        }
    }

    @Test
    fun `both profiles hide the given paths, quoted, before they open the folders of the run`() {
        for (name in listOf("app_confined.sb", "sim_device.sb")) {
            val template = SimboxBuilder.readResource(name)
            val profile = SimboxBuilder.renderProfile(template, allowLocalhost = false, listOf(Path.of("/a \"b\"/loop"), Path.of("/k")))
            val rule = """(deny file-read* (subpath "/a \"b\"/loop") (subpath "/k"))"""
            assertTrue(rule in profile, profile)
            assertTrue(profile.indexOf(rule) < profile.indexOf("""(subpath (param "STAGE"))"""), name)
            assertFalse("__LOOP" in SimboxBuilder.renderProfile(template, allowLocalhost = false), name)
            val terminals = SimboxBuilder.renderProfile(template, allowLocalhost = false, terminals = listOf(Path.of("/dev/ttys001")))
            assertTrue(
                ")\n(deny file-read* file-write* (literal \"/dev/ttys001\"))\n(allow file-read* file-write* (require-all" in terminals,
                name,
            )
        }
    }

    @Test
    fun `IosTestOutput shows the reason of a run that failed before any test`() {
        val summary = IosTestOutput.summarize("Testing failed:\n\tMissing bundle ID.\n** TEST EXECUTE FAILED **\n", exitCode = 65)
        assertTrue("Missing bundle ID." in summary, summary)
    }

    @Test
    fun `a run whose every count is zero ran no test, one with a Swift Testing count did`() {
        val none = "Executed 0 tests, with 0 failures (0 unexpected) in 0.000 (0.001) seconds\n** TEST EXECUTE SUCCEEDED **"
        assertTrue(IosTestOutput.ranNoTest(none))
        assertFalse(IosTestOutput.ranNoTest("$none\nTest run with 3 tests in 1 suite passed after 0.1 seconds."))
        assertFalse(IosTestOutput.ranNoTest("$none\nTest case 'Cart/total()' passed on 'iPhone 17' (0.001 seconds)"))
        assertFalse(IosTestOutput.ranNoTest("Executed 10 tests, with 0 failures (0 unexpected) in 1.0 (1.1) seconds"))
    }

    @Test
    fun `a run that reports no test at all ran no test`() {
        assertTrue(IosTestOutput.ranNoTest("** TEST EXECUTE SUCCEEDED **"))
        assertTrue(IosTestOutput.ranNoTest(""))
        assertFalse(IosTestOutput.ranNoTest("Test case 'Cart/total()' passed on 'iPhone 17' (0.001 seconds)"))
        assertEquals("no test ran: xcodebuild reported no test", IosTestOutput.noTestReason("** TEST EXECUTE SUCCEEDED **"))
        assertEquals(null, IosTestOutput.noTestReason("Executed 1 test, with 0 failures (0 unexpected) in 1.0 (1.1) seconds"))
        assertFalse("passed" in IosTestOutput.summarize("", exitCode = 0))
    }

    @Test
    fun `IosTestOutput keeps test summary and error lines`() {
        val raw =
            """
            |CompileSwift normal arm64 ContentView.swift
            |Ld /path/to/App normal
            |Test Suite 'SampleAppUITests' started at 2026-12-24
            |Test Case '-[SampleAppUITests testTap]' failed (1.234 seconds).
            |Executed 1 test, with 1 failure (0 unexpected) in 1.234 (1.235) seconds
            |** TEST FAILED **
            """.trimMargin()
        val summary = IosTestOutput.summarize(raw, exitCode = 65)
        assertFalse("CompileSwift" in summary)
        assertTrue("Test Case '-[SampleAppUITests testTap]' failed" in summary)
        assertTrue("** TEST FAILED **" in summary)
    }

    @Test
    fun `selectSimulatorFromRuntimesJson picks newest available iOS runtime and an iPhone device type`() {
        val json =
            """
            {
              "runtimes": [
                {
                  "name": "iOS 18.4",
                  "identifier": "com.apple.CoreSimulator.SimRuntime.iOS-18-4",
                  "platform": "iOS",
                  "version": "18.4",
                  "isAvailable": true,
                  "supportedDeviceTypes": [
                    {"name": "iPod touch (7th generation)", "identifier": "com.apple.CoreSimulator.SimDeviceType.iPod-touch--7th-generation-", "productFamily": "iPhone"},
                    {"name": "iPhone 16", "identifier": "com.apple.CoreSimulator.SimDeviceType.iPhone-16", "productFamily": "iPhone"}
                  ]
                },
                {
                  "name": "iOS 26.5",
                  "identifier": "com.apple.CoreSimulator.SimRuntime.iOS-26-5",
                  "platform": "iOS",
                  "version": "26.5",
                  "isAvailable": true,
                  "supportedDeviceTypes": [
                    {"name": "iPhone 17 Pro", "identifier": "com.apple.CoreSimulator.SimDeviceType.iPhone-17-Pro", "productFamily": "iPhone"}
                  ]
                },
                {
                  "name": "iOS 27.0",
                  "identifier": "com.apple.CoreSimulator.SimRuntime.iOS-27-0",
                  "platform": "iOS",
                  "version": "27.0",
                  "isAvailable": false,
                  "supportedDeviceTypes": [
                    {"name": "iPhone 18", "identifier": "com.apple.CoreSimulator.SimDeviceType.iPhone-18", "productFamily": "iPhone"}
                  ]
                }
              ]
            }
            """.trimIndent()

        assertEquals(
            "com.apple.CoreSimulator.SimDeviceType.iPhone-17-Pro" to "com.apple.CoreSimulator.SimRuntime.iOS-26-5",
            ConfinedIosTestRunner.selectSimulatorFromRuntimesJson(json),
        )
        assertEquals(
            "com.apple.CoreSimulator.SimDeviceType.iPhone-16" to "com.apple.CoreSimulator.SimRuntime.iOS-18-4",
            ConfinedIosTestRunner.selectSimulatorFromRuntimesJson(json, requestedRuntime = "iOS 18.4"),
        )
    }
}
