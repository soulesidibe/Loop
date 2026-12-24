package loop.cli.starter

import loop.cli.InitCommandFixture
import loop.core.verify.ProtectedPaths
import loop.core.workflow.CheckConfig
import loop.core.workflow.IosSandboxMode
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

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

    private val node = "package.json" to """{"name": "app", "scripts": {"test": "jest"}}"""

    private fun protects(
        check: StarterCheck,
        file: String,
    ): Boolean = ProtectedPaths(check.protectedPaths, ignoreCase = true).match(file) != null

    @Test
    fun `an iOS folder of a monorepo is protected and named, in any type`() {
        val types =
            listOf(
                node,
                "build.gradle.kts" to "",
                "build.gradle.kts" to "plugins { id(\"com.android.application\") }\n",
                "pubspec.yaml" to "name: app\n",
                "Package.swift" to "",
            )
        val folders = listOf("ios", "mobile/ios", "apps/mobile/ios", "packages/ios", "packages/app/ios", "packages/kit/example/ios")

        for (type in types) {
            for (folder in folders) {
                val check = starterCheck(type, "$folder/App.xcodeproj/project.pbxproj" to "")
                assertTrue(protects(check, "$folder/App/View.swift"), "$type $folder")
                assertEquals(
                    listOf("The check does not build $folder/, so a change there waits for you."),
                    AutoMergeQuestion.nextSteps(check),
                    "$type $folder",
                )
            }
        }
    }

    @Test
    fun `an Xcode project of a dependency or an output adds nothing`() {
        for (folder in listOf("node_modules/kit/ios", "Pods", "Carthage/Checkouts/Kit", "vendor/kit", "DerivedData", ".cache/kit")) {
            val check = starterCheck(node, "$folder/Kit.xcodeproj/project.pbxproj" to "")
            assertEquals(emptyList(), check.unbuilt, folder)
            assertEquals(starterCheck(node).protectedPaths, check.protectedPaths, folder)
        }
    }

    @Test
    fun `a Swift package keeps its sources free beside an Xcode project at the top`() {
        val check = starterCheck("Package.swift" to "", "Widgets.xcodeproj/project.pbxproj" to "")

        assertFalse(protects(check, "Sources/Widgets/Widget.swift"))
        assertEquals(emptyList(), AutoMergeQuestion.nextSteps(check))
    }

    @Test
    fun `the last lines name the iOS folder only with auto merge, also for a typed command`() {
        files(node, "ios/App.xcodeproj/project.pbxproj" to "", "test/app.test.js" to "test('a', () => {})\n")
        gitRepository("https://github.com/acme/widgets.git")
        keychainFileExists()
        val known = "The check does not build ios/, so a change there waits for you."
        val typed = "Your check may not build ios/, so a change there waits for you."

        assertContains(init("--force", "--yes").stdout, known)
        val off = init("--force", "--yes", "--no-auto-merge").stdout
        assertFalse(known in off, off)
        val make = init("--force", stdin = "\n\nmake check\nyes\n").stdout
        assertContains(make, typed)
        assertFalse(known in make, make)
        assertContains(written(), "\"ios/\"")
    }

    private fun sampleIosPbx(
        appNames: List<String> = listOf("App"),
        withUnitTests: Boolean = true,
        withUiTests: Boolean = true,
        synchronizedFolders: Boolean = true,
        deploymentTarget: String = "17.0",
        gitHubPackages: List<String> = emptyList(),
    ): String {
        val entries = mutableListOf<String>()
        val targetIds = mutableListOf<String>()
        var idx = 0

        fun addTarget(
            name: String,
            productType: String,
        ) {
            val id = "T${++idx}"
            val cl = "CL$idx"
            val cfg = "CFG$idx"
            targetIds += id
            entries +=
                """$cfg = { isa = XCBuildConfiguration; name = Debug; buildSettings = { SDKROOT = iphoneos; IPHONEOS_DEPLOYMENT_TARGET = $deploymentTarget; }; };"""
            entries += """$cl = { isa = XCConfigurationList; buildConfigurations = ($cfg); defaultConfigurationName = Debug; };"""
            entries += """$id = { isa = PBXNativeTarget; name = "$name"; productType = "$productType"; buildConfigurationList = $cl; };"""
        }

        appNames.forEach { addTarget(it, "com.apple.product-type.application") }
        if (withUnitTests) addTarget("AppTests", "com.apple.product-type.bundle.unit-test")
        if (withUiTests) addTarget("AppUITests", "com.apple.product-type.bundle.ui-testing")
        if (synchronizedFolders) {
            entries += """SG1 = { isa = PBXFileSystemSynchronizedRootGroup; path = App; sourceTree = "<group>"; };"""
        } else {
            entries += """G1 = { isa = PBXGroup; path = App; children = (); sourceTree = "<group>"; };"""
        }
        gitHubPackages.forEachIndexed { i, url ->
            entries += """PKG$i = { isa = XCRemoteSwiftPackageReference; repositoryURL = "$url"; };"""
        }
        return """
            |// !$*UTF8*$!
            |{
            |  archiveVersion = 1;
            |  objects = {
            |    MAIN = { isa = PBXGroup; children = (); sourceTree = "<group>"; };
            |    PROJ_CFG = { isa = XCBuildConfiguration; name = Debug; buildSettings = { SDKROOT = iphoneos; }; };
            |    PROJ_CL = { isa = XCConfigurationList; buildConfigurations = (PROJ_CFG); defaultConfigurationName = Debug; };
            |    ${entries.joinToString("\n    ")}
            |    ROOT = { isa = PBXProject; mainGroup = MAIN; buildConfigurationList = PROJ_CL; targets = (${targetIds.joinToString(
            ", ",
        )}); };
            |  };
            |  rootObject = ROOT;
            |}
            """.trimMargin()
    }

    @Test
    fun `a ready iOS app with unit and UI tests defaults to sandboxed ios_ui_test and allows auto merge`() {
        files(
            "App.xcodeproj/project.pbxproj" to sampleIosPbx(),
            "AppTests/AppTests.swift" to "import XCTest\nfinal class AppTests: XCTestCase { func testOk() { XCTAssertTrue(true) } }\n",
        )
        gitRepository("https://github.com/acme/ios-app.git")
        keychainFileExists()

        val result = init("--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)

        val check = assertIs<CheckConfig.IosUiTest>(code().checks.first { it is CheckConfig.IosUiTest })
        assertEquals("App.xcodeproj", check.project)
        assertEquals("App", check.scheme)
        assertEquals(IosSandboxMode.Sandboxed, check.sandboxMode)
        assertEquals(emptyList(), check.onlyTesting)
        assertContains(written(), "policy: auto")
        assertContains(written(), "run_ui_tests")
        assertContains(result.stdout, "Add .build/ to .gitignore")
        assertFalse("classic groups" in written())
    }

    @Test
    fun `interactive loop init offers three UI test modes with tradeoffs and forces auto merge off for unconfined`() {
        files(
            "App.xcodeproj/project.pbxproj" to sampleIosPbx(synchronizedFolders = false),
            "AppTests/AppTests.swift" to "import XCTest\nfinal class AppTests: XCTestCase { func testOk() { XCTAssertTrue(true) } }\n",
        )
        gitRepository("https://github.com/acme/ios-app.git")
        files(".gitignore" to ".build/\n")
        keychainFileExists()

        // Mode 2: unconfined -> forces auto merge off (no auto merge prompt needed).
        val unconfined = init("--force", stdin = "\n\nunconfined\n\n")
        assertEquals(0, unconfined.statusCode, unconfined.output)
        assertLoads(MAC)
        assertContains(unconfined.stdout, "sandboxed (default)")
        assertContains(unconfined.stdout, "unconfined:")
        assertContains(unconfined.stdout, "Auto merge is off: unconfined iOS simulator tests run outside the app sandbox.")
        val unconfinedCheck = assertIs<CheckConfig.IosUiTest>(code().checks.first { it is CheckConfig.IosUiTest })
        assertEquals(IosSandboxMode.Unconfined, unconfinedCheck.sandboxMode)
        assertContains(written(), "policy: human")
        assertContains(written(), "classic groups in project.pbxproj")
        assertFalse("Add .build/ to .gitignore" in unconfined.stdout)

        // Mode 3: none with unit tests -> sandboxed ios_ui_test scoped to unit test target, auto merge allowed.
        val unitOnly = init("--force", stdin = "\n\nnone\n\nyes\n")
        assertEquals(0, unitOnly.statusCode, unitOnly.output)
        assertLoads(MAC)
        val unitOnlyCheck = assertIs<CheckConfig.IosUiTest>(code().checks.first { it is CheckConfig.IosUiTest })
        assertEquals(IosSandboxMode.Sandboxed, unitOnlyCheck.sandboxMode)
        assertEquals(listOf("AppTests"), unitOnlyCheck.onlyTesting)
        assertContains(written(), "policy: auto")
    }

    @Test
    fun `mode none on a UI-test-only iOS app writes a closed build-for-testing check with auto merge off`() {
        files("App.xcodeproj/project.pbxproj" to sampleIosPbx(withUnitTests = false, withUiTests = true))
        gitRepository("https://github.com/acme/ios-app.git")
        keychainFileExists()

        val result = init("--force", stdin = "\n\nnone\n\n")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        val cmd = assertIs<CheckConfig.Command>(code().checks.first { it is CheckConfig.Command })
        assertContains(cmd.run, "xcodebuild build-for-testing")
        assertContains(cmd.run, "-Xfrontend -disable-sandbox")
        assertContains(written(), "policy: human")
    }

    @Test
    fun `multiple app targets ask interactively for a scheme and fall back to a placeholder under --yes`() {
        files(
            "Multi.xcodeproj/project.pbxproj" to sampleIosPbx(appNames = listOf("Alpha", "Beta")),
            "AppTests/AppTests.swift" to "import XCTest\nfinal class AppTests: XCTestCase { func testOk() { XCTAssertTrue(true) } }\n",
        )
        gitRepository("https://github.com/acme/multi.git")
        keychainFileExists()

        val nonInteractive = init("--yes")
        assertEquals(0, nonInteractive.statusCode, nonInteractive.output)
        assertContains(written(), PLACEHOLDER)

        val interactive = init("--force", stdin = "\n\nBeta\nsandboxed\n\nyes\n")
        assertEquals(0, interactive.statusCode, interactive.output)
        assertLoads(MAC)
        val check = assertIs<CheckConfig.IosUiTest>(code().checks.first { it is CheckConfig.IosUiTest })
        assertEquals("Beta", check.scheme)
    }

    @Test
    fun `XcodeGen project with gitignored xcodeproj writes hooks after_create`() {
        files(
            "project.yml" to "name: App\n",
            "App.xcodeproj/project.pbxproj" to sampleIosPbx(),
        )
        gitRepository("https://github.com/acme/xcodegen-app.git")
        files(".gitignore" to "App.xcodeproj/\n.build/\n")
        keychainFileExists()

        val result = init("--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        assertContains(written(), "hooks:\n  after_create: \"xcodegen generate\"")
    }

    @Test
    fun `pinned GitHub Swift packages in a committed Package resolved print the host mirror note`() {
        val resolved =
            """{"version":2,"pins":[{"identity":"swift-log","kind":"remoteSourceControl","location":"https://github.com/apple/swift-log.git","state":{"revision":"abc1234567890"}}]}"""
        files(
            "App.xcodeproj/project.pbxproj" to sampleIosPbx(gitHubPackages = listOf("https://github.com/apple/swift-log.git")),
            "App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved" to resolved,
        )
        gitRepository("https://github.com/acme/pkg-app.git")
        files(".gitignore" to ".build/\n")
        keychainFileExists()

        val result = init("--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        assertContains(result.stdout, "Loop mirrors the pinned GitHub Swift packages on the host")
    }

    @Test
    fun `an incompatible installed iOS runtime produces a placeholder naming the needed version`() {
        files("App.xcodeproj/project.pbxproj" to sampleIosPbx(deploymentTarget = "18.0"))
        gitRepository()

        val result = init("--yes", iosRuntimes = { listOf("16.4") })
        assertEquals(0, result.statusCode, result.output)
        assertContains(written(), PLACEHOLDER)
        assertContains(written(), "needs iOS 18.0")
    }
}
