package loop.cli.starter

import loop.cli.Host
import loop.core.verify.ProtectedPaths
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for [XcodeFiles] and [XcodeProject.analyze] covering every row of the Xcode project decision table,
 * synchronized folder references vs classic groups, `plutil` parity on macOS, and protected paths.
 *
 * No test invokes `xcodebuild`.
 */
internal class XcodeFilesTest {
    @TempDir
    lateinit var root: Path

    private fun folder(
        name: String,
        vararg files: Pair<String, String>,
    ): ProjectFolder {
        val dir = root.resolve(name).createDirectories()
        for ((relative, content) in files) {
            val file = dir.resolve(relative)
            file.parent.createDirectories()
            file.writeText(content)
        }
        val host = Host(env = mapOf("HOME" to root.resolve("home").createDirectories().toString()), null, "/unused")
        return ProjectFolder(dir, host) { null }
    }

    /** Generates a realistic OpenStep ASCII `project.pbxproj` fixture. */
    private fun pbxproj(
        targets: List<TargetSpec>,
        packages: List<String> = emptyList(),
        sdkRoot: String = "iphoneos",
        supportedPlatforms: String? = null,
        iosTarget: String? = "17.0",
        macosTarget: String? = null,
        syncGroups: List<String> = emptyList(),
        folderRefs: List<String> = emptyList(),
        classicGroups: List<String> = listOf("Sources"),
    ): String {
        val objects = mutableListOf<String>()
        val targetIds = mutableListOf<String>()
        targets.forEachIndexed { idx, t ->
            val id = "T${idx + 1}0000000000000000000001"
            val cfgListId = "CL${idx + 1}000000000000000000001"
            val cfgId = "CF${idx + 1}000000000000000000001"
            targetIds += id
            val settings =
                buildList {
                    t.sdkRoot?.let { add("SDKROOT = $it;") }
                    t.supportedPlatforms?.let { add("""SUPPORTED_PLATFORMS = "$it";""") }
                    t.iosTarget?.let { add("IPHONEOS_DEPLOYMENT_TARGET = $it;") }
                    t.macosTarget?.let { add("MACOSX_DEPLOYMENT_TARGET = $it;") }
                }.joinToString("\n\t\t\t\t")
            objects +=
                """
                |		$id /* ${t.name} */ = {
                |			isa = PBXNativeTarget;
                |			buildConfigurationList = $cfgListId;
                |			name = "${t.name}";
                |			productType = "${t.productType}";
                |		};
                |		$cfgListId = {
                |			isa = XCConfigurationList;
                |			buildConfigurations = ( $cfgId );
                |			defaultConfigurationName = Release;
                |		};
                |		$cfgId /* Debug */ = {
                |			isa = XCBuildConfiguration;
                |			buildSettings = {
                |				$settings
                |			};
                |			name = Debug;
                |		};
                """.trimMargin()
        }

        val pkgIds = mutableListOf<String>()
        packages.forEachIndexed { idx, url ->
            val id = "PK${idx + 1}000000000000000000001"
            pkgIds += id
            objects +=
                """
                |		$id = {
                |			isa = XCRemoteSwiftPackageReference;
                |			repositoryURL = "$url";
                |		};
                """.trimMargin()
        }

        syncGroups.forEachIndexed { idx, path ->
            objects +=
                """
                |		SG${idx + 1}000000000000000000001 = {
                |			isa = PBXFileSystemSynchronizedRootGroup;
                |			path = "$path";
                |			sourceTree = "<group>";
                |		};
                """.trimMargin()
        }

        folderRefs.forEachIndexed { idx, path ->
            objects +=
                """
                |		FR${idx + 1}000000000000000000001 = {
                |			isa = PBXFileReference;
                |			lastKnownFileType = folder;
                |			path = "$path";
                |			sourceTree = "<group>";
                |		};
                """.trimMargin()
        }

        classicGroups.forEachIndexed { idx, path ->
            objects +=
                """
                |		GR${idx + 1}000000000000000000001 = {
                |			isa = PBXGroup;
                |			path = "$path";
                |			sourceTree = "<group>";
                |		};
                """.trimMargin()
        }

        val projSettings =
            buildList {
                add("SDKROOT = $sdkRoot;")
                supportedPlatforms?.let { add("""SUPPORTED_PLATFORMS = "$it";""") }
                iosTarget?.let { add("IPHONEOS_DEPLOYMENT_TARGET = $it;") }
                macosTarget?.let { add("MACOSX_DEPLOYMENT_TARGET = $it;") }
            }.joinToString("\n\t\t\t\t")

        return """
            |// !${'$'}*UTF8*${'$'}!
            |{
            |	archiveVersion = 1;
            |	objectVersion = 77;
            |	objects = {
            |		MG0000000000000000000001 = {
            |			isa = PBXGroup;
            |			children = ( );
            |			sourceTree = "<group>";
            |		};
            |		PCL000000000000000000001 = {
            |			isa = XCConfigurationList;
            |			buildConfigurations = ( PCF000000000000000000001 );
            |			defaultConfigurationName = Release;
            |		};
            |		PCF000000000000000000001 /* Debug */ = {
            |			isa = XCBuildConfiguration;
            |			buildSettings = {
            |				$projSettings
            |			};
            |			name = Debug;
            |		};
            |		PROJ00000000000000000001 /* Project object */ = {
            |			isa = PBXProject;
            |			buildConfigurationList = PCL000000000000000000001;
            |			mainGroup = MG0000000000000000000001;
            |			packageReferences = ( ${pkgIds.joinToString(", ")} );
            |			targets = ( ${targetIds.joinToString(", ")} );
            |		};
            |${objects.joinToString("\n")}
            |	};
            |	rootObject = PROJ00000000000000000001;
            |}
            |
            """.trimMargin()
    }

