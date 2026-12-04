package loop.core.architecture

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Loop-244: no main source of any module deletes a folder through `java.io.File.deleteRecursively`, which follows a link
 * to a folder and deletes what it points to. Loop deletes host side, unsandboxed, folders a sandboxed process can write,
 * so a planted link would make it delete the owner's files. The replacement is `kotlin.io.path.deleteRecursively`
 * (with `@OptIn(ExperimentalPathApi::class)`), which deletes a link itself and never follows it, behind a
 * `LinkOption.NOFOLLOW_LINKS` check. See "Host side deletes and writes never follow a link" in
 * `docs/spec-decisions.md`.
 *
 * The scan reads text, not types. It fails on `deleteRecursively` called on `toFile()` or on `File(...)`, even across
 * lines, and on any `deleteRecursively` call in a file that does not import `kotlin.io.path.deleteRecursively` (or all
 * of `kotlin.io.path`), since only `java.io.File`'s then resolves. What it cannot see: a file that imports the path one
 * and also calls the `File` one on a variable of type `File` or on a `File(...)` whose arguments hold parentheses (both
 * resolve there), a call through a function reference
 * (`File::deleteRecursively`) or a wrapper defined elsewhere, and the other `File` walks that follow links
 * (`walkBottomUp`, `walkTopDown`). A comment that quotes a failing call fails too: reword it.
 */
class LinkSafeDeleteTest {
    /** A call site the scan flags but that deletes only a folder no sandboxed process can write. */
    private data class Allowed(
        /** The source file, relative to the repository root. */
        val file: String,
        /** Text of the flagged line that names the call. */
        val call: String,
        /** The folder it deletes and why no sandboxed process can write it, in one line. */
        val reason: String,
    )

    /** Empty: every call site uses the link safe delete. An entry needs a concrete reason it cannot. */
    private val allowList: List<Allowed> = emptyList()

    /** The repository root: Gradle runs a module's tests with the module folder as working directory. */
    private val root: Path = Path.of("").toAbsolutePath().parent

    @Test
    fun `no main source deletes a folder through java io File deleteRecursively`() {
        val found =
            mainSources().flatMap { (file, text) -> violations(file, text) }.filterNot { violation ->
                allowList.any { it.file == violation.file && violation.line.contains(it.call) }
            }
        assertTrue(
            found.isEmpty(),
            "java.io.File.deleteRecursively follows links; use kotlin.io.path.deleteRecursively behind a NOFOLLOW_LINKS " +
                "check, or add the call site to the allow list with the reason no sandboxed process can write the folder:\n" +
                found.joinToString("\n") { "  ${it.file}:${it.number}: ${it.line}" },
        )
    }

    @Test
    fun `each allow list entry names a call site the scan still flags`() {
        val found = mainSources().flatMap { (file, text) -> violations(file, text) }
        val stale = allowList.filterNot { allowed -> found.any { it.file == allowed.file && it.line.contains(allowed.call) } }
        assertTrue(stale.isEmpty(), "allow list entries that match no call site, remove them: $stale")
        allowList.forEach { assertTrue(it.reason.isNotBlank(), "the allow list entry of ${it.file} gives no reason") }
    }

    @Test
    fun `the scan reads the main sources of every module from the repository root`() {
        assertTrue(root.resolve("settings.gradle.kts").exists(), "$root is not the repository root")
        val files = mainSources().map { it.first }
        if (files.isEmpty()) fail("the scan found no main sources under $root")
        val modules = files.map { it.substringBefore("/src/main/kotlin/") }.toSet()
        listOf("spec-core", "cli", "plugin-api", "plugins/runner-claude-code", "plugins/tracker-github").forEach {
            assertTrue(it in modules, "the scan missed the module $it, it found $modules")
        }
        assertTrue(files.none { "/src/test/" in it }, "the scan read test sources")
    }

