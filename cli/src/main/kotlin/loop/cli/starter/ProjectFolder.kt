package loop.cli.starter

import loop.cli.Host
import loop.cli.InitCommand
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/** The folder `loop init` runs in, as a [ProjectType] reads it, and the machine around it. */
internal class ProjectFolder(
    val path: Path,
    val host: Host,
    /** The executable of a name on the `PATH`, or null. */
    val tool: (name: String) -> Path?,
) {
    /** The names of the files and folders at the top. */
    val names: Set<String> = runCatching { path.listDirectoryEntries().map { it.name }.toSet() }.getOrDefault(emptySet())

    /** Whether the check runs under Seatbelt. */
    val sandboxed: Boolean = InitCommand.isMac(host)

    /** The text of the file [name], or null when it cannot be read. */
    fun text(name: String): String? = runCatching { path.resolve(name).readText() }.getOrNull()

    /** The folders under the home folder that hold the executable [name] of the `PATH`, as YAML values, empty for none. */
    fun toolFolders(name: String): List<String> = tool(name)?.let(host::toolFolders).orEmpty().map(::yamlValue)

    /** Whether [files] finds one. */
    fun holdsFile(
        holding: ((text: String) -> Boolean)? = null,
        matching: (name: String) -> Boolean,
    ): Boolean = files(holding, matching).any()

    /**
     * The files whose name is [matching] and whose text is [holding] in the first [MAX_DEPTH] levels, outside the hidden
     * folders and those of dependencies and outputs.
     */
    fun files(
        holding: ((text: String) -> Boolean)? = null,
        matching: (name: String) -> Boolean,
    ): Sequence<Path> =
        path
            .toFile()
            .walkTopDown()
            .maxDepth(MAX_DEPTH)
            .onEnter { it.toPath() == path || (!it.name.startsWith(".") && it.name !in SKIPPED && !Files.isSymbolicLink(it.toPath())) }
            .filter { file ->
                matching(file.name) &&
                    file.isFile &&
                    (holding == null || holding(runCatching { file.readText() }.getOrDefault("")))
            }.map { it.toPath() }

    private companion object {
        const val MAX_DEPTH = 6
        val SKIPPED = setOf("node_modules", "vendor", "venv", "env", "build", "dist", "out", "target", "__pycache__")
    }
}

/** The folders of the executable [tool] under the home folder, as `~/...`: its own and its real file's. */
internal fun Host.toolFolders(tool: Path): List<String> =
    listOfNotNull(tool.parent, runCatching { tool.toRealPath().parent }.getOrNull()).mapNotNull(::underHome)

/** [folder] as `~/...` when it is under the home folder, else null. The home may be reached through a link. */
internal fun Host.underHome(folder: Path): String? {
    val absolute = folder.toAbsolutePath().normalize()
    return listOf(home, runCatching { home.toRealPath() }.getOrDefault(home))
        .firstOrNull { absolute.startsWith(it) && absolute != it }
        ?.let { "~/${it.relativize(absolute)}" }
}

/** [text] as a YAML value: a path of plain characters as it is, all else in quotes, so YAML reads no number or boolean. */
internal fun yamlValue(text: String): String = if (PLAIN_PATH.matches(text)) text else "\"${yamlEscaped(text)}\""

/** [text] for a YAML string in double quotes. */
internal fun yamlEscaped(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"")

private val PLAIN_PATH = Regex("~?/[A-Za-z0-9_./~+-]*")
