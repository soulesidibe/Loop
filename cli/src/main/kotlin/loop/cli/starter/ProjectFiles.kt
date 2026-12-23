package loop.cli.starter

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.fileSize
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * The files of the project whose name [named] takes, sorted, for a type whose tests or dependencies are named below the
 * top. The walk is bounded: the first [MAX_DEPTH] levels and [MAX_ENTRIES] entries, and no output, hidden or vendored
 * folder.
 */
internal fun ProjectFolder.filesNamed(named: (name: String) -> Boolean): List<Path> {
    val found = mutableListOf<Path>()
    var entries = 0
    val visitor =
        object : SimpleFileVisitor<Path>() {
            private fun next(): FileVisitResult = if (++entries > MAX_ENTRIES) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE

            override fun preVisitDirectory(
                dir: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult =
                if (dir != path && (dir.name.startsWith(".") || dir.name.lowercase() in SKIPPED)) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    next()
                }

            override fun visitFile(
                file: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult {
                if (attrs.isRegularFile && named(file.name)) found.add(file)
                return next()
            }

            override fun visitFileFailed(
                file: Path,
                exc: IOException,
            ): FileVisitResult = next()
        }
    runCatching { Files.walkFileTree(path, emptySet(), MAX_DEPTH, visitor) }
    return found.sorted()
}

/** The patterns of the `.gitignore` at the top, without comments and exceptions. */
internal fun ProjectFolder.ignored(): List<String> = gitignore().filter { it[0] != '!' }

private fun ProjectFolder.gitignore(): List<String> =
    text(".gitignore")
        .orEmpty()
        .lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && it[0] != '#' }

/** Whether the file [name] at the top is there and git does not ignore it, so that a clone holds it too. */
internal fun ProjectFolder.inClone(name: String): Boolean = name in names && inClone(path.resolve(name))

/** Whether the `.gitignore` at the top ignores neither [file] nor a folder above it. As in git, the last pattern wins. */
internal fun ProjectFolder.inClone(file: Path): Boolean {
    val relative = path.relativize(file)
    val patterns = gitignore()
    return (1..relative.nameCount).none { depth ->
        val part = relative.subpath(0, depth)
        val isFolder = depth < relative.nameCount
        val last = patterns.lastOrNull { (isFolder || !it.endsWith("/")) && gitGlob(it.removePrefix("!"))?.matches(part) == true }
        last != null && last[0] != '!'
    }
}

/** The paths that a [pattern] of `.gitignore` names, or null when Java cannot read it. One with no `/` names any depth. */
private fun gitGlob(pattern: String): PathMatcher? {
    val name = pattern.trimEnd('/')
    val anywhere = name.startsWith("**/") || '/' !in name
    val glob = if (anywhere) "{,**/}${name.removePrefix("**/")}" else name.removePrefix("/")
    return runCatching { FileSystems.getDefault().getPathMatcher("glob:$glob") }.getOrNull()
}

/** The text of this file, empty when it cannot be read or is too large for one a person writes. */
internal fun Path.projectText(): String = runCatching { if (fileSize() > MAX_BYTES) "" else readText() }.getOrDefault("")

/** Keeps git off the user's `~/.gitconfig`, which the sandbox closes and git stops on. */
internal const val NO_GIT_CONFIG = "export GIT_CONFIG_GLOBAL=/dev/null"

private const val MAX_DEPTH = 6
private const val MAX_ENTRIES = 20_000
private const val MAX_BYTES = 1_000_000L

private val SKIPPED =
    setOf("bin", "build", "deps", "extern", "external", "node_modules", "obj", "out", "packages", "target", "third_party", "vendor")
