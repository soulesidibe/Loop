package loop.cli.starter

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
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
internal fun ProjectFolder.ignored(): List<String> =
    text(".gitignore")
        .orEmpty()
        .lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && it[0] !in "#!" }

/** Whether the file [name] at the top is there and git does not ignore it, so that a clone holds it too. */
internal fun ProjectFolder.inClone(name: String): Boolean =
    name in names && ignored().none { it.removePrefix("**/").removePrefix("/") in setOf(name, "*.${name.substringAfterLast('.')}") }

/** The text of this file, empty when it cannot be read or is too large for one a person writes. */
internal fun Path.projectText(): String = runCatching { if (fileSize() > MAX_BYTES) "" else readText() }.getOrDefault("")

/** [text] as one word of a shell command, in single quotes when it needs them. */
internal fun shellWord(text: String): String = if (PLAIN_WORD.matches(text)) text else "'" + text.replace("'", "'\\''") + "'"

/** Keeps git off the user's `~/.gitconfig`, which the sandbox closes and git stops on. */
internal const val NO_GIT_CONFIG = "export GIT_CONFIG_GLOBAL=/dev/null"

private const val MAX_DEPTH = 6
private const val MAX_ENTRIES = 20_000
private const val MAX_BYTES = 1_000_000L

private val SKIPPED =
    setOf("bin", "build", "deps", "extern", "external", "node_modules", "obj", "out", "packages", "target", "third_party", "vendor")

private val PLAIN_WORD = Regex("[A-Za-z0-9_./+=:,@%][A-Za-z0-9_./+=:,@%-]*")
