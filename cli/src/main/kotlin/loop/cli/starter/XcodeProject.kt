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
