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
 * Tests for [XcodeFiles] and [XcodeProject.analyze]: the plan of each kind of Xcode project, synchronized folders vs classic groups, `plutil` parity on macOS, and protected paths.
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
    fun `single iOS app with unit tests and UI tests is ready with scheme and both test flags`() {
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
    fun `multiple iOS apps pick project-name match for defaultScheme, or null when none matches`() {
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
    fun `UI-tests-only and no-tests projects are distinguished accurately`() {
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
    fun `installed iOS runtimes older than deployment target produce NO_MATCHING_RUNTIME placeholder`() {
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
    fun `XcodeGen with git-ignored xcodeproj sets usesXcodeGen`() {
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
        val plan2 = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(withoutGenerated)))
        assertEquals(XcodeProject.PlaceholderReason.PROJECT_NOT_GENERATED, plan2.reason)

        // xcodegen generate finds project.yml only.
        val otherName = folder("xcodegen-yaml", "project.yaml" to "name: App\n")
        assertEquals(XcodeProject.PlaceholderReason.UNREADABLE_PROJECT, reasonOf(otherName))
    }

    @Test
    fun `Tuist with git-ignored xcodeproj produces TUIST placeholder`() {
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
    fun `Podfile with committed Pods uses workspace, ignored Pods gives PODS_NOT_COMMITTED`() {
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
    fun `remote GitHub packages need committed Package resolved and non-GitHub or SSH are refused`() {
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
    fun `macOS, tvOS, and watchOS-only projects produce NON_IOS_PLATFORM placeholder`() {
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
    fun `fastlane beside an iOS project still produces a ready plan`() {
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

    private fun ready(folder: ProjectFolder) = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(folder)))

    private fun reasonOf(
        folder: ProjectFolder,
        runtimes: List<XcodeFiles.IosVersion>? = null,
    ) = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(folder), runtimes)).reason

    /** A shared scheme that builds [targets], in this order. */
    private fun scheme(vararg targets: String): String =
        targets.joinToString("", "<Scheme><BuildAction><BuildActionEntries>", "</BuildActionEntries></BuildAction></Scheme>") {
            """<BuildActionEntry><BuildableReference BlueprintName = "$it"/></BuildActionEntry>"""
        }

    private fun workspace(content: String) = """<?xml version="1.0" encoding="UTF-8"?><Workspace version = "1.0">$content</Workspace>"""

    @Test
    fun `defaultScheme is the shared scheme of the app, since Xcode then makes none named as the target`() {
        val project = "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget, unitTestTarget))
        val schemes = "App.xcodeproj/xcshareddata/xcschemes"

        assertEquals("App-Dev", ready(folder("renamed", project, "$schemes/App-Dev.xcscheme" to scheme("App"))).defaultScheme)
        // The scheme of an extension builds the app too, and is not the scheme of the app.
        assertEquals("App", ready(folder("widget", project, "$schemes/Widget.xcscheme" to scheme("Widget", "App"))).defaultScheme)
        val two = arrayOf(project, "$schemes/App-Dev.xcscheme" to scheme("App"), "$schemes/App-Prod.xcscheme" to scheme("App"))
        assertNull(ready(folder("two-schemes", *two)).defaultScheme)
        assertEquals("App", ready(folder("three-schemes", *two, "$schemes/App.xcscheme" to scheme("App"))).defaultScheme)
        assertEquals(
            "App",
            ready(
                folder(
                    "ignored-scheme",
                    project,
                    "$schemes/Mine.xcscheme" to scheme("App"),
                    ".gitignore" to "Mine.xcscheme\n",
                ),
            ).defaultScheme,
        )
    }

    @Test
    fun `an App Clip is no second app, and a framework project takes the scheme of the framework`() {
        val clip = TargetSpec("Clip", "com.apple.product-type.application.on-demand-install-capable")
        val withClip = ready(folder("clip", "Shop.xcodeproj/project.pbxproj" to pbxproj(listOf(clip, appTarget))))
        assertEquals(listOf("App"), withClip.appTargets)
        assertEquals("App", withClip.defaultScheme)

        val kit = TargetSpec("Kit", "com.apple.product-type.framework")
        assertEquals("Kit", ready(folder("kit", "Lib.xcodeproj/project.pbxproj" to pbxproj(listOf(unitTestTarget, kit)))).defaultScheme)
    }

    @Test
    fun `a workspace gives the targets of all its projects, in nested groups too`() {
        val suite =
            ready(
                folder(
                    "nested",
                    "Suite.xcworkspace/contents.xcworkspacedata" to
                        workspace(
                            """<FileRef location = "group:Core/Core.xcodeproj"/>
                            <Group location = "group:Apps" name = "Apps"><FileRef location = "group:R&amp;D.xcodeproj"/></Group>
                            <FileRef location = "container:../Outside.xcodeproj"/>""",
                        ),
                    "Core/Core.xcodeproj/project.pbxproj" to
                        pbxproj(listOf(TargetSpec("Core", "com.apple.product-type.framework"), unitTestTarget), iosTarget = "18.0"),
                    "Apps/R&D.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget)),
                ),
            )
        assertEquals("Suite.xcworkspace", suite.containerPath)
        assertEquals(listOf("App"), suite.appTargets)
        assertEquals("App", suite.defaultScheme)
        assertTrue(suite.hasUnitTests)
        assertEquals(XcodeFiles.IosVersion(18, 0), suite.requiredIosVersion)
    }

    @Test
    fun `an unreadable project of the workspace gives a placeholder`() {
        val f =
            folder(
                "half-read",
                "App.xcworkspace/contents.xcworkspacedata" to
                    workspace("""<FileRef location = "group:App.xcodeproj"/><FileRef location = "group:Kit.xcodeproj"/>"""),
                "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget)),
                "Kit.xcodeproj/project.pbxproj" to "<<<<<<< HEAD\n",
            )
        assertEquals(XcodeProject.PlaceholderReason.UNREADABLE_PROJECT, reasonOf(f))
    }

    @Test
    fun `a workspace that git ignores or that names no project is not built`() {
        val project = "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget))
        val data = "App.xcworkspace/contents.xcworkspacedata"
        val named = data to workspace("""<FileRef location = "group:App.xcodeproj"/>""")

        assertEquals("App.xcodeproj", ready(folder("ignored-ws", project, named, ".gitignore" to "*.xcworkspace\n")).containerPath)
        assertEquals(
            "App.xcodeproj",
            ready(folder("packages-ws", project, data to workspace("""<FileRef location = "group:Kit"/>"""))).containerPath,
        )
        // The project alone does not link with the pods.
        val pods =
            folder(
                "pods-ws",
                project,
                named,
                ".gitignore" to "*.xcworkspace\n",
                "Podfile" to "",
                "Pods/Pods.xcodeproj/project.pbxproj" to "",
            )
        assertEquals(XcodeProject.PlaceholderReason.PODS_NOT_COMMITTED, reasonOf(pods))
    }

    @Test
    fun `of several projects without a workspace, the one with an iOS app is built`() {
        val f =
            folder(
                "two-projects",
                "Admin.xcodeproj/project.pbxproj" to
                    pbxproj(listOf(TargetSpec("Admin", "com.apple.product-type.application")), sdkRoot = "macosx", iosTarget = null),
                "Phone.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget)),
            )
        assertEquals("Phone.xcodeproj", ready(f).containerPath)
    }

    @Test
    fun `a project that git ignores needs XcodeGen to be in a clone`() {
        val f = folder("ignored-project", ".gitignore" to "*.xcodeproj\n", "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget)))
        assertEquals(XcodeProject.PlaceholderReason.PROJECT_NOT_IN_GIT, reasonOf(f))
    }

    @Test
    fun `an empty list of runtimes gives a placeholder for a project without a deployment target too`() {
        val f = folder("no-target", "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget), iosTarget = null))
        assertEquals(XcodeProject.PlaceholderReason.NO_MATCHING_RUNTIME, reasonOf(f, emptyList()))
        assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(f), listOf(XcodeFiles.IosVersion(17))))
    }

    @Test
    fun `only the Package resolved that xcodebuild reads counts`() {
        val project =
            "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget), packages = listOf("https://github.com/apple/swift-log.git"))
        val pins = """{"pins":[],"version":2}"""
        assertEquals(
            XcodeProject.PlaceholderReason.MISSING_PACKAGE_RESOLVED,
            reasonOf(folder("resolved-of-package", project, "Package.resolved" to pins)),
        )
        val inWorkspace =
            folder(
                "resolved-of-project",
                project,
                "App.xcworkspace/contents.xcworkspacedata" to workspace("""<FileRef location = "group:App.xcodeproj"/>"""),
                "App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved" to pins,
            )
        assertEquals(XcodeProject.PlaceholderReason.MISSING_PACKAGE_RESOLVED, reasonOf(inWorkspace))
    }

    @Test
    fun `the pins of Package resolved hold the packages that other packages need`() {
        fun pinned(
            name: String,
            pins: String,
        ) = folder(
            name,
            "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget), packages = listOf("https://github.com/acme/kit")),
            "App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved" to pins,
        )
        val kit = """{"kind":"remoteSourceControl","location":"https://github.com/acme/kit"}"""

        val all =
            ready(pinned("v2", """{"pins":[$kit,{"kind":"remoteSourceControl","location":"https://github.com/acme/dep"}],"version":2}"""))
        assertEquals(listOf("https://github.com/acme/kit", "https://github.com/acme/dep"), all.gitHubPackages)

        val refused = XcodeProject.PlaceholderReason.UNSUPPORTED_REMOTE_PACKAGE
        assertEquals(
            refused,
            reasonOf(pinned("v1", """{"object":{"pins":[{"repositoryURL":"https://gitlab.com/acme/dep"}]},"version":1}""")),
        )
        assertEquals(
            refused,
            reasonOf(pinned("registry", """{"pins":[{"identity":"acme.dep","kind":"registry","location":""}],"version":3}""")),
        )
        assertEquals(XcodeProject.PlaceholderReason.MISSING_PACKAGE_RESOLVED, reasonOf(pinned("broken", "<<<<<<< HEAD")))
    }

    @Test
    fun `the message on a refused package holds no token of its address`() {
        val url = "https://user:s3cret@example.com/acme/kit?token=s3cret"
        val f = folder("token", "App.xcodeproj/project.pbxproj" to pbxproj(listOf(appTarget), packages = listOf(url)))
        val plan = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(f)))
        assertTrue("https://example.com/acme/kit" in plan.message, plan.message)
        assertFalse("s3cret" in plan.message, plan.message)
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

        val fromKotlin = assertNotNull(XcodeFiles.parsePbxProject(projDir, { OpenStepPlist.parse(it.toFile().readText()) }))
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
                "Widget-Info.plist",
                "App/PrivacyInfo.xcprivacy",
                "Package.swift",
                "Package.resolved",
                "project.yml",
                "Project.swift",
                "Podfile",
                "Podfile.lock",
                "Pods/Target Support Files/Pods-App/Pods-App-frameworks.sh",
                "Tuist/Package.swift",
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

    @Test
    fun `xcconfig platform settings prevent a macOS project from looking like iOS`() {
        val pbx =
            """
            |// !$*UTF8*$!
            |{
            |  archiveVersion = 1;
            |  objects = {
            |    MAIN = { isa = PBXGroup; children = (CFG_REF); sourceTree = "<group>"; };
            |    CFG_REF = { isa = PBXFileReference; path = Config/MacOnly.xcconfig; sourceTree = "<group>"; };
            |    PROJ_DBG = { isa = XCBuildConfiguration; name = Debug; baseConfigurationReference = CFG_REF; buildSettings = { }; };
            |    PROJ_CL = { isa = XCConfigurationList; buildConfigurations = (PROJ_DBG); defaultConfigurationName = Debug; };
            |    T1_DBG = { isa = XCBuildConfiguration; name = Debug; buildSettings = { }; };
            |    T1_CL = { isa = XCConfigurationList; buildConfigurations = (T1_DBG); defaultConfigurationName = Debug; };
            |    T1 = { isa = PBXNativeTarget; name = MacApp; productType = "com.apple.product-type.application"; buildConfigurationList = T1_CL; };
            |    ROOT = { isa = PBXProject; mainGroup = MAIN; buildConfigurationList = PROJ_CL; targets = (T1); };
            |  };
            |  rootObject = ROOT;
            |}
            """.trimMargin()
        val f =
            folder(
                "xcconfig-mac",
                "MacApp.xcodeproj/project.pbxproj" to pbx,
                "Config/Shared.xcconfig" to "SDKROOT = macosx\nMACOSX_DEPLOYMENT_TARGET = 14.0\n",
                "Config/MacOnly.xcconfig" to "#include \"Shared.xcconfig\"\n",
            )
        val plan = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(f)))
        assertEquals(XcodeProject.PlaceholderReason.NON_IOS_PLATFORM, plan.reason)
    }

    /** A macOS-only project whose platform is set only in the `.xcconfig` that [configuration] names. */
    private fun macByXcconfig(
        configuration: String,
        groups: String,
    ): String =
        """
        |// !$*UTF8*$!
        |{
        |  archiveVersion = 1;
        |  objects = {
        |    $groups
        |    PROJ_DBG = { isa = XCBuildConfiguration; name = Debug; $configuration buildSettings = { }; };
        |    PROJ_CL = { isa = XCConfigurationList; buildConfigurations = (PROJ_DBG); defaultConfigurationName = Debug; };
        |    T1_DBG = { isa = XCBuildConfiguration; name = Debug; buildSettings = { }; };
        |    T1_CL = { isa = XCConfigurationList; buildConfigurations = (T1_DBG); defaultConfigurationName = Debug; };
        |    T1 = { isa = PBXNativeTarget; name = MacApp; productType = "com.apple.product-type.application"; buildConfigurationList = T1_CL; };
        |    ROOT = { isa = PBXProject; mainGroup = MAIN; buildConfigurationList = PROJ_CL; targets = (T1); };
        |  };
        |  rootObject = ROOT;
        |}
        """.trimMargin()

    private fun assertNotIos(folder: ProjectFolder) {
        val plan = assertIs<XcodeProject.XcodePlan.Placeholder>(XcodeProject.analyze(XcodeFiles(folder)))
        assertEquals(XcodeProject.PlaceholderReason.NON_IOS_PLATFORM, plan.reason)
    }

    @Test
    fun `an xcconfig in a synchronized folder is read through its anchor and relative path`() {
        // What Xcode 16 writes for an `.xcconfig` in a synchronized folder: no file reference, the folder and a path from it.
        val pbx =
            macByXcconfig(
                configuration = "baseConfigurationReferenceAnchor = SG; baseConfigurationReferenceRelativePath = Config/Mac.xcconfig;",
                groups =
                    """MAIN = { isa = PBXGroup; children = (SG); sourceTree = "<group>"; };
                    |    SG = { isa = PBXFileSystemSynchronizedRootGroup; path = MacApp; sourceTree = "<group>"; };
                    """.trimMargin(),
            )
        assertNotIos(
            folder(
                "xcconfig-anchor",
                "MacApp.xcodeproj/project.pbxproj" to pbx,
                "MacApp/Config/Mac.xcconfig" to "SDKROOT = macosx\n",
            ),
        )
    }

    @Test
    fun `an xcconfig above the project folder is read when it is inside the repository`() {
        val pbx =
            macByXcconfig(
                configuration = "baseConfigurationReference = CFG_REF;",
                groups =
                    """MAIN = { isa = PBXGroup; children = (CFG_REF); sourceTree = "<group>"; };
                    |    CFG_REF = { isa = PBXFileReference; path = ../Config/Mac.xcconfig; sourceTree = "<group>"; };
                    """.trimMargin(),
            )
        val workspace =
            """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<Workspace version = "1.0">
            |   <FileRef location = "group:ios/MacApp.xcodeproj"></FileRef>
            |</Workspace>
            """.trimMargin()
        assertNotIos(
            folder(
                "xcconfig-above",
                "MacApp.xcworkspace/contents.xcworkspacedata" to workspace,
                "ios/MacApp.xcodeproj/project.pbxproj" to pbx,
                "Config/Mac.xcconfig" to "SDKROOT = macosx\n",
            ),
        )
    }

    @Test
    fun `an xcconfig is not read outside the repository, by its path or through a linked folder`() {
        val outside = root.resolve("outside").createDirectories()
        outside.resolve("Mac.xcconfig").writeText("SDKROOT = macosx\n")

        fun pbx(path: String) =
            macByXcconfig(
                configuration = "baseConfigurationReference = CFG_REF;",
                groups =
                    """MAIN = { isa = PBXGroup; children = (CFG_REF); sourceTree = "<group>"; };
                    |    CFG_REF = { isa = PBXFileReference; path = $path; sourceTree = "<group>"; };
                    """.trimMargin(),
            )

        // With no setting read, the app target counts as iOS, the default of Xcode.
        val byPath = folder("xcconfig-path-out", "MacApp.xcodeproj/project.pbxproj" to pbx("../outside/Mac.xcconfig"))
        assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(byPath)))

        val byLink = folder("xcconfig-link-out", "MacApp.xcodeproj/project.pbxproj" to pbx("Config/Mac.xcconfig"))
        Files.createSymbolicLink(byLink.path.resolve("Config"), outside)
        assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(byLink)))

        // The same file inside the repository is read: the two cases above differ only by where the file is.
        val inside =
            folder(
                "xcconfig-inside",
                "MacApp.xcodeproj/project.pbxproj" to pbx("Config/Mac.xcconfig"),
                "Config/Mac.xcconfig" to "SDKROOT = macosx\n",
            )
        assertNotIos(inside)
    }

    @Test
    fun `xcconfig supplies iOS deployment target when omitted from inline buildSettings`() {
        val pbx =
            """
            |// !$*UTF8*$!
            |{
            |  archiveVersion = 1;
            |  objects = {
            |    MAIN = { isa = PBXGroup; children = (CFG_REF); sourceTree = "<group>"; };
            |    CFG_REF = { isa = PBXFileReference; path = Base.xcconfig; sourceTree = "<group>"; };
            |    PROJ_DBG = { isa = XCBuildConfiguration; name = Debug; baseConfigurationReference = CFG_REF; buildSettings = { }; };
            |    PROJ_CL = { isa = XCConfigurationList; buildConfigurations = (PROJ_DBG); defaultConfigurationName = Debug; };
            |    T1_DBG = { isa = XCBuildConfiguration; name = Debug; buildSettings = { }; };
            |    T1_CL = { isa = XCConfigurationList; buildConfigurations = (T1_DBG); defaultConfigurationName = Debug; };
            |    T1 = { isa = PBXNativeTarget; name = IosApp; productType = "com.apple.product-type.application"; buildConfigurationList = T1_CL; };
            |    ROOT = { isa = PBXProject; mainGroup = MAIN; buildConfigurationList = PROJ_CL; targets = (T1); };
            |  };
            |  rootObject = ROOT;
            |}
            """.trimMargin()
        val f =
            folder(
                "xcconfig-ios",
                "IosApp.xcodeproj/project.pbxproj" to pbx,
                "Base.xcconfig" to "// comment\nSDKROOT = iphoneos\nIPHONEOS_DEPLOYMENT_TARGET = 18.2\n",
            )
        val plan = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(f)))
        assertEquals(XcodeFiles.IosVersion(18, 2), plan.requiredIosVersion)
    }

    @Test
    fun `shared scheme testables control whether unit and UI tests are enabled`() {
        val pbx = pbxproj(listOf(appTarget, unitTestTarget, uiTestTarget))
        val schemeUnitOnly =
            """
            |<Scheme LastUpgradeVersion="1600" version="1.7">
            |  <BuildAction><BuildActionEntries>
            |    <BuildActionEntry><BuildableReference BlueprintName="App" /></BuildActionEntry>
            |  </BuildActionEntries></BuildAction>
            |  <TestAction>
            |    <Testables>
            |      <TestableReference skipped="NO"><BuildableReference BlueprintName="AppTests" /></TestableReference>
            |      <TestableReference skipped="YES"><BuildableReference BlueprintName="AppUITests" /></TestableReference>
            |    </Testables>
            |  </TestAction>
            |</Scheme>
            """.trimMargin()
        val unitOnlyFolder =
            folder(
                "scheme-unit-only",
                "App.xcodeproj/project.pbxproj" to pbx,
                "App.xcodeproj/xcshareddata/xcschemes/App.xcscheme" to schemeUnitOnly,
            )
        val unitOnlyPlan = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(unitOnlyFolder)))
        assertTrue(unitOnlyPlan.hasUnitTests)
        assertFalse(unitOnlyPlan.hasUiTests)
        assertFalse(unitOnlyPlan.schemeExcludesTests)

        val schemeNoTests =
            """
            |<Scheme LastUpgradeVersion="1600" version="1.7">
            |  <BuildAction><BuildActionEntries>
            |    <BuildActionEntry><BuildableReference BlueprintName="App" /></BuildActionEntry>
            |  </BuildActionEntries></BuildAction>
            |  <TestAction><Testables></Testables></TestAction>
            |</Scheme>
            """.trimMargin()
        val noTestsFolder =
            folder(
                "scheme-no-tests",
                "App.xcodeproj/project.pbxproj" to pbx,
                "App.xcodeproj/xcshareddata/xcschemes/App.xcscheme" to schemeNoTests,
            )
        val noTestsPlan = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(noTestsFolder)))
        assertFalse(noTestsPlan.hasUnitTests)
        assertFalse(noTestsPlan.hasUiTests)
        assertTrue(noTestsPlan.schemeExcludesTests)
        assertTrue(noTestsPlan.buildOnly)

        val schemeTestPlan =
            """
            |<Scheme LastUpgradeVersion="1600" version="1.7">
            |  <BuildAction><BuildActionEntries>
            |    <BuildActionEntry><BuildableReference BlueprintName="App" /></BuildActionEntry>
            |  </BuildActionEntries></BuildAction>
            |  <TestAction><TestPlans><TestPlanReference reference="container:App.xctestplan" default="YES" /></TestPlans></TestAction>
            |</Scheme>
            """.trimMargin()
        val testPlanFolder =
            folder(
                "scheme-test-plan",
                "App.xcodeproj/project.pbxproj" to pbx,
                "App.xcodeproj/xcshareddata/xcschemes/App.xcscheme" to schemeTestPlan,
            )
        val testPlanResult = assertIs<XcodeProject.XcodePlan.Ready>(XcodeProject.analyze(XcodeFiles(testPlanFolder)))
        assertTrue(testPlanResult.hasUnitTests)
        assertTrue(testPlanResult.hasUiTests)
    }

    @Test
    fun `parseRuntimesJson returns available iOS runtimes only`() {
        val json =
            """
            |{
            |  "runtimes": [
            |    {"platform": "iOS", "version": "18.4", "isAvailable": true, "identifier": "com.apple.CoreSimulator.SimRuntime.iOS-18-4"},
            |    {"platform": "iOS", "version": "26.5", "isAvailable": false, "identifier": "com.apple.CoreSimulator.SimRuntime.iOS-26-5"},
            |    {"platform": "tvOS", "version": "18.4", "isAvailable": true, "identifier": "com.apple.CoreSimulator.SimRuntime.tvOS-18-4"}
            |  ]
            |}
            """.trimMargin()
        assertEquals(listOf(XcodeFiles.IosVersion(18, 4)), XcodeFiles.parseRuntimesJson(json))
    }
}
