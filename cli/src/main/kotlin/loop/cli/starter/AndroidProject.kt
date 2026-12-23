package loop.cli.starter

import loop.cli.Host
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Loop-552: a Gradle project with an Android module. A build file of the project applies `com.android.application` or
 * `com.android.library`, by its id or by a version catalog alias of `gradle/` that resolves to one of them, or a module
 * holds `src/main/AndroidManifest.xml`. Only the first [MAX_DEPTH] levels are read, and no output, hidden or dependency
 * folder.
 *
 * The check runs the unit tests of the debug variant, not `build`, which also runs lint on code an issue does not touch
 * and signs with the debug keystore of `~/.android`.
 */
internal object AndroidProject : ProjectType {
    private const val DEFAULT_SDK = "~/Library/Android/sdk"
    private val PLUGIN_IDS = setOf("com.android.application", "com.android.library")
    private val BUILD_FILES = setOf("build.gradle", "build.gradle.kts")
    private val SKIPPED = setOf("build", "node_modules", "out")
    private const val MAX_DEPTH = 6
    private const val CATALOG_SUFFIX = ".versions.toml"

    private val ALIAS = Regex("""alias\(\s*([A-Za-z0-9_]+)\.plugins\.([A-Za-z0-9_.]+)\s*\)""")
    private val SECTION = Regex("""^\s*\[([^\]]+)]\s*$""")
    private val ENTRY = Regex("""^\s*([A-Za-z0-9_.-]+)\s*=\s*(.+)$""")
    private val TABLE_ID = Regex("""\bid\s*=\s*["']([^"']+)["']""")
    private val STRING_ID = Regex("""^["']([^"':]+)(?::[^"']*)?["']""")

    override fun check(folder: ProjectFolder): StarterCheck? {
        if (!GradleProject.isIn(folder) || !detect(folder.path)) return null
        return StarterCheck(
            "./gradlew --no-daemon testDebugUnitTest",
            comment =
                listOf(
                    "The unit tests of the debug variant. ./gradlew build also runs lint, which can fail on code",
                    "an issue does not touch.",
                ),
            sandbox = sandbox(sdk(folder.host)),
            runsTool = GradleProject.RUNS_WRAPPER,
        )
    }

    /** The setup of Gradle, with the Android SDK in [sdk] and an Android home on top. */
    private fun sandbox(sdk: String): SandboxSetup {
        val gradle = GradleProject.SANDBOX
        return SandboxSetup(
            comment = gradle.comment,
            env =
                gradle.env +
                    listOf(
                        "# The Android SDK: the sandboxed builds do not get your own ANDROID_HOME.",
                        "ANDROID_HOME: $sdk",
                        "# An Android home of their own, so no agent writes ~/.android, where the debug keystore is.",
                        "ANDROID_USER_HOME: ~/.android-loop",
                    ),
            writable = gradle.writable + "~/.android-loop",
            readOnly = gradle.readOnly,
            readHome = gradle.readHome + sdk,
            readHomeNames = gradle.readHomeNames + "the Android SDK",
            hosts =
                gradle.hosts +
                    listOf(
                        "# Google's Maven, for the Android Gradle Plugin and the AndroidX libraries.",
                        "dl.google.com:443",
                        "maven.google.com:443",
                    ),
        )
    }

    /**
     * The Android SDK folder, from `ANDROID_HOME`, else `ANDROID_SDK_ROOT`, else the default of Android Studio on macOS,
     * as `~/...` when it is under the home folder, quoted when YAML would not read it plain.
     */
    private fun sdk(host: Host): String {
        val given = host.env("ANDROID_HOME") ?: host.env("ANDROID_SDK_ROOT") ?: return DEFAULT_SDK
        val absolute = runCatching { Path(given).toAbsolutePath().normalize() }.getOrNull() ?: return DEFAULT_SDK
        return yamlPath(if (absolute.startsWith(host.home) && absolute != host.home) "~/${host.home.relativize(absolute)}" else "$absolute")
    }

    private fun detect(folder: Path): Boolean {
        val buildFiles = mutableListOf<Path>()
        var manifest = false
        try {
            Files.walkFileTree(
                folder,
                emptySet(),
                MAX_DEPTH,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        val name = dir.fileName?.toString().orEmpty()
                        return if (dir != folder && (name.startsWith(".") || name in SKIPPED)) {
                            FileVisitResult.SKIP_SUBTREE
                        } else {
                            FileVisitResult.CONTINUE
                        }
                    }

                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        val name = file.fileName.toString()
                        if (name in BUILD_FILES) buildFiles.add(file)
                        if (name == "AndroidManifest.xml" && file.parent.endsWith(Path("src", "main"))) manifest = true
                        return if (manifest) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: Path,
                        exc: IOException,
                    ): FileVisitResult = FileVisitResult.CONTINUE
                },
            )
        } catch (e: IOException) {
            return false
        }
        if (manifest) return true
        val aliases by lazy { catalogAliases(folder) }
        return buildFiles.any { file ->
            val text = runCatching { file.readText() }.getOrDefault("")
            PLUGIN_IDS.any { it in text } ||
                ALIAS.findAll(text).any { match ->
                    val (catalog, accessor) = match.destructured
                    aliases[catalog]?.contains(accessor.normalized()) == true
                }
        }
    }

    /** The plugin aliases of each catalog under `gradle/` that resolve to an Android plugin, by catalog name, normalized. */
    private fun catalogAliases(folder: Path): Map<String, Set<String>> {
        val catalogs =
            runCatching {
                folder.resolve("gradle").listDirectoryEntries().filter { it.name.endsWith(CATALOG_SUFFIX) }
            }.getOrDefault(emptyList())
        return catalogs.associate { catalog ->
            val text = runCatching { catalog.readText() }.getOrDefault("")
            catalog.name.removeSuffix(CATALOG_SUFFIX) to androidAliases(text)
        }
    }

    private fun androidAliases(toml: String): Set<String> {
        var section = ""
        val aliases = mutableSetOf<String>()
        toml.lines().forEach { line ->
            SECTION.matchEntire(line)?.let {
                section = it.groupValues[1].trim()
                return@forEach
            }
            if (section != "plugins") return@forEach
            val entry = ENTRY.matchEntire(line) ?: return@forEach
            val (key, value) = entry.destructured
            val id = TABLE_ID.find(value)?.groupValues?.get(1) ?: STRING_ID.find(value.trim())?.groupValues?.get(1)
            if (id in PLUGIN_IDS) aliases += key.normalized()
        }
        return aliases
    }

    /** A catalog alias as its accessor: Gradle turns `-` and `_` into `.`. */
    private fun String.normalized(): String = replace('-', '.').replace('_', '.')
}
