package loop.cli.starter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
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

        /** Highest iOS deployment target required across iOS targets, or null when none is declared. */
        val requiredIosVersion: IosVersion? get() = iosTargets.mapNotNull { it.iosDeploymentTarget }.maxOrNull()

        /** True when Xcode 16+ synchronized folders or folder references exist in the project. */
        val hasSynchronizedFolders: Boolean get() = synchronizedGroups.isNotEmpty()
    }

    /** Top-level `.xcworkspace` bundles at the root, sorted by name. */
    val workspaces: List<Path> =
        folder.names
            .filter { it.endsWith(XCWORKSPACE) }
            .sorted()
            .map { folder.path.resolve(it) }
            .filter { it.isDirectory() }

    /** Top-level `.xcodeproj` bundles at the root, sorted by name. */
    val projects: List<Path> =
        folder.names
            .filter { it.endsWith(XCODEPROJ) }
            .sorted()
            .map { folder.path.resolve(it) }
            .filter { it.isDirectory() }

    val hasXcodeGen: Boolean = "project.yml" in folder.names || "project.yaml" in folder.names
    val hasTuist: Boolean = "Project.swift" in folder.names || "Workspace.swift" in folder.names || "Tuist" in folder.names
    val hasPodfile: Boolean = "Podfile" in folder.names
    val podsInClone: Boolean = "Pods" in folder.names && folder.inClone(folder.path.resolve("Pods/Pods.xcodeproj"))
    val hasFastlane: Boolean = "fastlane" in folder.names || "Fastfile" in folder.names

    /** True when the folder looks like an Xcode project (including XcodeGen or Tuist before generation). */
    val isXcodeProject: Boolean = workspaces.isNotEmpty() || projects.isNotEmpty() || hasXcodeGen || hasTuist

    /**
     * Primary `.xcworkspace` to build when CocoaPods is committed or a non-project workspace exists, else null.
     * Prefers a workspace whose name matches a root `.xcodeproj`, otherwise the first workspace alphabetically.
     */
    val primaryWorkspace: Path? by lazy {
        val projectBasenames = projects.map { it.name.removeSuffix(XCODEPROJ) }.toSet()
        workspaces.firstOrNull { it.name.removeSuffix(XCWORKSPACE) in projectBasenames } ?: workspaces.firstOrNull()
    }

    /** `.xcodeproj` paths referenced by [primaryWorkspace] (excluding `Pods/Pods.xcodeproj`), else root [projects]. */
    val workspaceProjects: List<Path> by lazy {
        val ws = primaryWorkspace ?: return@lazy projects
        val refs =
            parseWorkspaceProjects(ws)
                .filterNot { it.invariantSeparatorsPathString().equals("Pods/Pods.xcodeproj", ignoreCase = true) }
                .map { folder.path.resolve(it).normalize() }
                .filter { it.startsWith(folder.path) && it.isDirectory() }
        if (refs.isNotEmpty()) refs else projects
    }

    /** Primary `.xcodeproj` to inspect (first workspace-referenced project or first root project). */
    val primaryProject: Path? by lazy {
        val wsName = primaryWorkspace?.name?.removeSuffix(XCWORKSPACE)
        workspaceProjects.firstOrNull { wsName != null && it.name.removeSuffix(XCODEPROJ) == wsName }
            ?: workspaceProjects.firstOrNull()
    }

    /** True when every `.xcodeproj` is missing or ignored by `.gitignore` (so a fresh clone does not hold it). */
    val projectIgnored: Boolean by lazy {
        val proj = primaryProject ?: return@lazy true
        !folder.inClone(proj.resolve("project.pbxproj"))
    }

    /** Shared `.xcscheme` names across [primaryWorkspace] and [workspaceProjects], sorted and deduplicated. */
    val sharedSchemes: List<String> by lazy {
        val bundles = listOfNotNull(primaryWorkspace) + workspaceProjects
        bundles
            .flatMap { bundle ->
                val dir = bundle.resolve("xcshareddata/xcschemes")
                if (!dir.isDirectory()) {
                    emptyList()
                } else {
                    runCatching { dir.listDirectoryEntries("*.xcscheme") }
                        .getOrDefault(emptyList())
                        .filter { it.isRegularFile() }
                        .map { it.name.removeSuffix(".xcscheme") }
                }
            }.distinct()
            .sorted()
    }

    /** Candidate `Package.resolved` paths for this workspace or project that exist on disk. */
    val packageResolvedFiles: List<Path> by lazy {
        val candidates =
            buildList {
                primaryWorkspace?.let { add(it.resolve("xcshareddata/swiftpm/Package.resolved")) }
                for (proj in workspaceProjects) {
                    add(proj.resolve("project.xcworkspace/xcshareddata/swiftpm/Package.resolved"))
                }
                add(folder.path.resolve("Package.resolved"))
            }
        candidates.distinct().filter { it.isRegularFile() }
    }

    /** True when at least one `Package.resolved` exists and is not ignored by `.gitignore`. */
    val packageResolvedInClone: Boolean by lazy {
        packageResolvedFiles.any { folder.inClone(it) }
    }

    /** Parsed `project.pbxproj` of [primaryProject], or null when absent or unreadable. */
    val parsedProject: PbxProject? by lazy {
        val proj = primaryProject ?: return@lazy null
        parsePbxProject(proj, plistToJson)
    }

    /** All parsed projects referenced by the workspace (or the root project). */
    val parsedProjects: List<PbxProject> by lazy {
        workspaceProjects.mapNotNull { parsePbxProject(it, plistToJson) }
    }

    private fun Path.invariantSeparatorsPathString(): String = toString().replace('\\', '/')

    companion object {
        const val XCODEPROJ = ".xcodeproj"
        const val XCWORKSPACE = ".xcworkspace"
        private const val MAX_PLIST_BYTES = 16L * 1024 * 1024
        private const val PLUTIL_TIMEOUT_SECONDS = 5L
        private val PLUTIL = Path.of("/usr/bin/plutil")
        private val WORKSPACE_REF = Regex("""location\s*=\s*"(?:group|container):([^"]+\.xcodeproj)"""")

        private const val PRODUCT_APP = "com.apple.product-type.application"
        private const val PRODUCT_ON_DEMAND_APP = "com.apple.product-type.application.on-demand-install-capable"
        private const val PRODUCT_UNIT_TEST = "com.apple.product-type.bundle.unit-test"
        private const val PRODUCT_UI_TEST = "com.apple.product-type.bundle.ui-testing"
        private val PRODUCT_FRAMEWORK =
            setOf(
                "com.apple.product-type.framework",
                "com.apple.product-type.library.static",
                "com.apple.product-type.library.dynamic",
            )

        /** Reads `.xcodeproj` paths from `<workspace>/contents.xcworkspacedata`. */
        internal fun parseWorkspaceProjects(workspace: Path): List<Path> {
            val dataFile = workspace.resolve("contents.xcworkspacedata")
            if (!dataFile.isRegularFile()) return emptyList()
            val text = dataFile.projectText()
            if (text.isEmpty()) return emptyList()
            return WORKSPACE_REF
                .findAll(text)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() && !leavesProject(it) }
                .map { Path.of(it) }
                .toList()
        }

        /** Parses `<project>.xcodeproj/project.pbxproj` using [readPlist]. */
        internal fun parsePbxProject(
            projectDir: Path,
            readPlist: (Path) -> JsonObject? = ::defaultReadPlist,
        ): PbxProject? {
            val pbxFile = projectDir.resolve("project.pbxproj")
            if (!pbxFile.isRegularFile()) return null
            val root = readPlist(pbxFile) ?: return null
            val objects = root["objects"] as? JsonObject ?: return null
            val rootId = root.str("rootObject") ?: return null
            val projectObj = objects[rootId] as? JsonObject ?: return null

            val projectSettings = readBuildSettings(objects, projectObj.str("buildConfigurationList"))
            val targetIds = (projectObj["targets"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val targets =
                targetIds.mapNotNull { id ->
                    val obj = objects[id] as? JsonObject ?: return@mapNotNull null
                    if (obj.str("isa") != "PBXNativeTarget") return@mapNotNull null
                    val name = obj.str("name") ?: return@mapNotNull null
                    val productType = obj.str("productType")
                    val targetSettings = readBuildSettings(objects, obj.str("buildConfigurationList"))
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

            val mainGroupId = projectObj.str("mainGroup")
            val synchronizedGroups =
                objects.values
                    .mapNotNull { it as? JsonObject }
                    .filter { it.str("isa") == "PBXFileSystemSynchronizedRootGroup" }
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
                productType == PRODUCT_APP || productType == PRODUCT_ON_DEMAND_APP -> TargetKind.APP
                productType == PRODUCT_UNIT_TEST -> TargetKind.UNIT_TEST
                productType == PRODUCT_UI_TEST -> TargetKind.UI_TEST
                productType in PRODUCT_FRAMEWORK -> TargetKind.FRAMEWORK
                productType != null &&
                    (
                        productType.startsWith("com.apple.product-type.app-extension") ||
                            productType == "com.apple.product-type.extensionkit-extension"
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

        /** Merges build settings from the default (or Debug, else first) `XCBuildConfiguration` of [configListId]. */
        private fun readBuildSettings(
            objects: JsonObject,
            configListId: String?,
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
            val settings = chosen["buildSettings"] as? JsonObject ?: return emptyMap()
            return buildMap {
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
            root
        }.getOrNull()

    private class Parser(
        private val input: String,
    ) {
        private var pos = 0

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
