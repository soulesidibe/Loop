package loop.cli.starter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Pure-file facts read from an Xcode project or workspace without ever invoking `xcodebuild`.
 *
 * On macOS, `project.pbxproj` is converted to JSON through `/usr/bin/plutil -convert json -o -` (~10 ms, no network,
 * no DerivedData writes). When `plutil` is absent (such as on Linux), [OpenStepPlist] parses OpenStep ASCII
 * `.pbxproj` files directly in Kotlin.
 */
internal class XcodeFiles(
    val folder: ProjectFolder,
    private val plistToJson: (Path) -> JsonObject? = ::defaultReadPlist,
) {
    /** A semantic iOS deployment version such as 17.0 or 26.5. */
    data class IosVersion(
        val major: Int,
        val minor: Int = 0,
    ) : Comparable<IosVersion> {
        override fun compareTo(other: IosVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor })

        override fun toString(): String = "$major.$minor"

        companion object {
            private val PATTERN = Regex("""^(\d+)(?:\.(\d+))?(?:\.\d+)?$""")

            fun parse(raw: String?): IosVersion? {
                val match = PATTERN.matchEntire(raw?.trim().orEmpty()) ?: return null
                val major = match.groupValues[1].toIntOrNull() ?: return null
                val minor = match.groupValues[2].toIntOrNull() ?: 0
                return IosVersion(major, minor)
            }
        }
    }

    /** Classification of a `PBXNativeTarget` by its `productType`. */
    enum class TargetKind {
        APP,
        UNIT_TEST,
        UI_TEST,
        FRAMEWORK,
        EXTENSION,
        OTHER,
    }

    /** One native target parsed from `project.pbxproj`. */
    data class Target(
        val name: String,
        val productType: String?,
        val kind: TargetKind,
        val supportsIos: Boolean,
        val iosDeploymentTarget: IosVersion?,
    )

    /** One remote Swift package referenced by `XCRemoteSwiftPackageReference`. */
    data class RemotePackage(
        val url: String,
        val isPublicGitHub: Boolean,
    )

    /** Parsed contents of one `project.pbxproj`. */
    data class PbxProject(
        val path: Path,
        val name: String,
        val targets: List<Target>,
        val remotePackages: List<RemotePackage>,
        /** Xcode 16+ file-system synchronized root groups (`PBXFileSystemSynchronizedRootGroup`). */
        val synchronizedGroups: List<String>,
        /** Classic Xcode folder references (`PBXFileReference` with `folder` type). */
        val folderReferences: List<String>,
        /** Classic Xcode groups (`PBXGroup`), where adding a source file edits `project.pbxproj`. */
        val groups: List<String>,
    ) {
        val iosTargets: List<Target> get() = targets.filter { it.supportsIos }
        val iosAppTargets: List<Target> get() = iosTargets.filter { it.kind == TargetKind.APP }
        val iosUnitTestTargets: List<Target> get() = iosTargets.filter { it.kind == TargetKind.UNIT_TEST }
        val iosUiTestTargets: List<Target> get() = iosTargets.filter { it.kind == TargetKind.UI_TEST }

        /** True when the project has an Xcode 16+ synchronized folder. A classic folder reference is none. */
        val hasSynchronizedFolders: Boolean get() = synchronizedGroups.isNotEmpty()
    }

    /** One shared `.xcscheme`: its name, main target, and what its `<TestAction>` runs. */
    private data class SharedScheme(
        val name: String,
        val target: String?,
        val hasTestAction: Boolean = false,
        val hasTestPlans: Boolean = false,
        val enabledTestTargets: Set<String> = emptySet(),
    )

    /** The `.xcodeproj` bundles of each top-level `.xcworkspace` that a clone holds, by its path, sorted by name. */
    private val projectsOfWorkspaces: Map<Path, List<Path>> =
        folder.names
            .filter { it.endsWith(XCWORKSPACE) }
            .sorted()
            .map { folder.path.resolve(it) }
            .filter { it.isDirectory() && folder.inClone(it.resolve(WORKSPACE_DATA)) }
            .associateWith { workspace ->
                parseWorkspaceProjects(workspace)
                    .map { folder.path.resolve(it).normalize() }
                    .filter { it.startsWith(folder.path) && it != folder.path.resolve(PODS_PROJECT) && it.isDirectory() }
                    .distinct()
            }

    /** Top-level `.xcodeproj` bundles at the root, sorted by name. */
    val projects: List<Path> =
        folder.names
            .filter { it.endsWith(XCODEPROJ) }
            .sorted()
            .map { folder.path.resolve(it) }
            .filter { it.isDirectory() }

    /** `xcodegen generate` reads `project.yml` only, not `project.yaml`. */
    val hasXcodeGen: Boolean = "project.yml" in folder.names
    val hasTuist: Boolean = "Project.swift" in folder.names || "Workspace.swift" in folder.names || "Tuist" in folder.names
    val hasPodfile: Boolean = "Podfile" in folder.names
    val podsInClone: Boolean = "Pods" in folder.names && folder.inClone(folder.path.resolve(PODS_PROJECT))
    val hasFastlane: Boolean = "fastlane" in folder.names || "Fastfile" in folder.names

    /** True when the folder looks like an Xcode project, one that XcodeGen or Tuist has not made yet included. */
    val isXcodeProject: Boolean = projects.isNotEmpty() || folder.names.any { it.endsWith(XCWORKSPACE) } || hasXcodeGen || hasTuist

    /**
     * The top-level `.xcworkspace` to build, or null for none. It names an Xcode project of this folder: one that holds
     * only packages builds no app. A workspace named as a project at the top comes first, then the first by name.
     */
    val primaryWorkspace: Path? by lazy {
        val projectBasenames = projects.map { it.name.removeSuffix(XCODEPROJ) }.toSet()
        val usable = projectsOfWorkspaces.filterValues { it.isNotEmpty() }.keys
        usable.firstOrNull { it.name.removeSuffix(XCWORKSPACE) in projectBasenames } ?: usable.firstOrNull()
    }

    /** The projects of [primaryWorkspace] without that of CocoaPods, or those at the top when there is no workspace. */
    val workspaceProjects: List<Path> by lazy { primaryWorkspace?.let(projectsOfWorkspaces::getValue) ?: projects }

    /** The main `.xcodeproj`: the one named as the workspace, else the first with an iOS app, else the first. */
    val primaryProject: Path? by lazy {
        val wsName = primaryWorkspace?.name?.removeSuffix(XCWORKSPACE)
        workspaceProjects.firstOrNull { it.name.removeSuffix(XCODEPROJ) == wsName }
            ?: workspaceProjects.firstOrNull { parsed[it]?.iosAppTargets?.isNotEmpty() == true }
            ?: workspaceProjects.firstOrNull()
    }

    /** The projects that `xcodebuild` opens: all those of [primaryWorkspace], or [primaryProject] alone. */
    private val openedProjects: List<Path> by lazy {
        if (primaryWorkspace != null) workspaceProjects else listOfNotNull(primaryProject)
    }

    /** True when there is no `.xcodeproj`, or `.gitignore` names one that `xcodebuild` opens, so that a clone lacks it. */
    val projectIgnored: Boolean by lazy {
        openedProjects.isEmpty() || openedProjects.any { !folder.inClone(it.resolve("project.pbxproj")) }
    }

    private val schemes: List<SharedScheme> by lazy {
        (listOfNotNull(primaryWorkspace) + openedProjects)
            .flatMap { bundle ->
                runCatching { bundle.resolve("xcshareddata/xcschemes").listDirectoryEntries("*.xcscheme") }.getOrDefault(emptyList())
            }
            // The generator that makes an ignored project makes its schemes too.
            .filter { it.isRegularFile() && (projectIgnored || folder.inClone(it)) }
            .map { file ->
                val info = parseScheme(file)
                SharedScheme(
                    name = file.name.removeSuffix(".xcscheme"),
                    target = info.target,
                    hasTestAction = info.hasTestAction,
                    hasTestPlans = info.hasTestPlans,
                    enabledTestTargets = info.enabledTestTargets,
                )
            }.distinct()
            .sortedBy { it.name }
    }

    /** Shared `.xcscheme` names of [primaryWorkspace] and the projects it opens, sorted, each once. */
    val sharedSchemes: List<String> by lazy { schemes.map { it.name }.distinct() }

    /**
     * The scheme of the app or framework [target], or null when several shared ones are for it and none has its name.
     * Xcode makes a scheme named as the target only when no shared scheme is for that target.
     */
    fun schemeOf(target: String): String? {
        val shared = schemes.filter { it.target == target }.map { it.name }.distinct()
        return if (shared.isEmpty() || target in shared) target else shared.singleOrNull()
    }

    /**
     * Whether [schemeName] runs at least one target of [targets], or uses a `.xctestplan`.
     * When no shared `.xcscheme` exists for [schemeName], returns true if [targets] is non-empty (Xcode's automatic
     * scheme runs the target's tests).
     */
    fun schemeRunsAny(
        schemeName: String?,
        targets: Collection<String>,
    ): Boolean {
        if (targets.isEmpty()) return false
        val matching = schemeName?.let { name -> schemes.filter { it.name == name && it.hasTestAction } }.orEmpty()
        if (matching.isEmpty()) return true
        val targetSet = targets.toSet()
        return matching.any { it.hasTestPlans || it.enabledTestTargets.any { name -> name in targetSet } }
    }

    /** True when a shared `.xcscheme` file with a `<TestAction>` exists on disk for [schemeName]. */
    fun hasSharedScheme(schemeName: String?): Boolean = schemeName != null && schemes.any { it.name == schemeName && it.hasTestAction }

    /**
     * The `Package.resolved` that `xcodebuild` reads, when a clone holds it: that of the workspace it opens, or of the one
     * inside the project. That of a `Package.swift` at the top, or of a project inside a workspace, does not count.
     */
    private val packageResolved: Path? by lazy {
        val workspace = primaryWorkspace ?: primaryProject?.resolve("project.xcworkspace")
        workspace
            ?.resolve("xcshareddata/swiftpm/Package.resolved")
            ?.takeIf { it.isRegularFile() && folder.inClone(it) }
    }

    /** The packages that `Package.resolved` pins, those that other packages need included, or null without a readable one. */
    val pinnedPackages: List<RemotePackage>? by lazy { packageResolved?.let { parsePins(it.projectText()) } }

    private val parsed: Map<Path, PbxProject?> by lazy {
        workspaceProjects.associateWith { parsePbxProject(it, plistToJson, boundary = folder.path) }
    }

    /** Parsed `project.pbxproj` of [primaryProject], or null when absent or unreadable. */
    val parsedProject: PbxProject? by lazy { primaryProject?.let { parsed[it] } }

    /** Every project that `xcodebuild` opens, or null when there is none or one cannot be read. */
    val parsedProjects: List<PbxProject>? by lazy {
        openedProjects.map { parsed[it] ?: return@lazy null }.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val XCODEPROJ = ".xcodeproj"
        const val XCWORKSPACE = ".xcworkspace"
        private const val MAX_PLIST_BYTES = 16L * 1024 * 1024
        private const val PLUTIL_TIMEOUT_SECONDS = 5L
        private val PLUTIL = Path.of("/usr/bin/plutil")
        private const val WORKSPACE_DATA = "contents.xcworkspacedata"
        private const val PODS_PROJECT = "Pods/Pods.xcodeproj"

        private const val PRODUCT_APP = "com.apple.product-type.application"
        private const val PRODUCT_APP_CLIP = "com.apple.product-type.application.on-demand-install-capable"
        private const val PRODUCT_UNIT_TEST = "com.apple.product-type.bundle.unit-test"
        private const val PRODUCT_UI_TEST = "com.apple.product-type.bundle.ui-testing"
        private val PRODUCT_FRAMEWORK =
            setOf(
                "com.apple.product-type.framework",
                "com.apple.product-type.framework.static",
                "com.apple.product-type.library.static",
                "com.apple.product-type.library.dynamic",
            )

        /**
         * The `.xcodeproj` paths that `<workspace>/contents.xcworkspacedata` names, relative to the folder of the
         * workspace. A `group:` location is relative to the groups around it, a `container:` one to that folder.
         */
        internal fun parseWorkspaceProjects(workspace: Path): List<Path> {
            val root = xmlRoot(workspace.resolve(WORKSPACE_DATA)) ?: return emptyList()
            val found = mutableListOf<String>()

            fun read(
                parent: Element,
                base: String,
            ) {
                for (child in parent.childElements()) {
                    val location = child.getAttribute("location")
                    val path = location.substringAfter(':', "").trim()
                    val full =
                        when (location.substringBefore(':')) {
                            "group", "" -> listOf(base, path).filter { it.isNotEmpty() }.joinToString("/")
                            "container" -> path
                            else -> continue
                        }
                    if (child.tagName == "Group") read(child, full)
                    if (child.tagName == "FileRef" && full.endsWith(XCODEPROJ)) found += full
                }
            }
            read(root, "")
            return found.filterNot(::leavesProject).map { Path.of(it).normalize() }
        }

        private data class SchemeInfo(
            val target: String?,
            val hasTestAction: Boolean,
            val hasTestPlans: Boolean,
            val enabledTestTargets: Set<String>,
        )

        /** Reads the primary build target and enabled test targets from a shared `.xcscheme` XML file. */
        private fun parseScheme(scheme: Path): SchemeInfo {
            val root = xmlRoot(scheme) ?: return SchemeInfo(null, false, false, emptySet())
            val firstEntry = root.getElementsByTagName("BuildActionEntry").item(0) as? Element
            val firstRef = firstEntry?.getElementsByTagName("BuildableReference")?.item(0) as? Element
            val target = firstRef?.getAttribute("BlueprintName")?.takeIf { it.isNotEmpty() }

            val testAction = root.getElementsByTagName("TestAction").item(0) as? Element
            val hasTestPlans =
                testAction != null &&
                    (
                        testAction.getElementsByTagName("TestPlans").length > 0 ||
                            testAction.getElementsByTagName("TestPlanReference").length > 0
                    )
            val enabledTests = mutableSetOf<String>()
            if (testAction != null) {
                val testables = testAction.getElementsByTagName("TestableReference")
                for (i in 0 until testables.length) {
                    val testable = testables.item(i) as? Element ?: continue
                    if (testable.getAttribute("skipped").equals("YES", ignoreCase = true)) continue
                    val ref = testable.getElementsByTagName("BuildableReference").item(0) as? Element ?: continue
                    ref.getAttribute("BlueprintName").takeIf { it.isNotEmpty() }?.let { enabledTests += it }
                }
            }
            return SchemeInfo(target, testAction != null, hasTestPlans, enabledTests)
        }

        /** The root element of the XML [file], or null when it cannot be read. A document type is refused, so no entity is read. */
        private fun xmlRoot(file: Path): Element? {
            val text = file.projectText().ifEmpty { return null }
            return runCatching {
                val factory = DocumentBuilderFactory.newInstance()
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                // The default handler prints each error to the terminal of the user.
                val builder = factory.newDocumentBuilder().apply { setErrorHandler(DefaultHandler()) }
                builder.parse(InputSource(StringReader(text))).documentElement
            }.getOrNull()
        }

        private fun Element.childElements(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

        /** The packages of a `Package.resolved` of version 1, 2 or 3, or null when [text] is none. */
        internal fun parsePins(text: String): List<RemotePackage>? {
            val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            val pins = (root["pins"] ?: (root["object"] as? JsonObject)?.get("pins")) as? JsonArray ?: return null
            return pins
                .mapNotNull { it as? JsonObject }
                // A local package that is a git repository: nothing is fetched.
                .filter { it.str("kind") != "localSourceControl" }
                .mapNotNull { pin ->
                    // A pin of a package registry has no location.
                    val url = pin.str("location") ?: pin.str("repositoryURL") ?: pin.str("identity") ?: return@mapNotNull null
                    RemotePackage(url, isPublicGitHub = pin.str("kind") != "registry" && isPublicGitHubUrl(url))
                }
        }

        /**
         * Parses `<project>.xcodeproj/project.pbxproj` using [readPlist]. An `.xcconfig` is read only inside [boundary],
         * the repository: a project in a subfolder often keeps its `.xcconfig` files beside that folder.
         */
        internal fun parsePbxProject(
            projectDir: Path,
            readPlist: (Path) -> JsonObject? = ::defaultReadPlist,
            boundary: Path = projectDir.parent ?: projectDir,
        ): PbxProject? {
            val pbxFile = projectDir.resolve("project.pbxproj")
            if (!pbxFile.isRegularFile()) return null
            val root = readPlist(pbxFile) ?: return null
            val objects = root["objects"] as? JsonObject ?: return null
            val rootId = root.str("rootObject") ?: return null
            val projectObj = objects[rootId] as? JsonObject ?: return null

            val projectRoot = (projectDir.parent ?: projectDir).toAbsolutePath().normalize()
            val xcconfigs = XcconfigRoots(projectRoot, boundary.toAbsolutePath().normalize())
            val mainGroupId = projectObj.str("mainGroup")
            val filePaths = resolveFilePaths(objects, mainGroupId, xcconfigs)

            val projectSettings = readBuildSettings(objects, projectObj.str("buildConfigurationList"), xcconfigs, filePaths)
            val targetIds = (projectObj["targets"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val targets =
                targetIds.mapNotNull { id ->
                    val obj = objects[id] as? JsonObject ?: return@mapNotNull null
                    if (obj.str("isa") != "PBXNativeTarget") return@mapNotNull null
                    val name = obj.str("name") ?: return@mapNotNull null
                    val productType = obj.str("productType")
                    val targetSettings = readBuildSettings(objects, obj.str("buildConfigurationList"), xcconfigs, filePaths)
                    val merged = projectSettings + targetSettings
                    Target(
                        name = name,
                        productType = productType,
                        kind = classifyProductType(productType),
                        supportsIos = supportsIos(merged),
                        iosDeploymentTarget = IosVersion.parse(merged["IPHONEOS_DEPLOYMENT_TARGET"]),
                    )
                }

            val remotePackages =
                objects.values
                    .mapNotNull { it as? JsonObject }
                    .filter { it.str("isa") == "XCRemoteSwiftPackageReference" }
                    .mapNotNull { it.str("repositoryURL") }
                    .distinct()
                    .sorted()
                    .map { url ->
                        RemotePackage(
                            url = url,
                            isPublicGitHub = isPublicGitHubUrl(url),
                        )
                    }

            val synchronizedGroups =
                objects.values
                    .mapNotNull { it as? JsonObject }
                    .filter { it.str("isa") == SYNCHRONIZED_GROUP }
                    .mapNotNull { it.str("path") ?: it.str("name") }
                    .sorted()

            val folderReferences =
                objects.values
                    .mapNotNull { it as? JsonObject }
                    .filter {
                        it.str("isa") == "PBXFileReference" &&
                            (it.str("lastKnownFileType") == "folder" || it.str("explicitFileType") == "folder")
                    }.mapNotNull { it.str("path") ?: it.str("name") }
                    .sorted()

            val groups =
                objects.entries
                    .filter { (id, _) -> id != mainGroupId }
                    .mapNotNull { (_, v) -> v as? JsonObject }
                    .filter { it.str("isa") == "PBXGroup" }
                    .mapNotNull { it.str("path") ?: it.str("name") }
                    .sorted()

            return PbxProject(
                path = projectDir,
                name = projectDir.name.removeSuffix(XCODEPROJ),
                targets = targets,
                remotePackages = remotePackages,
                synchronizedGroups = synchronizedGroups,
                folderReferences = folderReferences,
                groups = groups,
            )
        }

        private fun classifyProductType(productType: String?): TargetKind =
            when {
                productType == PRODUCT_APP -> TargetKind.APP
                productType == PRODUCT_UNIT_TEST -> TargetKind.UNIT_TEST
                productType == PRODUCT_UI_TEST -> TargetKind.UI_TEST
                productType in PRODUCT_FRAMEWORK -> TargetKind.FRAMEWORK
                productType != null &&
                    (
                        productType.startsWith("com.apple.product-type.app-extension") ||
                            productType == "com.apple.product-type.extensionkit-extension" ||
                            // It ships inside an app, so it is no second app to choose from.
                            productType == PRODUCT_APP_CLIP
                    ) ->
                    TargetKind.EXTENSION
                else -> TargetKind.OTHER
            }

        private fun supportsIos(settings: Map<String, String>): Boolean {
            val sdk = settings["SDKROOT"]?.lowercase()
            val supported = settings["SUPPORTED_PLATFORMS"]?.lowercase()?.split(Regex("""\s+""")).orEmpty()
            val hasIosPlatform = supported.any { it == "iphoneos" || it == "iphonesimulator" }
            if (hasIosPlatform) return true
            if (supported.isNotEmpty()) return false
            if (sdk != null && sdk != "auto") {
                return "iphone" in sdk
            }
            if (settings["IPHONEOS_DEPLOYMENT_TARGET"] != null) return true
            val otherOnly =
                settings["MACOSX_DEPLOYMENT_TARGET"] != null ||
                    settings["TVOS_DEPLOYMENT_TARGET"] != null ||
                    settings["WATCHOS_DEPLOYMENT_TARGET"] != null ||
                    settings["XROS_DEPLOYMENT_TARGET"] != null
            return !otherOnly
        }

        /**
         * Merges build settings from the default (or Debug, else first) `XCBuildConfiguration` of [configListId],
         * reading its `baseConfigurationReference` `.xcconfig` file first so inline `buildSettings` win over `.xcconfig`.
         */
        private fun readBuildSettings(
            objects: JsonObject,
            configListId: String?,
            roots: XcconfigRoots,
            filePaths: Map<String, Path>,
        ): Map<String, String> {
            val listObj = configListId?.let { objects[it] as? JsonObject } ?: return emptyMap()
            val defaultName = listObj.str("defaultConfigurationName")
            val configIds = (listObj["buildConfigurations"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val configs = configIds.mapNotNull { objects[it] as? JsonObject }
            val chosen =
                configs.firstOrNull { it.str("name") == "Debug" }
                    ?: configs.firstOrNull { defaultName != null && it.str("name") == defaultName }
                    ?: configs.firstOrNull()
                    ?: return emptyMap()
            val xcconfigSettings =
                resolveXcconfigPath(chosen, objects, roots, filePaths)
                    ?.let { path -> parseXcconfig(path, roots.boundary) }
                    .orEmpty()
            val settings = chosen["buildSettings"] as? JsonObject
            val inlineSettings =
                if (settings == null) {
                    emptyMap()
                } else {
                    buildMap {
                        for ((k, v) in settings) {
                            when (v) {
                                is JsonPrimitive -> v.contentOrNull?.let { put(k, it) }
                                is JsonArray -> {
                                    val joined = v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString(" ")
                                    if (joined.isNotEmpty()) put(k, joined)
                                }
                                else -> Unit
                            }
                        }
                    }
                }
            return xcconfigSettings + inlineSettings
        }

        /**
         * Where the paths of a project start, [project], the folder of its `.xcodeproj`, and how far an `.xcconfig` may
         * be from it, [boundary], the repository. Both are absolute and normalized.
         */
        private class XcconfigRoots(
            val project: Path,
            val boundary: Path,
        )

        /** The path of each file reference and each synchronized folder under the main group, by its id. */
        private fun resolveFilePaths(
            objects: JsonObject,
            mainGroupId: String?,
            roots: XcconfigRoots,
        ): Map<String, Path> {
            if (mainGroupId == null) return emptyMap()
            val resolved = mutableMapOf<String, Path>()
            val visited = mutableSetOf<String>()

            fun walk(
                id: String,
                base: Path,
            ) {
                if (!visited.add(id)) return
                val obj = objects[id] as? JsonObject ?: return
                val sourceTree = obj.str("sourceTree")
                val rawPath = obj.str("path")
                val current =
                    when {
                        rawPath == null -> base
                        sourceTree == "SOURCE_ROOT" -> roots.project.resolve(rawPath).normalize()
                        sourceTree == "<absolute>" -> return
                        sourceTree == "<group>" || sourceTree == null -> base.resolve(rawPath).normalize()
                        else -> return
                    }
                if (!current.startsWith(roots.boundary)) return
                // A synchronized folder lists no file: a configuration names an `.xcconfig` in it by a path from the folder.
                if (obj.str("isa") == "PBXFileReference" || obj.str("isa") == SYNCHRONIZED_GROUP) {
                    resolved[id] = current
                    return
                }
                val children = (obj["children"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                for (childId in children) {
                    walk(childId, current)
                }
            }
            walk(mainGroupId, roots.project)
            return resolved
        }

        /**
         * The `.xcconfig` of the build configuration [config], or null. Xcode names it by a file reference,
         * `baseConfigurationReference`, or, for a file in a synchronized folder (Xcode 16), by that folder and a path
         * from it: `baseConfigurationReferenceAnchor` and `baseConfigurationReferenceRelativePath`.
         */
        private fun resolveXcconfigPath(
            config: JsonObject,
            objects: JsonObject,
            roots: XcconfigRoots,
            filePaths: Map<String, Path>,
        ): Path? {
            val anchor = config.str("baseConfigurationReferenceAnchor")
            val relative = config.str("baseConfigurationReferenceRelativePath")
            if (anchor != null && relative != null) {
                return filePaths[anchor]?.resolve(relative)?.normalize()?.takeIf { it.startsWith(roots.boundary) }
            }
            val refId = config.str("baseConfigurationReference") ?: return null
            filePaths[refId]?.let { return it }
            val ref = objects[refId] as? JsonObject ?: return null
            val rawPath = ref.str("path") ?: return null
            val candidate = roots.project.resolve(rawPath).normalize()
            return candidate.takeIf { it.startsWith(roots.boundary) }
        }

        /** Parses an `.xcconfig` file and its `#include` / `#include?` files safely inside [projectRoot]. */
        internal fun parseXcconfig(
            file: Path,
            projectRoot: Path,
            depth: Int = 0,
            seen: MutableSet<Path> = mutableSetOf(),
        ): Map<String, String> {
            if (depth > MAX_XCCONFIG_DEPTH) return emptyMap()
            val normalizedRoot = projectRoot.toAbsolutePath().normalize()
            val normalizedFile = file.toAbsolutePath().normalize()
            if (!normalizedFile.startsWith(normalizedRoot)) return emptyMap()
            if (!normalizedFile.isRegularFile() || Files.isSymbolicLink(normalizedFile)) return emptyMap()
            // A folder on the path can be a link too, which the names alone do not show.
            val realRoot = runCatching { normalizedRoot.toRealPath() }.getOrNull() ?: return emptyMap()
            val realFile = runCatching { normalizedFile.toRealPath() }.getOrNull() ?: return emptyMap()
            if (!realFile.startsWith(realRoot)) return emptyMap()
            if (runCatching { normalizedFile.fileSize() }.getOrDefault(Long.MAX_VALUE) > MAX_XCCONFIG_BYTES) return emptyMap()
            if (!seen.add(normalizedFile)) return emptyMap()

            val text = runCatching { normalizedFile.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyMap()
            val out = linkedMapOf<String, String>()
            for (rawLine in text.lines()) {
                val line = stripXcconfigComment(rawLine).trim()
                if (line.isEmpty()) continue
                val include = XCCONFIG_INCLUDE.matchEntire(line)
                if (include != null) {
                    val rel = include.groupValues[1].trim()
                    if (rel.isEmpty() ||
                        leavesProject(rel) &&
                        !normalizedFile.parent
                            .resolve(rel)
                            .normalize()
                            .startsWith(normalizedRoot)
                    ) {
                        continue
                    }
                    val target =
                        normalizedFile.parent
                            ?.resolve(rel)
                            ?.normalize()
                            ?.takeIf { it.startsWith(normalizedRoot) && it.isRegularFile() }
                            ?: normalizedRoot.resolve(rel).normalize().takeIf { it.startsWith(normalizedRoot) && it.isRegularFile() }
                    if (target != null) {
                        out.putAll(parseXcconfig(target, normalizedRoot, depth + 1, seen))
                    }
                    continue
                }
                val assign = XCCONFIG_ASSIGN.matchEntire(line) ?: continue
                val key = assign.groupValues[1]
                val value = assign.groupValues[2].trim()
                if (value.isNotEmpty()) out[key] = value
            }
            return out
        }

        private fun stripXcconfigComment(line: String): String {
            var i = 0
            while (i + 1 < line.length) {
                if (line[i] == '/' && line[i + 1] == '/') {
                    // Preserve URLs like https:// inside values.
                    if (i == 0 || line[i - 1] != ':') return line.substring(0, i)
                }
                i++
            }
            return line
        }

        private const val SYNCHRONIZED_GROUP = "PBXFileSystemSynchronizedRootGroup"
        private const val MAX_XCCONFIG_DEPTH = 8
        private const val MAX_XCCONFIG_BYTES = 256L * 1024
        private val XCCONFIG_INCLUDE = Regex("""^#include\??\s+"([^"]+)"\s*$""")
        private val XCCONFIG_ASSIGN = Regex("""^([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$""")

        /**
         * Reads available iOS simulator runtime versions from `xcrun simctl list runtimes -j` with a short timeout.
         * Returns null when `xcrun` cannot start, fails, or times out.
         */
        internal fun installedIosRuntimes(env: Map<String, String>): List<IosVersion>? {
            val builder = ProcessBuilder("xcrun", "simctl", "list", "runtimes", "-j")
            builder.redirectError(ProcessBuilder.Redirect.DISCARD)
            builder.environment().apply {
                clear()
                putAll(env)
            }
            val process = runCatching { builder.start() }.getOrNull() ?: return null
            val out = ByteArrayOutputStream()
            val reader = Thread { runCatching { process.inputStream.use { it.copyTo(out) } } }.apply { isDaemon = true }
            reader.start()
            return try {
                if (!process.waitFor(PLUTIL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    return null
                }
                reader.join(1_000L)
                if (process.exitValue() != 0) return null
                parseRuntimesJson(out.toString(Charsets.UTF_8))
            } catch (_: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                null
            }
        }

        internal fun parseRuntimesJson(text: String): List<IosVersion>? {
            val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            val runtimes = root["runtimes"] as? JsonArray ?: return null
            return runtimes.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val available = (obj["isAvailable"] as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true) == true
                if (!available) return@mapNotNull null
                val platform = obj.str("platform").orEmpty()
                val identifier = obj.str("identifier").orEmpty()
                val isIos = platform.equals("iOS", ignoreCase = true) || identifier.contains("SimRuntime.iOS-")
                if (!isIos) return@mapNotNull null
                IosVersion.parse(obj.str("version"))
            }
        }

        /**
         * Reads a plist file into a [JsonObject]: uses `/usr/bin/plutil -convert json -o -` on macOS when available,
         * otherwise falls back to JSON or [OpenStepPlist] in pure Kotlin.
         */
        internal fun defaultReadPlist(file: Path): JsonObject? {
            if (!file.isRegularFile() || Files.isSymbolicLink(file)) return null
            if (runCatching { file.fileSize() }.getOrDefault(Long.MAX_VALUE) > MAX_PLIST_BYTES) return null
            if (PLUTIL.exists() && Files.isExecutable(PLUTIL)) {
                plutilToJson(file)?.let { return it }
            }
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
            return parseJsonOrOpenStep(text)
        }

        internal fun plutilToJson(file: Path): JsonObject? {
            val builder = ProcessBuilder(PLUTIL.toString(), "-convert", "json", "-o", "-", "--", file.toString())
            builder.redirectError(ProcessBuilder.Redirect.DISCARD)
            val process = runCatching { builder.start() }.getOrNull() ?: return null
            val out = ByteArrayOutputStream()
            val reader = Thread { runCatching { process.inputStream.use { it.copyTo(out) } } }.apply { isDaemon = true }
            reader.start()
            return try {
                if (!process.waitFor(PLUTIL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    return null
                }
                reader.join(1_000L)
                if (process.exitValue() != 0) return null
                runCatching { Json.parseToJsonElement(out.toString(Charsets.UTF_8)) as? JsonObject }.getOrNull()
            } catch (_: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                null
            }
        }

        internal fun parseJsonOrOpenStep(text: String): JsonObject? {
            val trimmed = text.trimStart()
            if (trimmed.startsWith("{")) {
                runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()?.let { return it }
            }
            return OpenStepPlist.parse(text)
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

        private val GITHUB_SEGMENT = Regex("^[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?$")

        /** True only for plain-ASCII `https://github.com/<owner>/<repo>` URLs with no port, userinfo, query, or fragment. */
        internal fun isPublicGitHubUrl(location: String): Boolean {
            val trimmed = location.trim()
            if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it.code > 0x7e }) return false
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
            if (uri.toASCIIString() != trimmed) return false
            if (uri.scheme != "https" || uri.host != "github.com") return false
            if (uri.rawUserInfo != null || uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null) return false
            val rawPath = uri.rawPath.orEmpty()
            if ('%' in rawPath || !rawPath.startsWith("/")) return false
            val segments = rawPath.removePrefix("/").split("/")
            if (segments.size != 2) return false
            val owner = segments[0]
            val repo = segments[1].removeSuffix(".git")
            return isSafeSegment(owner) && isSafeSegment(repo) && !repo.endsWith(".git")
        }

        private fun isSafeSegment(segment: String): Boolean =
            segment.isNotEmpty() &&
                segment != "." &&
                segment != ".." &&
                ".." !in segment &&
                !segment.endsWith(".") &&
                GITHUB_SEGMENT.matches(segment)
    }
}

/**
 * Pure-Kotlin recursive-descent parser for OpenStep ASCII property lists (Xcode `project.pbxproj`).
 * Used when `/usr/bin/plutil` is not installed (such as Linux CI) and cross-checked against `plutil` on macOS.
 */
internal object OpenStepPlist {
    fun parse(text: String): JsonObject? =
        runCatching {
            val parser = Parser(text)
            parser.skipTrivia()
            val root = parser.parseValue() as? JsonObject ?: return null
            parser.skipTrivia()
            root.takeIf { parser.atEnd }
        }.getOrNull()

    private class Parser(
        private val input: String,
    ) {
        private var pos = 0

        val atEnd: Boolean get() = pos >= input.length

        fun skipTrivia() {
            while (pos < input.length) {
                val c = input[pos]
                when {
                    c.isWhitespace() -> pos++
                    c == '/' && pos + 1 < input.length && input[pos + 1] == '/' -> {
                        pos += 2
                        while (pos < input.length && input[pos] != '\n') pos++
                    }
                    c == '/' && pos + 1 < input.length && input[pos + 1] == '*' -> {
                        pos += 2
                        while (pos + 1 < input.length && !(input[pos] == '*' && input[pos + 1] == '/')) pos++
                        if (pos + 1 < input.length) pos += 2 else pos = input.length
                    }
                    else -> return
                }
            }
        }

        fun parseValue(): JsonElement {
            skipTrivia()
            if (pos >= input.length) error("unexpected EOF")
            return when (input[pos]) {
                '{' -> parseDict()
                '(' -> parseArray()
                '"' -> JsonPrimitive(parseQuotedString())
                '<' -> JsonPrimitive(parseData())
                else -> JsonPrimitive(parseBareString())
            }
        }

        private fun parseDict(): JsonObject {
            pos++ // '{'
            val entries = linkedMapOf<String, JsonElement>()
            while (true) {
                skipTrivia()
                if (pos >= input.length) error("unterminated dict")
                if (input[pos] == '}') {
                    pos++
                    return JsonObject(entries)
                }
                val key = if (input[pos] == '"') parseQuotedString() else parseBareString()
                skipTrivia()
                if (pos >= input.length || input[pos] != '=') error("expected '=' after key $key")
                pos++
                val value = parseValue()
                entries[key] = value
                skipTrivia()
                if (pos < input.length && input[pos] == ';') pos++
            }
        }

        private fun parseArray(): JsonArray {
            pos++ // '('
            val items = mutableListOf<JsonElement>()
            while (true) {
                skipTrivia()
                if (pos >= input.length) error("unterminated array")
                if (input[pos] == ')') {
                    pos++
                    return JsonArray(items)
                }
                items += parseValue()
                skipTrivia()
                if (pos < input.length && input[pos] == ',') pos++
            }
        }

        private fun parseQuotedString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < input.length) {
                val c = input[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\' && pos < input.length) {
                    when (val esc = input[pos++]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        'U', 'u' -> {
                            val hex = input.substring(pos, (pos + 4).coerceAtMost(input.length))
                            val code = hex.toIntOrNull(16)
                            if (code != null && hex.length == 4) {
                                sb.append(code.toChar())
                                pos += 4
                            } else {
                                sb.append(esc)
                            }
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            error("unterminated string")
        }

        private fun parseData(): String {
            pos++ // '<'
            val start = pos
            while (pos < input.length && input[pos] != '>') pos++
            val data = input.substring(start, pos)
            if (pos < input.length) pos++
            return data
        }

        private fun parseBareString(): String {
            val start = pos
            while (pos < input.length && isBareChar(input[pos])) pos++
            if (pos == start) error("expected bare string at $pos")
            return input.substring(start, pos)
        }

        private fun isBareChar(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "_./$-+:"
    }
}
