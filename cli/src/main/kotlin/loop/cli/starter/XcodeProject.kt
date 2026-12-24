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
     * Protects the iOS code that another project type's check does not build: the whole folder holding an `.xcodeproj` or
     * `.xcworkspace` (such as `ios/` or `iosApp/`), or Swift and Objective-C source files when the Xcode project sits at
     * the top of the repository. Also adds a clear line to [StarterCheck.nextSteps] on macOS.
     */
    fun protectMixed(
        check: StarterCheck,
        folder: ProjectFolder,
    ): StarterCheck {
        val parents = xcodeParents(folder.path)
        if (parents.isEmpty()) return check
        val atRoot = "" in parents
        val subfolders = minimalFolders(parents.filter { it.isNotEmpty() })
        val extraPaths = subfolders.map { "$it/" } + if (atRoot) ROOT_SOURCES else emptyList()
        val extraSteps =
            if (folder.sandboxed) {
                buildList {
                    if (subfolders.isNotEmpty()) {
                        val shown = subfolders.map { "$it/" }.joinedWith("and")
                        add("The check does not build $shown, so a change there waits for you.")
                    }
                    if (atRoot) {
                        add(
                            "The check does not build the Xcode project at the top, so a change to its Swift or Objective-C " +
                                "files waits for you.",
                        )
                    }
                }
            } else {
                emptyList()
            }
        return check.withExtra(extraPaths, extraSteps)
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

    private val ROOT_SOURCES = listOf("**/*.swift", "**/*.m", "**/*.mm")
    private const val MAX_DEPTH = 4
    private const val MAX_ENTRIES = 20_000
    private val SKIPPED_DIRS =
        setOf(
            "bin",
            "build",
            "deps",
            "deriveddata",
            "dist",
            "extern",
            "external",
            "node_modules",
            "obj",
            "out",
            "packages",
            "pods",
            "target",
            "third_party",
            "vendor",
        )
}
