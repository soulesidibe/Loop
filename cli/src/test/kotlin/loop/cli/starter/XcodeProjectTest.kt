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

    /** The files that make a project of each type, other than an Xcode project. */
    private val types: Map<ProjectType, Array<Pair<String, String>>> =
        mapOf(
            AndroidProject to arrayOf("build.gradle.kts" to "plugins { id(\"com.android.application\") }\n"),
            GradleProject to arrayOf("build.gradle.kts" to ""),
            MavenProject to arrayOf("pom.xml" to "<project/>\n"),
            NodeProject to arrayOf(node),
            DenoProject to arrayOf("deno.json" to """{"tasks": {"test": "deno test"}}"""),
            GoProject to arrayOf("go.mod" to "module example.com/app\n"),
            RustProject to arrayOf("Cargo.toml" to "[package]\nname = \"app\"\n"),
            PythonProject to
                arrayOf("pyproject.toml" to "[project]\nname = \"app\"\ndependencies = [\"pytest\"]\n", "tests/test_app.py" to ""),
            PhpProject to arrayOf("composer.json" to "{}"),
            DotNetProject to arrayOf("App.csproj" to "<Project Sdk=\"Microsoft.NET.Sdk\"></Project>\n"),
            SwiftProject to arrayOf("Package.swift" to ""),
            RubyProject to arrayOf("Gemfile" to "gem \"rspec\"\n", "spec/app_spec.rb" to ""),
            DartProject to arrayOf("pubspec.yaml" to "name: app\n"),
            CMakeProject to arrayOf("CMakeLists.txt" to "project(app)\n"),
        )

    /** The type whose check init offers for the files in the project folder. */
    private fun firstType(): ProjectType? =
        ProjectFolder(project, host(MAC)) { null }.let { folder -> PROJECT_TYPES.firstOrNull { folder.checkOf(it) != null } }

    @Test
    fun `an iOS folder of a monorepo is protected and named, in every type`() {
        assertEquals(PROJECT_TYPES.toSet() - XcodeProject, types.keys, "a new type needs its files here")
        val folders = listOf("ios", "mobile/ios", "apps/mobile/ios", "packages/ios", "packages/app/ios", "packages/kit/example/ios")

        for ((type, files) in types) {
            val name = PROJECT_TYPE_NAMES[type]
            for (folder in folders) {
                val check = starterCheck(*files, "$folder/App.xcodeproj/project.pbxproj" to "")
                assertEquals(type, firstType(), name)
                assertTrue(protects(check, "$folder/App/View.swift"), "$name $folder")
                assertTrue(protects(check, "Other.xcodeproj/project.pbxproj"), "$name $folder")
                assertTrue(protects(check, "Other.xcworkspace/contents.xcworkspacedata"), "$name $folder")
                assertEquals(
                    listOf("The check does not build $folder/, so a change there waits for you."),
                    XcodeProject.nextSteps(check, autoMerge = true) + AutoMergeQuestion.unknownFiles(check),
                    "$name $folder",
                )
            }
        }
    }

    @Test
    fun `an Xcode project at the top is protected and named, in every type that comes before it`() {
        val before = types.filterKeys { PROJECT_TYPES.indexOf(it) < PROJECT_TYPES.indexOf(XcodeProject) } - SwiftProject

        for ((type, files) in before) {
            val name = PROJECT_TYPE_NAMES[type]
            val check = starterCheck(*files, "App.xcodeproj/project.pbxproj" to "")
            assertEquals(type, firstType(), name)
            for (file in listOf("App/View.swift", "App/Info.plist", "App.xcodeproj/project.pbxproj")) {
                assertTrue(protects(check, file), "$name $file")
            }
            assertEquals(
                listOf(
                    "The check does not build the Xcode project at the top, " +
                        "so a change to a Swift, Objective-C, interface or settings file waits for you.",
                ),
                XcodeProject.nextSteps(check, autoMerge = true),
                name,
            )
        }
    }

    @Test
    fun `with no Xcode project, the check of each type stays as the type gives it`() {
        for ((type, files) in types) {
            val name = PROJECT_TYPE_NAMES[type]
            // The Xcode project of a dependency is none of this project.
            val check = starterCheck(*files, "vendor/kit/Kit.xcodeproj/project.pbxproj" to "")
            val own = ProjectFolder(project, host(MAC)) { null }.checkOf(type)
            assertEquals(own?.protectedPaths, check.protectedPaths, name)
            assertEquals(emptyList(), check.unbuilt, name)
        }
    }

    @Test
    fun `an Xcode project in a subfolder of a folder with no type is protected and named`() {
        val check = starterCheck("ios/App.xcodeproj/project.pbxproj" to "")

        assertEquals(null, firstType())
        assertTrue(check.custom)
        assertFalse(check.typeFiles)
        assertTrue(protects(check, "ios/App/View.swift"))
        assertFalse(protects(check, "server/main.zig"))
        assertEquals(
            listOf("Your check may not build ios/, so a change there waits for you."),
            XcodeProject.nextSteps(check, autoMerge = true),
        )
        assertEquals(StarterCheck.UNKNOWN.protectedPaths, starterCheck("README.md" to "").protectedPaths)
    }

    @Test
    fun `without auto merge one line names each place that the check does not build`() {
        val both = starterCheck(node, "ios/App.xcodeproj/project.pbxproj" to "", "App.xcodeproj/project.pbxproj" to "")

        assertEquals(
            listOf(
                "The check does not build ios/ and the Xcode project at the top, so test a change there yourself before you approve it.",
            ),
            XcodeProject.nextSteps(both, autoMerge = false),
        )
        assertEquals(emptyList(), XcodeProject.nextSteps(starterCheck(node), autoMerge = false))
    }

    @Test
    fun `the build-only command keeps its user caches in TMPDIR, unless the workflow names a folder or there is no TMPDIR`() {
        fun userHome(vararg env: Pair<String, String>): String {
            val shell = ProcessBuilder("/bin/sh", "-c", "${XcodeProject.OWN_USER_HOME} /usr/bin/env")
            shell.environment().run {
                clear()
                putAll(env)
            }
            val lines =
                shell
                    .start()
                    .inputStream
                    .bufferedReader()
                    .readLines()
            return lines.single { it.startsWith("CFFIXED_USER_HOME=") }.substringAfter('=')
        }

        assertEquals("/a/T/user-home", userHome("TMPDIR" to "/a/T"))
        assertEquals("/a/T/user-home", userHome("TMPDIR" to "/a/T/"))
        assertEquals("/caches", userHome("TMPDIR" to "/a/T", "CFFIXED_USER_HOME" to "/caches"))
        assertEquals("", userHome())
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
        assertEquals(emptyList(), XcodeProject.nextSteps(check, autoMerge = true) + AutoMergeQuestion.unknownFiles(check))
    }

    @Test
    fun `the last lines name the iOS folder that the check does not build, also for a typed command`() {
        files(node, "ios/App.xcodeproj/project.pbxproj" to "", "test/app.test.js" to "test('a', () => {})\n")
        gitRepository("https://github.com/acme/widgets.git")
        keychainFileExists()
        val known = "The check does not build ios/, so a change there waits for you."
        val typed = "Your check may not build ios/, so a change there waits for you."

        assertContains(init("--force", "--yes").stdout, known)
        val off = init("--force", "--yes", "--no-auto-merge").stdout
        assertFalse(known in off, off)
        assertContains(off, "The check does not build ios/, so test a change there yourself before you approve it.")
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
        unitTestName: String = "AppTests",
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
        if (withUnitTests) addTarget(unitTestName, "com.apple.product-type.bundle.unit-test")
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
        assertContains(cmd.run, "${XcodeProject.OWN_USER_HOME} xcodebuild build-for-testing")
        assertContains(cmd.run, "-Xfrontend -disable-sandbox")
        assertContains(written(), "policy: human")
    }

    @Test
    fun `mode none with a unit test target that only_testing cannot name writes a build check that loads`() {
        // The default name of Xcode for the product "My App": the loader refuses a space in only_testing.
        files("App.xcodeproj/project.pbxproj" to sampleIosPbx(unitTestName = "My AppTests"))
        gitRepository("https://github.com/acme/ios-app.git")
        keychainFileExists()

        val result = init("--force", stdin = "\n\nnone\n\n")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        assertTrue(code().checks.none { it is CheckConfig.IosUiTest }, written())
        val cmd = assertIs<CheckConfig.Command>(code().checks.first { it is CheckConfig.Command })
        assertContains(cmd.run, "${XcodeProject.OWN_USER_HOME} xcodebuild build-for-testing")
        assertContains(written(), "only_testing cannot name the unit test target My AppTests")
        assertContains(written(), "policy: human")

        // The sandboxed mode names no target, so the same project keeps its ios_ui_test check.
        val sandboxed = init("--force", stdin = "\n\nsandboxed\n\nyes\n")
        assertEquals(0, sandboxed.statusCode, sandboxed.output)
        assertLoads(MAC)
        assertIs<CheckConfig.IosUiTest>(code().checks.first { it is CheckConfig.IosUiTest })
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
        // The question names each scheme, not only its default.
        assertContains(interactive.stdout, "Xcode scheme to build and test, Alpha or Beta [Alpha]: ")
        val check = assertIs<CheckConfig.IosUiTest>(code().checks.first { it is CheckConfig.IosUiTest })
        assertEquals("Beta", check.scheme)
    }

    @Test
    fun `a chosen scheme with its own shared file runs only the tests that file enables`() {
        // Beta's shared scheme runs the unit tests and skips the UI tests; Alpha has no shared scheme.
        val beta =
            """
            |<Scheme LastUpgradeVersion="1600" version="1.7">
            |  <BuildAction><BuildActionEntries>
            |    <BuildActionEntry><BuildableReference BlueprintName="Beta" /></BuildActionEntry>
            |  </BuildActionEntries></BuildAction>
            |  <TestAction>
            |    <Testables>
            |      <TestableReference skipped="NO"><BuildableReference BlueprintName="AppTests" /></TestableReference>
            |      <TestableReference skipped="YES"><BuildableReference BlueprintName="AppUITests" /></TestableReference>
            |    </Testables>
            |  </TestAction>
            |</Scheme>
            """.trimMargin()
        files(
            "Multi.xcodeproj/project.pbxproj" to sampleIosPbx(appNames = listOf("Alpha", "Beta")),
            "Multi.xcodeproj/xcshareddata/xcschemes/Beta.xcscheme" to beta,
            "AppTests/AppTests.swift" to "import XCTest\nfinal class AppTests: XCTestCase { func testOk() { XCTAssertTrue(true) } }\n",
        )
        gitRepository("https://github.com/acme/multi.git")
        keychainFileExists()

        // No UI test is left in Beta, so init asks for no UI test mode: the scheme, the check, then auto merge.
        val result = init("--force", stdin = "\n\nBeta\n\nyes\n")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        assertFalse("iOS UI test mode" in result.stdout, result.stdout)
        val check = assertIs<CheckConfig.IosUiTest>(code().checks.first { it is CheckConfig.IosUiTest })
        assertEquals("Beta", check.scheme)
        assertEquals(IosSandboxMode.Sandboxed, check.sandboxMode)
        assertEquals(emptyList(), check.onlyTesting)
    }

    @Test
    fun `a check command typed after the iOS questions replaces the ios_ui_test check and gets no auto merge`() {
        files("App.xcodeproj/project.pbxproj" to sampleIosPbx())
        gitRepository("https://github.com/acme/ios-app.git")
        keychainFileExists()

        val typed = "xcodebuild test -scheme App -destination 'platform=iOS Simulator,name=iPhone 17'"
        val result = init("--force", stdin = "\n\nsandboxed\n$typed\n")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        assertTrue(code().checks.none { it is CheckConfig.IosUiTest }, written())
        assertEquals(typed, checkCommand())
        assertFalse("run_ui_tests" in written(), written())
        assertContains(result.stdout, "Auto merge is off: your check uses xcodebuild")
        assertContains(written(), "policy: human")
    }

    @Test
    fun `an iOS app with no test target gets a closed build check with auto merge off`() {
        files("App.xcodeproj/project.pbxproj" to sampleIosPbx(withUnitTests = false, withUiTests = false))
        gitRepository("https://github.com/acme/ios-app.git")
        keychainFileExists()

        val result = init("--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        val cmd = assertIs<CheckConfig.Command>(code().checks.first { it is CheckConfig.Command })
        assertContains(cmd.run, "${XcodeProject.OWN_USER_HOME} xcodebuild build-for-testing -project App.xcodeproj -scheme App")
        assertContains(written(), "No iOS test targets were found")
        assertContains(result.stdout, "Auto merge is off: this check builds the app but runs no tests.")
        assertContains(written(), "policy: human")
    }

    @Test
    fun `XcodeGen project with gitignored xcodeproj writes hooks after_create`() {
        files(
            "project.yml" to "name: App\n",
            "App.xcodeproj/project.pbxproj" to sampleIosPbx(synchronizedFolders = false),
        )
        gitRepository("https://github.com/acme/xcodegen-app.git")
        files(".gitignore" to "App.xcodeproj/\n.build/\n")
        keychainFileExists()

        val result = init("--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        assertContains(written(), "hooks:\n  after_create: \"xcodegen generate\"")
        // Git ignores the generated project, so the agent makes it again and is never told to edit project.pbxproj by hand.
        assertContains(written(), "run `xcodegen generate`, and never edit project.pbxproj")
        assertFalse("classic groups" in written(), written())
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

        repo.git("config", "user.name", "Ada Lovelace")
        repo.git("config", "user.email", "ada@example.com")

        val result = init("--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        assertContains(result.stdout, "Loop copies the pinned GitHub Swift packages on the host into ~/.loop-tools/packages")
        // Loop makes the copies only when read_home covers their folder, and a build reads them through this git config.
        val sandbox = sandboxBlock()
        assertContains(sandbox, "  read_home:\n")
        assertContains(sandbox, "    - ~/.loop-tools/packages\n")
        assertContains(sandbox, "    GIT_CONFIG_GLOBAL: ~/.loop-tools/packages/gitconfig\n")
        // That config has no identity, so the commits of the agent take the user's from the env.
        assertContains(sandbox, "    GIT_AUTHOR_NAME: \"Ada Lovelace\"\n")
        assertContains(sandbox, "    GIT_AUTHOR_EMAIL: \"ada@example.com\"\n")
        assertContains(sandbox, "    GIT_COMMITTER_NAME: \"Ada Lovelace\"\n")
        assertContains(sandbox, "    GIT_COMMITTER_EMAIL: \"ada@example.com\"\n")
        assertFalse("Set your name and your email" in result.stdout, result.stdout)
    }

    @Test
    fun `with no git identity the package copies setup leaves the name and the email as comments and asks for them`() {
        val resolved =
            """{"version":2,"pins":[{"identity":"swift-log","kind":"remoteSourceControl","location":"https://github.com/apple/swift-log.git","state":{"revision":"abc1234567890"}}]}"""
        files(
            "App.xcodeproj/project.pbxproj" to sampleIosPbx(gitHubPackages = listOf("https://github.com/apple/swift-log.git")),
            "App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved" to resolved,
        )
        gitRepository("https://github.com/acme/pkg-app.git")
        files(".gitignore" to ".build/\n")
        keychainFileExists()
        // The git of the fixture has no user.name and no user.email: its home is a folder of the test.

        val result = init("--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        val sandbox = sandboxBlock()
        assertContains(sandbox, "    GIT_CONFIG_GLOBAL: ~/.loop-tools/packages/gitconfig\n")
        assertContains(sandbox, "    # GIT_AUTHOR_NAME: \"Your Name\"\n")
        assertContains(sandbox, "    # GIT_COMMITTER_EMAIL: \"you@example.com\"\n")
        assertContains(result.stdout, "Set your name and your email in sandbox.env of WORKFLOW.md")
    }

    @Test
    fun `an iOS app with no remote package gets no package copies setup`() {
        files("App.xcodeproj/project.pbxproj" to sampleIosPbx())
        gitRepository("https://github.com/acme/ios-app.git")
        keychainFileExists()

        assertEquals(0, init("--yes").statusCode)
        assertFalse("GIT_CONFIG_GLOBAL" in written(), written())
        assertFalse(".loop-tools/packages" in written(), written())
        assertFalse("GIT_AUTHOR_NAME" in written(), written())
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
