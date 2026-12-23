package loop.cli.starter

import loop.core.verify.ProtectedPaths
import loop.core.workflow.AutoMergeConfig
import java.nio.file.Path
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

/**
 * The protected paths for the scripts of this repository that a typed [command] runs, such as `check.sh` for
 * `./check.sh`, without those that Loop's own list or [known] holds. A script is a file that the command starts by its
 * path or gives to a shell or to another interpreter. One whose path the shell works out, as in `$DIR/check.sh`, is not
 * found, and neither is what a tool starts by itself, as `npm test` does.
 */
internal fun ProjectFolder.scriptPaths(
    command: String,
    known: List<String>,
): List<String> {
    val held = ProtectedPaths(AutoMergeConfig.DEFAULT_PROTECTED_PATHS + known, ignoreCase = true)
    return scripts(command, path)
        .flatMap(::repositoryPaths)
        .filter { held.match(it) == null }
        .map(::exactPath)
        .distinctBy { it.lowercase() }
}

/** The files that [command] runs as scripts, in the repository or not. */
internal fun ProjectFolder.scripts(command: String): List<Path> = scripts(command, path)

/** The files that [command] runs as scripts when it starts in [start]. */
private fun ProjectFolder.scripts(
    command: String,
    start: Path,
): List<Path> {
    val found = mutableListOf<Path>()
    val outer = ArrayDeque<Path>()
    var folder = start
    for (part in shellParts(command)) {
        when (part) {
            ShellPart.Open -> outer.addLast(folder)
            ShellPart.Close -> folder = outer.removeLastOrNull() ?: folder
            is ShellPart.Command -> {
                val words = part.words.dropWhile { it in RESERVED || ASSIGNMENT.matches(it) }
                if (words.firstOrNull() == "cd") {
                    folder = words.drop(1).firstOrNull { !it.startsWith("-") }?.let { resolved(folder, it) } ?: folder
                } else {
                    found += scripts(words, folder)
                }
            }
        }
    }
    return found
}

/** The scripts of one command, its [words] with no variable in front. */
private fun ProjectFolder.scripts(
    words: List<String>,
    folder: Path,
): List<Path> =
    words.flatMapIndexed { at, word ->
        val name = word.substringAfterLast('/')
        // Behind another command, as in timeout 60 ./check.sh, only the mode of a file tells a script from an input.
        val own =
            file(folder, word)?.takeIf { '/' in word && (at == 0 || it.isExecutable()) && words[0] !in PRINTERS }
        val given =
            when {
                SHELL.matches(name) -> shellScripts(words.drop(at + 1), folder)
                INTERPRETER.matches(name) -> interpreted(name.trimEnd { it.isDigit() || it == '.' }, words.drop(at + 1), folder)
                at == 0 && word in SOURCE -> listOfNotNull(words.getOrNull(1)?.let { file(folder, it) })
                else -> emptyList()
            }
        listOfNotNull(own) + given
    }

/** What a shell runs with these [arguments]: the scripts in the text of `-c`, or its first file. */
private fun ProjectFolder.shellScripts(
    arguments: List<String>,
    folder: Path,
): List<Path> {
    var at = 0
    while (at < arguments.size) {
        val word = arguments[at]
        when {
            SHELL_TEXT.matches(word) -> return arguments.getOrNull(at + 1)?.let { scripts(it, folder) }.orEmpty()
            SHELL_SETTING.matches(word) -> at += 2
            word.startsWith("-") || word.startsWith("+") -> at++
            else -> return listOfNotNull(file(folder, word))
        }
    }
    return emptyList()
}

/**
 * What the interpreter [name] runs with these [arguments], after its options and `run`: its script, none for a module or a
 * text, and the files that its options name, such as `./setup.js` in `node -r ./setup.js x.js`. The value of an option that
 * [OPTIONS_WITH_VALUE] does not have is taken for the script, so what follows it is not found.
 */
private fun ProjectFolder.interpreted(
    name: String,
    arguments: List<String>,
    folder: Path,
): List<Path> {
    val given = if (arguments.firstOrNull() == "run") arguments.drop(1) else arguments
    val withValue = OPTIONS_WITH_VALUE[name].orEmpty()
    val found = mutableListOf<Path?>()
    var at = 0
    while (at < given.size) {
        val word = given[at]
        when {
            word == MODULE -> return found.filterNotNull()
            word in withValue -> {
                found.add(given.getOrNull(at + 1)?.let { file(folder, it) })
                at += 2
            }
            word.startsWith("-") -> {
                // As in --require=./setup.js, and in ruby -r./setup.rb.
                if (word.substringBefore('=') in withValue) found.add(file(folder, word.substringAfter('=')))
                if (word.length > 2 && word.take(2) in withValue) found.add(file(folder, word.drop(2)))
                at++
            }
            else -> {
                found.add(file(folder, word))
                return found.filterNotNull()
            }
        }
    }
    return found.filterNotNull()
}

private fun file(
    folder: Path,
    word: String,
): Path? = resolved(folder, word)?.takeIf { it.isRegularFile() }

private fun resolved(
    folder: Path,
    word: String,
): Path? = runCatching { folder.resolve(word).normalize() }.getOrNull()