    private data class TargetSpec(
        val name: String,
        val productType: String,
        val sdkRoot: String? = null,
        val supportedPlatforms: String? = null,
        val iosTarget: String? = null,
        val macosTarget: String? = null,
    )

    private val appTarget = TargetSpec("App", "com.apple.product-type.application")
    private val unitTestTarget = TargetSpec("AppTests", "com.apple.product-type.bundle.unit-test")
    private val uiTestTarget = TargetSpec("AppUITests", "com.apple.product-type.bundle.ui-testing")

    @Test
    fun `row 1 - single iOS app with unit tests and UI tests is ready with scheme and both test flags`() {
        val f =
            folder(
                "single-app",
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget, unitTestTarget, uiTestTarget)),
                "App.xcodeproj/xcshareddata/xcschemes/App.xcscheme" to "<Scheme/>",
            )

        val plan = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(f)))
        assertEquals("App.xcodeproj", plan.containerPath)
        assertFalse(plan.isWorkspace)
        assertEquals("App", plan.defaultScheme)
        assertEquals(listOf("App"), plan.appTargets)
        assertEquals(listOf("App"), plan.sharedSchemes)
        assertTrue(plan.hasUnitTests)
        assertTrue(plan.hasUiTests)
        assertFalse(plan.buildOnly)
        assertEquals(XcodeFiles.IosVersion(17, 0), plan.requiredIosVersion)
    }

    @Test
    fun `row 2 - multiple iOS apps pick project-name match for defaultScheme, or null when none matches`() {
        val twoMatching =
            folder(
                "two-apps-match",
                "App.xcodeproj/project.pbxproj" to
                    pbxproj(
                        listOf(
                            TargetSpec("App", "com.apple.product-type.application"),
                            TargetSpec("AdminApp", "com.apple.product-type.application"),
                            unitTestTarget,
                        ),
                    ),
            )
        val matchPlan = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(twoMatching)))
        assertEquals(listOf("AdminApp", "App"), matchPlan.appTargets)
        assertEquals("App", matchPlan.defaultScheme)

        val twoAmbiguous =
            folder(
                "two-apps-ambiguous",
                "Suite.xcodeproj/project.pbxproj" to
                    pbxproj(
                        listOf(
                            TargetSpec("Alpha", "com.apple.product-type.application"),
                            TargetSpec("Beta", "com.apple.product-type.application"),
                            unitTestTarget,
                        ),
                    ),
            )
        val ambigPlan = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(twoAmbiguous)))
        assertEquals(listOf("Alpha", "Beta"), ambigPlan.appTargets)
        assertNull(ambigPlan.defaultScheme)
    }

    @Test
    fun `row 3 - UI-tests-only and no-tests projects are distinguished accurately`() {
        val uiOnly =
            folder(
                "ui-only",
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget, uiTestTarget)),
            )
        val uiPlan = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(uiOnly)))
        assertFalse(uiPlan.hasUnitTests)
        assertTrue(uiPlan.hasUiTests)
        assertFalse(uiPlan.buildOnly)

        val noTests =
            folder(
                "no-tests",
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget)),
            )
        val noTestPlan = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(noTests)))
        assertFalse(noTestPlan.hasUnitTests)
        assertFalse(noTestPlan.hasUiTests)
        assertTrue(noTestPlan.buildOnly)
    }

    @Test
    fun `row 4 - installed iOS runtimes older than deployment target produce NO_MATCHING_RUNTIME placeholder`() {
        val f =
            folder(
                "needs-ios-27",
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget, unitTestTarget), iosTarget = "27.0"),
            )

        val tooOld =
            assertIs<XcodeProject.XcodePlan.Placeholder>(
                XcodeProject.analyze(XcodeFiles(f), installedIosRuntimes = listOf(XcodeFiles.IosVersion(26, 5))),
            )
        assertEquals(XcodeProject.PlaceholderReason.NO_MATCHING_RUNTIME, tooOld.reason)

        val ok =
            assertIs<XcodeProject.XcodePlan.Ready>(
                XcodeProject.analyze(
                    XcodeFiles(f),
                    installedIosRuntimes = listOf(XcodeFiles.IosVersion(26, 5), XcodeFiles.IosVersion(27, 0)),
                ),
            )
        assertEquals(XcodeFiles.IosVersion(27, 0), ok.requiredIosVersion)
    }

    @Test
    fun `row 5 - XcodeGen with git-ignored xcodeproj sets usesXcodeGen`() {
        val withGenerated =
            folder(
                "xcodegen-generated",
                ".gitignore" to "*.xcodeproj/\n",
                "project.yml" to "name: App\n",
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget, unitTestTarget)),
            )
        val plan1 = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(withGenerated)))
        assertTrue(plan1.usesXcodeGen)
        assertTrue(plan1.hasUnitTests)

        val withoutGenerated =
            folder(
                "xcodegen-unbuilt",
                ".gitignore" to "*.xcodeproj\n",
                "project.yml" to "name: App\n",
            )
        val plan2 = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(withoutGenerated)))
        assertTrue(plan2.usesXcodeGen)
        assertTrue(plan2.buildOnly)
    }

    @Test
    fun `row 6 - Tuist with git-ignored xcodeproj produces TUIST placeholder`() {
        val f =
            folder(
                "tuist-app",
                ".gitignore" to "*.xcodeproj\n*.xcworkspace\n",
                "Project.swift" to "import ProjectDescription\n",
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget, unitTestTarget)),
            )

        val plan = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(f)))
        assertEquals(XcodeProject.PlaceholderReason.TUIST, plan.reason)
    }

    @Test
    fun `rows 7 and 8 - Podfile with committed Pods uses workspace, ignored Pods gives PODS_NOT_COMMITTED`() {
        val wsData =
            """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<Workspace version = "1.0">
            |   <FileRef location = "group:App.xcodeproj"></FileRef>
            |   <FileRef location = "group:Pods/Pods.xcodeproj"></FileRef>
            |</Workspace>
            """.trimMargin()

        val committed =
            folder(
                "pods-committed",
                "Podfile" to "platform :ios, '17.0'\n",
                "Pods/Pods.xcodeproj/project.pbxproj" to pbxproj(emptyList()),
                "App.xcworkspace/contents.xcworkspacedata" to wsData,
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget, unitTestTarget)),
            )
        val ready = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(committed)))
        assertTrue(ready.isWorkspace)
        assertEquals("App.xcworkspace", ready.containerPath)

        val ignored =
            folder(
                "pods-ignored",
                ".gitignore" to "Pods/\n",
                "Podfile" to "platform :ios, '17.0'\n",
                "Pods/Pods.xcodeproj/project.pbxproj" to pbxproj(emptyList()),
                "App.xcworkspace/contents.xcworkspacedata" to wsData,
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget, unitTestTarget)),
            )
        val placeholder = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(ignored)))
        assertEquals(XcodeProject.PlaceholderReason.PODS_NOT_COMMITTED, placeholder.reason)
    }

    @Test
    fun `rows 9 and 10 - remote GitHub packages need committed Package resolved and non-GitHub or SSH are refused`() {
        val missingResolved =
            folder(
                "missing-resolved",
                "App.xcodeproj/project.pbxproj" to
                    pbxproj(
                        listOf(appTarget, unitTestTarget),
                        packages = listOf("https://github.com/apple/swift-log.git"),
                    ),
            )
        val p1 = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(missingResolved)))
        assertEquals(XcodeProject.PlaceholderReason.MISSING_PACKAGE_RESOLVED, p1.reason)

        val withResolved =
            folder(
                "with-resolved",
                "App.xcodeproj/project.pbxproj" to
                    pbxproj(
                        listOf(appTarget, unitTestTarget),
                        packages = listOf("https://github.com/apple/swift-log.git"),
                    ),
                "App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved" to """{"pins":[],"version":2}""",
            )
        val ready = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(withResolved)))
        assertEquals(listOf("https://github.com/apple/swift-log.git"), ready.gitHubPackages)

        val sshPkg =
            folder(
                "ssh-pkg",
                "App.xcodeproj/project.pbxproj" to
                    pbxproj(
                        listOf(appTarget, unitTestTarget),
                        packages = listOf("git@github.com:acme/private.git"),
                    ),
                "App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved" to """{"pins":[],"version":2}""",
            )
        val p2 = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(sshPkg)))
        assertEquals(XcodeProject.PlaceholderReason.UNSUPPORTED_REMOTE_PACKAGE, p2.reason)

        val otherHost =
            folder(
                "gitlab-pkg",
                "App.xcodeproj/project.pbxproj" to
                    pbxproj(
                        listOf(appTarget, unitTestTarget),
                        packages = listOf("https://gitlab.com/acme/kit.git"),
                    ),
                "App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved" to """{"pins":[],"version":2}""",
            )
        val p3 = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(otherHost)))
        assertEquals(XcodeProject.PlaceholderReason.UNSUPPORTED_REMOTE_PACKAGE, p3.reason)
    }

    @Test
    fun `row 11 - macOS, tvOS, and watchOS-only projects produce NON_IOS_PLATFORM placeholder`() {
        for (sdk in listOf("macosx", "appletvos", "watchos")) {
            val f =
                folder(
                    "only-$sdk",
                    "App.xcodeproj/project.pbxproj" to
                        pbxproj(
                            listOf(appTarget, unitTestTarget),
                            sdkRoot = sdk,
                            iosTarget = null,
                            macosTarget = if (sdk == "macosx") "15.0" else null,
                        ),
                )
            val plan = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(f)))
            assertEquals(XcodeProject.PlaceholderReason.NON_IOS_PLATFORM, plan.reason, sdk)
        }
    }

    @Test
    fun `row 12 - fastlane beside an iOS project still produces a ready plan`() {
        val f =
            folder(
                "with-fastlane",
                "fastlane/Fastfile" to "lane :test do\nend\n",
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget, unitTestTarget)),
            )
        val files = XcodeFiles(f)
        assertTrue(files.hasFastlane)
        assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(files))
    }

    @Test
    fun `synchronized folder references, classic folder references, and classic groups are told apart`() {
        val f =
            folder(
                "groups-and-folders",
                "App.xcodeproj/project.pbxproj" to
                    pbxproj(
                        listOf(appTarget, unitTestTarget),
                        syncGroups = listOf("App", "AppTests"),
                        folderRefs = listOf("Resources"),
                        classicGroups = listOf("LegacySources", "Support"),
                    ),
            )
        val parsed = assertNotNull(XcodeFiles(f).parsedProject)
        assertEquals(listOf("App", "AppTests"), parsed.synchronizedGroups)
        assertEquals(listOf("Resources"), parsed.folderReferences)
        assertEquals(listOf("LegacySources", "Support"), parsed.groups)
        assertTrue(parsed.hasSynchronizedFolders)

        val classicOnly =
            folder(
                "classic-only",
                "App.xcodeproj/project.pbxproj" to
                    pbxproj(
                        listOf(appTarget, unitTestTarget),
                        syncGroups = emptyList(),
                        folderRefs = emptyList(),
                        classicGroups = listOf("App"),
                    ),
            )
        val classicParsed = assertNotNull(XcodeFiles(classicOnly).parsedProject)
        assertEquals(emptyList(), classicParsed.synchronizedGroups)
        assertEquals(listOf("App"), classicParsed.groups)
        assertFalse(classicParsed.hasSynchronizedFolders)
    }

    @Test
    fun `OpenStepPlist and macOS plutil parse the same project identically`() {
        val content =
            pbxproj(
                listOf(appTarget, unitTestTarget, uiTestTarget),
                packages = listOf("https://github.com/apple/swift-log.git"),
                syncGroups = listOf("App"),
                folderRefs = listOf("StaticAssets"),
                classicGroups = listOf("Helpers"),
            )
        val f = folder("parity", "App.xcodeproj/project.pbxproj" to content)
        val projDir = f.path.resolve("App.xcodeproj")

        val fromKotlin = assertNotNull(XcodeFiles.parsePbxProject(projDir) { OpenStepPlist.parse(it.toFile().readText()) })
        if (Files.isExecutable(Path.of("/usr/bin/plutil"))) {
            val fromPlutil = assertNotNull(XcodeFiles.parsePbxProject(projDir, XcodeFiles::plutilToJson))
            assertEquals(fromPlutil, fromKotlin)
        }
    }

    @Test
    fun `XcodeProject PROTECTED covers all iOS build, signing, package, and fastlane files`() {
        val matcher = ProtectedPaths(XcodeProject.PROTECTED, ignoreCase = true)
        val mustMatch =
            listOf(
                "App.xcodeproj/project.pbxproj",
                "App.xcworkspace/contents.xcworkspacedata",
                "App/App.xctestplan",
                "Config/Release.xcconfig",
                "App/App.entitlements",
                "App/Info.plist",
                "App/PrivacyInfo.xcprivacy",
                "Package.swift",
                "Package.resolved",
                "project.yml",
                "Project.swift",
                "Podfile",
                "Podfile.lock",
                "Cartfile",
                "Cartfile.resolved",
                "fastlane/Fastfile",
            )
        for (path in mustMatch) {
            assertNotNull(matcher.match(path), "expected protected: $path")
        }
        assertNull(matcher.match("App/ContentView.swift"))
        assertNull(matcher.match("AppTests/ContentViewTests.swift"))
    }
}
