package loop.cli.starter

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readText

/** An Xcode project or workspace: a placeholder, since the scheme and the device are not known. */
internal object XcodeProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? =
        if (folder.names.any { it.endsWith(".xcodeproj") || it.endsWith(".xcworkspace") }) {
            StarterCheck(
                null,
                comment =
                    listOf(
                        "Set the check command, such as",
                        "xcodebuild test -scheme <scheme> -destination 'platform=iOS Simulator,name=<device>'",
                    ),
                // Without auto merge, nothing reads them.
                protectedPaths = emptyList(),
                noAutoMerge =
                    "Auto merge is off for an Xcode project: a check that uses a simulator does not run fully in the sandbox.",
            )
        } else {
            null
        }

    /**
     * The project files of Xcode beside those of another type, such as `ios/App.xcodeproj` in a Node project: the check of
     * that type never builds them, so it says nothing of a change to one.
     */
    val FILES = listOf("**/*.xcodeproj/", "**/*.xcworkspace/")

    /**
     * The protected paths of an iOS project whose check builds it. [check] does not use them yet: it is a placeholder,
     * without auto merge.
     */
    val PROTECTED: List<String> =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/*.xcodeproj/",
                "**/*.xcworkspace/",
                "**/*.xctestplan",
                "**/*.xcconfig",
                "**/*.entitlements",
                // Xcode names that of an extension `<target>-Info.plist`.
                "**/*Info.plist",
                "**/PrivacyInfo.xcprivacy",
                "**/Package.swift",
                "**/Package@swift-*.swift",
                "**/Package.resolved",
                "**/.swiftpm/configuration/",
                "**/.swift-version",
                "**/project.yml",
                "**/Project.swift",
                "**/Workspace.swift",
                "**/Tuist.swift",
                "**/Tuist/",
                "**/Podfile",
                "**/Podfile.lock",
                // The build runs the scripts of a committed Pods/.
                "**/Pods/",
                "**/Cartfile",
                "**/Cartfile.resolved",
                "**/Carthage/",
                "**/fastlane/",
                "**/Fastfile",
            )

    /** Why an Xcode project gets a placeholder check instead of an automatic iOS check. */
    enum class PlaceholderReason {
        /** Tuist generates the project and may download plugins that the sandbox blocks. */
        TUIST,

        /** `project.yml` is present, but XcodeGen has not made the project here, so its targets are not known. */
        PROJECT_NOT_GENERATED,

        /** `.gitignore` names the project, and no `project.yml` says how to make it again. */
        PROJECT_NOT_IN_GIT,

        /** `Podfile` is present, but `Pods/` or the workspace that uses it is not committed in git. */
        PODS_NOT_COMMITTED,

        /** Remote Swift packages exist, but no committed `Package.resolved` was found. */
        MISSING_PACKAGE_RESOLVED,

        /** A remote Swift package, a pinned one included, uses SSH, credentials, a registry, or a host other than `github.com`. */
        UNSUPPORTED_REMOTE_PACKAGE,

        /** No target supports iOS (macOS, tvOS, watchOS, or visionOS only). */
        NON_IOS_PLATFORM,

        /** No installed iOS simulator runtime is new enough for the project's deployment target. */
        NO_MATCHING_RUNTIME,

        /** An `.xcodeproj` could not be found or parsed. */
        UNREADABLE_PROJECT,
    }

    /** Result of analyzing an Xcode folder for `loop init` without running `xcodebuild`. */
    sealed class XcodePlan {
        /**
         * The project is ready for an automatic iOS check.
         *
         * When [appTargets] has more than one entry, interactive `loop init` asks the user to choose a scheme;
         * `--yes` selects [defaultScheme] if non-null, else falls back to a placeholder.
         */
        data class Ready(
            /** Relative path to the `.xcworkspace` or `.xcodeproj` passed to `-workspace` or `-project`. */
            val containerPath: String,
            /** True when [containerPath] is an `.xcworkspace`, false for `.xcodeproj`. */
            val isWorkspace: Boolean,
            /** True when `project.yml` is present and the `.xcodeproj` is ignored by git (`xcodegen generate`). */
            val usesXcodeGen: Boolean,
            /** True when the project has at least one iOS unit test target. */
            val hasUnitTests: Boolean,
            /** True when the project has at least one iOS UI test target. */
            val hasUiTests: Boolean,
            /** True when neither unit nor UI tests exist (build-only; auto merge held). */
            val buildOnly: Boolean,
            /** iOS app target names. The scheme of one is [XcodeFiles.schemeOf] it, often not the same name. */
            val appTargets: List<String>,
            /** Shared scheme names found on disk. */
            val sharedSchemes: List<String>,
            /** The scheme of the only app, or of the app named as the project; null when that leaves a choice. */
            val defaultScheme: String?,
            /** True when the project uses Xcode 16+ file-system synchronized root groups. */
            val usesSynchronizedFolders: Boolean,
            /** Highest iOS deployment target required across iOS targets, or null. */
            val requiredIosVersion: XcodeFiles.IosVersion?,
            /** The Swift packages on github.com, those that other packages need included. */
            val gitHubPackages: List<String>,
        ) : XcodePlan()

        /** The project requires a placeholder check with [reason] and a clear [message] for the user. */
        data class Placeholder(
            val reason: PlaceholderReason,
            val message: String,
        ) : XcodePlan()
    }

    /**
     * Analyzes [files] into an [XcodePlan] without starting `xcodebuild`.
     *
     * Pass [installedIosRuntimes] to check deployment-target compatibility (null skips the runtime check; an empty
     * list means no iOS runtime is installed).
     */
    fun analyze(
        files: XcodeFiles,
        installedIosRuntimes: List<XcodeFiles.IosVersion>? = null,
    ): XcodePlan {
        if (files.hasTuist && files.projectIgnored) {
            return XcodePlan.Placeholder(
                PlaceholderReason.TUIST,
                "Tuist generates this Xcode project and may download plugins, which the sandbox blocks. Set the check command yourself.",
            )
        }
        if (files.primaryProject == null && files.hasXcodeGen) {
            return XcodePlan.Placeholder(
                PlaceholderReason.PROJECT_NOT_GENERATED,
                "XcodeGen has not made the Xcode project yet. Run xcodegen generate, then run loop init --force.",
            )
        }
        val main = files.primaryProject
        if (main != null && files.projectIgnored && !files.hasXcodeGen) {
            return XcodePlan.Placeholder(
                PlaceholderReason.PROJECT_NOT_IN_GIT,
                "The Xcode project is not in git, so a clone does not hold it. Commit it, or set your own command.",
            )
        }
        if (files.hasPodfile && (!files.podsInClone || files.primaryWorkspace == null)) {
            return XcodePlan.Placeholder(
                PlaceholderReason.PODS_NOT_COMMITTED,
                "Pods/ or its workspace is not in git, and the sandbox closes the hosts of CocoaPods. Commit both, or set your own command.",
            )
        }
        val projects = files.parsedProjects
        if (main == null || projects == null) {
            return XcodePlan.Placeholder(
                PlaceholderReason.UNREADABLE_PROJECT,
                "Loop could not read project.pbxproj for this Xcode project. Set the check command yourself.",
            )
        }

        val name = main.name.removeSuffix(XcodeFiles.XCODEPROJ)
        val iosTargets = projects.flatMap { it.iosTargets }
        if (iosTargets.isEmpty()) {
            return XcodePlan.Placeholder(
                PlaceholderReason.NON_IOS_PLATFORM,
                "$name has no iOS target (macOS, tvOS, watchOS, or visionOS only). Set the check command yourself.",
            )
        }

        val pinned = files.pinnedPackages
        val remote = (projects.flatMap { it.remotePackages } + pinned.orEmpty()).distinctBy { it.url }
        remote.firstOrNull { !it.isPublicGitHub }?.let { unsupported ->
            return XcodePlan.Placeholder(
                PlaceholderReason.UNSUPPORTED_REMOTE_PACKAGE,
                "Loop mirrors only public https://github.com/ Swift packages, not ${withoutSecrets(
                    unsupported.url,
                )}. Set the check command yourself.",
            )
        }
        if (remote.isNotEmpty() && pinned == null) {
            return XcodePlan.Placeholder(
                PlaceholderReason.MISSING_PACKAGE_RESOLVED,
                "Remote Swift packages are listed without a committed Package.resolved. Commit Package.resolved, then run loop init --force.",
            )
        }

        val requiredIos = iosTargets.mapNotNull { it.iosDeploymentTarget }.maxOrNull()
        if (installedIosRuntimes != null && installedIosRuntimes.none { requiredIos == null || it >= requiredIos }) {
            val needed = requiredIos?.let { " (needs iOS $it)" }.orEmpty()
            return XcodePlan.Placeholder(
                PlaceholderReason.NO_MATCHING_RUNTIME,
                "This Mac has no iOS runtime that $name supports$needed. Install one in Xcode, Settings, Components.",
            )
        }

        val workspace = files.primaryWorkspace
        val apps = iosTargets.named(XcodeFiles.TargetKind.APP)
        val hasUnitTests = iosTargets.any { it.kind == XcodeFiles.TargetKind.UNIT_TEST }
        val hasUiTests = iosTargets.any { it.kind == XcodeFiles.TargetKind.UI_TEST }
        val defaultTarget =
            if (apps.isEmpty()) {
                iosTargets.named(XcodeFiles.TargetKind.FRAMEWORK).let { all -> all.firstOrNull { it == name } ?: all.singleOrNull() }
            } else {
                apps.singleOrNull() ?: apps.firstOrNull { it == name }
            }

        return XcodePlan.Ready(
            containerPath =
                files.folder.path
                    .relativize(workspace ?: main)
                    .invariantSeparatorsPathString,
            isWorkspace = workspace != null,
            usesXcodeGen = files.hasXcodeGen && files.projectIgnored,
            hasUnitTests = hasUnitTests,
            hasUiTests = hasUiTests,
            buildOnly = !hasUnitTests && !hasUiTests,
            appTargets = apps,
            sharedSchemes = files.sharedSchemes,
            defaultScheme = defaultTarget?.let(files::schemeOf),
            usesSynchronizedFolders = projects.any { it.hasSynchronizedFolders },
            requiredIosVersion = requiredIos,
            gitHubPackages = remote.map { it.url },
        )
    }

    private fun List<XcodeFiles.Target>.named(kind: XcodeFiles.TargetKind): List<String> =
        filter { it.kind == kind }.map { it.name }.distinct().sorted()

    /** The [url] of a package without the user, password and query that can hold a token, for a message. */
    private fun withoutSecrets(url: String): String = url.replace(Regex("//[^/]*@"), "//").substringBefore('?')

    /**
     * [check] with the iOS code that it does not build protected: the whole folder that holds an `.xcodeproj` or an
     * `.xcworkspace`, such as `ios/` or `iosApp/`, or the [topFiles] when one is at the top of the repository. A type whose
     * check builds files of these kinds gives no [topFiles], since each change to them would wait.
     */
    fun protectMixed(
        check: StarterCheck,
        folder: ProjectFolder,
        topFiles: List<String> = TOP_FILES,
    ): StarterCheck {
        val parents = xcodeParents(folder.path)
        val subfolders = minimalFolders(parents.filter { it.isNotEmpty() }).map { "$it/" }
        val top = "" in parents && topFiles.isNotEmpty()
        return check.withUnbuilt(
            folders = subfolders + if (top) listOf(TOP) else emptyList(),
            paths = subfolders + if (top) topFiles else emptyList(),
        )
    }

    /** The last lines of `loop init` on the [StarterCheck.unbuilt] of [check], after a yes to auto merge. */
    fun nextSteps(check: StarterCheck): List<String> {
        // Nobody knows what a typed command of another tool builds.
        val start = if (check.custom) "Your check may not build" else "The check does not build"
        val subfolders = check.unbuilt - TOP
        return listOfNotNull(
            "$start ${subfolders.joinedWith("and")}, so a change there waits for you.".takeIf { subfolders.isNotEmpty() },
            "$start the Xcode project at the top, so a change to a Swift, Objective-C, interface or settings file waits for you."
                .takeIf { TOP in check.unbuilt },
        )
    }

    /** Relative parent folders of every `.xcodeproj` or `.xcworkspace` under [root], `""` for the root itself. */
    private fun xcodeParents(root: Path): Set<String> {
        val found = mutableSetOf<String>()
        var entries = 0
        val visitor =
            object : SimpleFileVisitor<Path>() {
                private fun next(): FileVisitResult = if (++entries > MAX_ENTRIES) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE

                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (dir == root) return next()
                    if (Files.isSymbolicLink(dir)) return FileVisitResult.SKIP_SUBTREE
                    val name = dir.name
                    if (name.endsWith(".xcodeproj") || name.endsWith(".xcworkspace")) {
                        val parent = dir.parent
                        found += if (parent == root) "" else root.relativize(parent).invariantSeparatorsPathString
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return if (name.startsWith(".") || name.lowercase() in SKIPPED_DIRS) {
                        FileVisitResult.SKIP_SUBTREE
                    } else {
                        next()
                    }
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = next()
            }
        runCatching { Files.walkFileTree(root, emptySet(), MAX_DEPTH, visitor) }
        return found
    }

    /** Sorted folders with no entry already covered by an ancestor in the list. */
    private fun minimalFolders(folders: List<String>): List<String> {
        val kept = mutableListOf<String>()
        for (folder in folders.sorted()) {
            if (kept.none { folder.startsWith("$it/") }) kept += folder
        }
        return kept
    }

    /** Why the typed [command] gets no auto merge, when it or a script that it runs names `xcodebuild`, or null. */
    fun noAutoMerge(
        command: String,
        folder: ProjectFolder,
    ): String? {
        val scripts = folder.scripts(command).asSequence().map { runCatching { it.readText() }.getOrDefault("") }
        if ((sequenceOf(command) + scripts).none(XCODEBUILD::containsMatchIn)) return null
        return "Auto merge is off: your check uses xcodebuild, and a check that uses a simulator does not run fully in the sandbox."
    }

    /** `xcodebuild` as a program, at any path, and not as a part of another name. */
    private val XCODEBUILD = Regex("""(?<![\w.-])xcodebuild(?![\w/-]|\.\w)""")

    /** The top of the repository, in [StarterCheck.unbuilt]. */
    private const val TOP = ""

    /** The files of an Xcode project at the top, whose folder also holds the code that the check builds. */
    private val TOP_FILES =
        listOf(
            "**/*.swift",
            "**/*.h",
            "**/*.m",
            "**/*.mm",
            "**/*.storyboard",
            "**/*.xib",
            "**/*.plist",
            "**/*.entitlements",
            "**/*.xcconfig",
        )

    /** A bundle is found above this level only: the walk does not enter a folder at its last level. */
    private const val MAX_DEPTH = 6
    private const val MAX_ENTRIES = 20_000

    /** Not `packages`, which holds the apps of a Node or a Dart monorepo. */
    private val SKIPPED_DIRS =
        setOf(
            "bin",
            "build",
            "carthage",
            "deps",
            "deriveddata",
            "dist",
            "extern",
            "external",
            "node_modules",
            "obj",
            "out",
            "pods",
            "target",
            "third_party",
            "vendor",
        )
}