/**
 * The paths in the repository of [script], as git names them: its own and, when it is a link, that of the file it leads
 * to, which can change too. None for a file outside the repository or one that git ignores.
 */
private fun ProjectFolder.repositoryPaths(script: Path): List<String> {
    val own = script.takeIf { it.startsWith(path) }?.let(path::relativize)
    val real = runCatching { path.toRealPath().relativize(script.toRealPath()) }.getOrNull()?.takeIf { !it.startsWith("..") }
    return listOfNotNull(own, real)
        .filter { inClone(path.resolve(it)) }
        .map { it.joinToString("/") }
        .distinct()
}

/**
 * [path] as a protected path of that file alone. It needs no slash in front: one with no `**` starts at the top. The
 * engine has no escape for a star, drops a blank at either end, and reads a character outside the basic plane as two, so
 * a `?`, any one character, takes the place of each.
 */
private fun exactPath(path: String): String = OPEN_CHARACTER.replace(path, "?")

/** A part of a shell command line. */
private sealed interface ShellPart {
    /** A command with its words, without their quotes. */
    class Command(
        val words: List<String>,
    ) : ShellPart

    /** The start of a subshell, whose `cd` ends with it. */
    data object Open : ShellPart

    data object Close : ShellPart
}

/** The commands of [text], a shell command line. It expands nothing, and reads a redirection as one more word. */
private fun shellParts(text: String): List<ShellPart> {
    val parts = mutableListOf<ShellPart>()
    var words = mutableListOf<String>()
    var word: StringBuilder? = null

    fun endWord() {
        word?.let { words += it.toString() }
        word = null
    }

    fun endCommand() {
        endWord()
        if (words.isNotEmpty()) parts += ShellPart.Command(words)
        words = mutableListOf()
    }

    var at = 0
    while (at < text.length) {
        val char = text[at++]
        when {
            char == '\'' || char == '"' -> {
                val quoted = word ?: StringBuilder().also { word = it }
                while (at < text.length && text[at] != char) {
                    if (char == '"' && text[at] == '\\' && text.getOrNull(at + 1)?.let { it in "\"\\$`" } == true) at++
                    quoted.append(text[at++])
                }
                at++
            }
            char == '\\' && at < text.length -> (word ?: StringBuilder().also { word = it }).append(text[at++])
            char == '#' && word == null -> at = text.indexOf('\n', at).takeIf { it >= 0 } ?: text.length
            char in ";&|\n`" -> endCommand()
            char == '(' -> {
                endCommand()
                parts += ShellPart.Open
            }
            char == ')' -> {
                endCommand()
                parts += ShellPart.Close
            }
            char.isWhitespace() || char in "<>" -> endWord()
            else -> (word ?: StringBuilder().also { word = it }).append(char)
        }
    }
    endCommand()
    return parts
}

private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=[\\s\\S]*")
private val RESERVED = setOf("if", "then", "else", "elif", "while", "until", "do", "!", "{", "time", "exec", "command")

/** Commands that only print the files or the names after them. */
private val PRINTERS = setOf("echo", "printf", "cat", "ls", "test", "[", "chmod")

private val SOURCE = setOf(".", "source")
private val SHELL = Regex("(?:ba|z|da|k|fi)?sh")

/** The option of a shell for a text to run, alone or behind others, as in `-lc`. */
private val SHELL_TEXT = Regex("-[A-Za-z]*c")

/** An option of a shell whose value is the next word, as in `-o pipefail` or `-euo pipefail`. */
private val SHELL_SETTING = Regex("[-+][A-Za-z]*[oO]")
private val INTERPRETER = Regex("python[0-9.]*|ruby|node|perl|php|lua|Rscript|pwsh|tsx|ts-node|bun|deno|uv|dart")

/** The option of Python for a module to run in place of a file: what follows it are the arguments of the module. */
private const val MODULE = "-m"

/** The usual options of each interpreter whose value is the next word. A text to run, as in `-c`, is not one: no script follows. */
private val OPTIONS_WITH_VALUE: Map<String, Set<String>> =
    setOf("-r", "--require", "--import", "--loader", "--experimental-loader", "--env-file", "-C", "--conditions").let { node ->
        mapOf(
            "python" to setOf("-W", "-X"),
            "node" to node,
            "tsx" to node + "--tsconfig",
            "ts-node" to node + setOf("-P", "--project"),
            "bun" to setOf("-r", "--require", "--preload", "--import", "--env-file", "-c", "--config", "--cwd"),
            "deno" to setOf("-c", "--config", "--import-map", "--lock", "--preload", "--cert"),
            "ruby" to setOf("-r", "-I", "-C", "-E"),
            "perl" to setOf("-I"),
            "php" to setOf("-d", "-c"),
            "lua" to setOf("-l"),
            "pwsh" to setOf("-ExecutionPolicy", "-WorkingDirectory"),
            "uv" to
                setOf("--with", "--with-requirements", "--with-editable", "--extra", "--group", "--python", "-p", "--env-file") +
                setOf("--package", "--project", "--directory"),
        )
    }

private val OPEN_CHARACTER = Regex("""\*|^\s|\s$|[\x{10000}-\x{10FFFF}]""")