    @Test
    fun `the scan flags java io File deleteRecursively and passes kotlin io path deleteRecursively`() {
        val pathImport = "import kotlin.io.path.deleteRecursively\n"
        val flagged =
            listOf(
                "fun f(p: Path) {\n    p.toFile().deleteRecursively()\n}",
                pathImport + "fun f(p: Path) {\n    p.toFile().deleteRecursively()\n}",
                pathImport + "fun f(p: Path) =\n    p\n        .toFile()\n        .deleteRecursively()\n",
                pathImport + "fun f(p: String) = File(p).deleteRecursively()",
                pathImport + "fun f(p: String) = java.io.File(p, \"x\").deleteRecursively()",
                "fun f(file: File) = file.deleteRecursively()",
                "import kotlin.io.path.exists\nfun f(file: File) = file.deleteRecursively()",
            )
        flagged.forEach { assertEquals(1, violations("Example.kt", it).size, "not flagged:\n$it") }
        assertEquals(5, violations("Example.kt", flagged[2]).single().number, "the line of the call, after the import")

        val passed =
            listOf(
                pathImport + "@OptIn(ExperimentalPathApi::class)\nfun f(p: Path) {\n" +
                    "    if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) p.deleteRecursively()\n}",
                "import kotlin.io.path.*\nfun f(p: Path) = p.deleteRecursively()",
                "fun f(p: Path) = p.toFile().delete()",
            )
        passed.forEach { assertEquals(emptyList(), violations("Example.kt", it), "flagged:\n$it") }
    }

    private data class Violation(
        val file: String,
        val number: Int,
        val line: String,
    )

    /** The `java.io.File.deleteRecursively` calls of [text], the source [file]. */
    private fun violations(
        file: String,
        text: String,
    ): List<Violation> {
        val pathImported = PATH_IMPORT.containsMatchIn(text)
        val starts =
            FILE_CALL.findAll(text).map { it.range.last } +
                if (pathImported) emptySequence() else ANY_CALL.findAll(text).map { it.range.last }
        val lines = text.lines()
        return starts
            .map { end -> text.substring(0, end).count { it == '\n' } }
            .distinct()
            .sorted()
            .map { index -> Violation(file, index + 1, lines[index].trim()) }
            .toList()
    }

    /** Each `.kt` file under a module's `src/main/kotlin`, its path relative to [root] and its text. */
    private fun mainSources(): List<Pair<String, String>> {
        val sources = mutableListOf<Path>()
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val name = dir.fileName?.toString() ?: return FileVisitResult.CONTINUE
                    if (dir != root && (name.startsWith(".") || name in SKIPPED)) return FileVisitResult.SKIP_SUBTREE
                    if (name != "src") return FileVisitResult.CONTINUE
                    val kotlin = dir.resolve("main").resolve("kotlin")
                    if (kotlin.isDirectory()) {
                        Files.walk(kotlin).use { walk -> walk.filter { it.extension == "kt" }.forEach(sources::add) }
                    }
                    return FileVisitResult.SKIP_SUBTREE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = throw exc
            },
        )
        return sources.sorted().map { root.relativize(it).invariantSeparatorsPathString to it.readText() }
    }

    private companion object {
        /** Folders that hold no module's sources: build output and dependencies. */
        val SKIPPED = setOf("build", "node_modules", "out")

        /** An import of the link safe delete, by name or with all of `kotlin.io.path`. */
        val PATH_IMPORT = Regex("""^\s*import\s+kotlin\.io\.path\.(deleteRecursively|\*)\s*$""", RegexOption.MULTILINE)

        /** `deleteRecursively` called on `toFile()` or on a `File(...)`, a line break allowed before the dot. */
        val FILE_CALL = Regex("""(toFile\(\)|\bFile\([^()]*\))\s*\.\s*deleteRecursively\s*\(""")

        /** Any call of `deleteRecursively`. */
        val ANY_CALL = Regex("""\.\s*deleteRecursively\s*\(""")
    }
}
