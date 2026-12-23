package loop.cli.starter

import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * A C or C++ project of CMake, with the project's own presets when one tests here. The build folder must be one git does
 * not see: a file it lists, once the agent ran the check, refutes the result. CTest finds the tests of the top file alone,
 * and passes with none unless told not to.
 */
internal object CMakeProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        if (LISTS !in folder.names) return null
        val preset = CMakePresets.command(folder)
        val tested = preset != null || TESTS.containsMatchIn(withoutStrings(withoutComments(folder.text(LISTS).orEmpty())))
        val sources = folder.filesNamed { it == LISTS || it.endsWith(".cmake") }.joinToString("\n") { withoutComments(it.projectText()) }
        val archives = GITHUB_URL.containsMatchIn(sources)
        val closed = if (archives || GITHUB_GIT.containsMatchIn(sources)) gitHub(archives) else null
        val git = if (closed != null && folder.sandboxed) "$NO_GIT_CONFIG && " else ""
        val command = "$git${preset ?: plain(folder)} --output-on-failure --no-tests=error"
        val cmake = cmakeFolders(folder)
        val outside = PACKAGE_MANAGERS.entries.firstOrNull { it.key in folder.names }?.value
        return StarterCheck(
            command.takeIf { tested && outside == null },
            comment =
                when {
                    outside != null ->
                        listOf(
                            "The dependencies come from $outside, which gets and builds them in folders outside the project, from",
                            "hosts that the sandbox closes. Set the check command, one that installs them first, then such as",
                            command,
                        )
                    !tested ->
                        listOf(
                            "$LISTS turns no tests on, so CTest finds none. Add enable_testing() and a test, then set the check command:",
                            command,
                        )
                    else -> emptyList()
                },
            sandbox =
                SandboxSetup(
                    readHome = cmake,
                    readHomeNames = listOf("CMake").filter { cmake.isNotEmpty() },
                ) +
                    (closed?.setup ?: SandboxSetup()),
            nextSteps = if (closed != null && folder.sandboxed) listOf(closed.step) else emptyList(),
            runsTool = StarterCheck.uses("cmake", "ctest"),
            protectedPaths = PROTECTED,
        )
    }

    /** The commands with no preset, in `build` when git ignores it, else in a folder that ignores itself. */
    private fun plain(folder: ProjectFolder): String {
        val ignored = folder.ignored().any(IGNORED_BUILD::matches)
        val build = if (ignored) "build" else "build-loop"
        val make = if (ignored) "" else "mkdir -p $build && echo '*' > $build/.gitignore && "
        return "${make}cmake -S . -B $build && cmake --build $build && ctest --test-dir $build"
    }

    private fun gitHub(archives: Boolean) =
        GitHubClosed(
            "The CMake dependencies",
            // An archive or a release of GitHub is served by another host.
            listOf(GitHubClosed.GITHUB) +
                if (archives) listOf("codeload.github.com:443", "release-assets.githubusercontent.com:443") else emptyList(),
            listed = false,
        )

    /** The folders of a `cmake` under the home folder, and its modules, `share/cmake-<version>` beside its `bin`. */
    private fun cmakeFolders(folder: ProjectFolder): List<String> {
        val cmake = folder.tool("cmake") ?: return emptyList()
        val share = runCatching { cmake.toRealPath().parent.resolveSibling("share") }.getOrNull()
        val modules = share?.let { runCatching { it.listDirectoryEntries("cmake-*").sortedBy(Path::name) }.getOrNull() }.orEmpty()
        return (folder.host.toolFolders(cmake) + modules.mapNotNull(folder.host::underHome)).distinct().map(::yamlValue)
    }

    /** [text] without its comments. A `#` in a string starts none. */
    private fun withoutComments(text: String): String = STRING_OR_COMMENT.replace(text) { if (it.value.startsWith('"')) it.value else " " }

    private fun withoutStrings(cmake: String): String = STRING_OR_COMMENT.replace(cmake, "\"\"")

    /** What steers the build and the tests, with the files that the presets include and those of the package managers. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/CMakeLists.txt",
                "**/*.cmake",
                "**/*.cmake.in",
                "**/*presets.json",
                "**/vcpkg.json",
                "**/vcpkg-configuration.json",
                "**/conanfile.txt",
                "**/conanfile.py",
                "**/conan.lock",
            )

    private const val LISTS = "CMakeLists.txt"

    private val PACKAGE_MANAGERS = mapOf("vcpkg.json" to "vcpkg", "conanfile.txt" to "Conan", "conanfile.py" to "Conan")

    private val STRING_OR_COMMENT = Regex(""""(?:[^"\\]|\\[\s\S])*+"|#\[(=*)\[[\s\S]*?]\1]|#[^\n]*""")
    private val TESTS = Regex("""\b(?:enable_testing\s*\(|include\s*\(\s*CTest\s*\))""", RegexOption.IGNORE_CASE)

    /** A line of `.gitignore` for a folder named `build` at the top. */
    private val IGNORED_BUILD = Regex("""(?:\*\*/|/)?(?:build|\[Bb]uild)\*?/?""")

    private val GITHUB_URL = Regex("""(?<!\w)URL\s+"?https?://(?:www\.)?github\.com/""")
    private val GITHUB_GIT = Regex("""\bGIT_REPOSITORY\s+"?[^\s")]*\bgithub\.com[/:]|\bGITHUB_REPOSITORY\s|\(\s*"gh:""")
}
