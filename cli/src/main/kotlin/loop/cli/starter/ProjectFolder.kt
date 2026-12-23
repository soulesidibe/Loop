package loop.cli.starter

import loop.cli.Host
import loop.cli.InitCommand
import java.nio.file.Path
import kotlin.io.path.exists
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

    /**
     * The folders under the home folder that the tool [name] of the `PATH` needs, as YAML values: [Host.toolFolders] and
     * the whole [Host.installFolder] of [mark]. Empty for a tool that is not there or is outside the home folder.
     */
    fun installation(
        name: String,
        mark: String,
    ): List<String> {
        val path = tool(name) ?: return emptyList()
        return (host.toolFolders(path) + listOfNotNull(host.installFolder(path, mark))).distinct().map(::yamlValue)
    }
}

/** Whether [path], as a build file of the project's top folder names it, is outside that folder. */
internal fun leavesProject(path: String): Boolean =
    runCatching { Path.of(path).normalize() }.getOrNull()?.let { it.isAbsolute || it.startsWith("..") } == true

/** The folders of the executable [tool] under the home folder, as `~/...`: its own and its real file's. */
internal fun Host.toolFolders(tool: Path): List<String> =
    listOfNotNull(tool.parent, runCatching { tool.toRealPath().parent }.getOrNull()).mapNotNull(::underHome)

/**
 * The folder [tool] is installed in, as `~/...`, when its real file is `<folder>/bin/<tool>` under the home folder and one
 * of [marks] is beside that `bin`. The marks keep a script in `~/.local/bin` from opening all of `~/.local`.
 */
internal fun Host.installFolder(
    tool: Path,
    vararg marks: String,
): String? {
    val bin = runCatching { tool.toRealPath().parent }.getOrNull()?.takeIf { it.name == "bin" } ?: return null
    return bin.parent?.takeIf { folder -> marks.any { folder.resolve(it).exists() } }?.let(::underHome)
}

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
