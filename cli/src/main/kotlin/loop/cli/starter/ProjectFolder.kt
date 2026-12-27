package loop.cli.starter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import loop.cli.Host
import loop.cli.InitCommand
import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/** The folder `loop init` runs in, as a [ProjectType] reads it, and the machine around it. */
internal class ProjectFolder(
    val path: Path,
    val host: Host,
    /** Installed iOS simulator runtimes on this Mac, or null to skip the runtime check. */
    val iosRuntimes: () -> List<XcodeFiles.IosVersion>?,
    /** The executable of a name on the `PATH`, or null. */
    val tool: (name: String) -> Path?,
) {
    constructor(path: Path, host: Host, tool: (name: String) -> Path?) : this(path, host, { null }, tool)

    /** The names of the files and folders at the top. */
    val names: Set<String> = runCatching { path.listDirectoryEntries().map { it.name }.toSet() }.getOrDefault(emptySet())

    /** Whether the check runs under Seatbelt. */
    val sandboxed: Boolean = InitCommand.isMac(host)

    /** The text of the file [name], or null when it cannot be read. */
    fun text(name: String): String? = runCatching { path.resolve(name).readText() }.getOrNull()

    private val checks = mutableMapOf<ProjectType, StarterCheck?>()

    /** The check of [type] here, worked out once: a type asks for those after it. */
    fun checkOf(type: ProjectType): StarterCheck? {
        if (type !in checks) checks[type] = type.check(this)
        return checks[type]
    }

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
                    !Files.isSymbolicLink(file.toPath()) &&
                    (holding == null || holding(runCatching { file.readText() }.getOrDefault("")))
            }.map { it.toPath() }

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

    private companion object {
        const val MAX_DEPTH = 6
        val SKIPPED = setOf("node_modules", "vendor", "venv", "env", "build", "dist", "out", "target", "__pycache__")
    }
}

/** Whether [path], as a build file of the project's top folder names it, is outside that folder. */
internal fun leavesProject(path: String): Boolean =
    runCatching { Path.of(path).normalize() }.getOrNull()?.let { it.isAbsolute || it.startsWith("..") } == true

/** The folders of the executable [tool] under the home folder, as `~/...`: its own and its real file's. */
internal fun Host.toolFolders(tool: Path): List<String> =
    listOfNotNull(tool.parent, runCatching { tool.toRealPath().parent }.getOrNull()).mapNotNull(::underHome)

/** Whether [file], its link followed, is a program built for macOS and not a script. False when it cannot be read. */
internal fun isMachO(file: Path): Boolean {
    val start = runCatching { Files.newInputStream(file).use { it.readNBytes(Int.SIZE_BYTES) } }.getOrNull() ?: return false
    return HexFormat.of().formatHex(start) in MACH_O_STARTS
}

/** How a Mach-O file starts: 64 bit, then universal with 32 bit and with 64 bit offsets. */
private val MACH_O_STARTS = setOf("cffaedfe", "cafebabe", "cafebabf")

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
internal fun yamlValue(text: String): String = if (PLAIN_PATH.matches(text)) text else yamlQuoted(text)

/** [text] as a YAML string, quoted unless it is a plain word no YAML reader takes for a number, a boolean or null. */
internal fun yamlWord(text: String): String = if (YAML_WORD.matches(text) && text.lowercase() !in YAML_KEYWORDS) text else yamlQuoted(text)

/** [text] as a YAML string in double quotes. */
internal fun yamlQuoted(text: String): String = "\"${yamlEscaped(text)}\""

/** [text] for a YAML string in double quotes, on one line: a name of a file may hold a line break. */
internal fun yamlEscaped(text: String): String =
    LINE_BREAK_OR_CONTROL.replace(text.replace("\\", "\\\\").replace("\"", "\\\"")) { "\\u%04x".format(it.value.single().code) }

/** [text] for a YAML comment, which a line break would end. */
internal fun yamlComment(text: String): String = LINE_BREAK_OR_CONTROL.replace(text, " ")

/** [text] as one word of a shell. */
internal fun shellWord(text: String): String = if (SHELL_WORD.matches(text)) text else "'${text.replace("'", "'\\''")}'"

/** The JSON object of a file at the top, or null when there is none. Comments are allowed, as in `deno.jsonc`. */
internal fun ProjectFolder.json(name: String): JsonObject? =
    runCatching { LENIENT.parseToJsonElement(text(name).orEmpty()) as? JsonObject }.getOrNull()

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

/** The `scripts` of a `package.json` or a `composer.json`. */
internal fun JsonObject.scripts(): JsonObject? = get("scripts") as? JsonObject

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
private val LENIENT =
    Json {
        allowComments = true
        allowTrailingComma = true
    }

/** The control characters and the line breaks of YAML. */
private val LINE_BREAK_OR_CONTROL = Regex("[\\u0000-\\u001F\\u007F-\\u009F\\u2028\\u2029]")

private val SHELL_WORD = Regex("[A-Za-z0-9_./=-]+")

private val YAML_WORD = Regex("[A-Za-z][A-Za-z0-9_./-]*")

private val YAML_KEYWORDS = setOf("true", "false", "yes", "no", "on", "off", "y", "n", "null")

private val PLAIN_PATH = Regex("~?/[A-Za-z0-9_./~+-]*")
