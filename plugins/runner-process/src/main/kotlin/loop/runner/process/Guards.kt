package loop.runner.process

import loop.api.DenyClass
import loop.api.DenyEntry
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.exists

/**
 * The commands an agent may not run (story 40, m2-24, m3-20): `git push`, `gh`, the history rewrites, and the
 * operator commands `loop approve` and `loop resume`. Since m5-08 this is the list of the runners that do not take the
 * deny list yet (`codex-app-server` until m5-09, `acp` until m5-10), and of a runner built without it: [ENTRIES], these
 * commands as one `other` entry, matched by a [DenyMatcher]. A runner that takes the list builds its [DenyMatcher] from
 * the list the core hands it.
 *
 * A command is matched on its whole text, as Claude Code matches its deny rules: it is split into words at blanks,
 * quotes and the shell's operators, and a denied command matches as a run of whole words at any place, so `cd x &&
 * git push`, `bash -lc 'gh pr create'` and a quoted script that names one are all denied. Since bl-135 also:
 *
 * - a program run by its path, a word ending in `/git`, `/loop` or, for `gh`, `/bin/gh`, so `/usr/bin/git push` is
 *   denied and `cd /tmp/gh` is not;
 * - git's own options before the subcommand, `git -c x=y push`, `git -C . push`, `git --git-dir=.git push`;
 * - a git subcommand from a substitution or a variable, `git $(echo push)`, `git $SUB`, since it may be `push`;
 * - a backslash a shell would drop, `g\h`;
 * - not a commit message: the message of a `git commit -m` or `--message` is left out, so `git commit -m "use gh"`
 *   is not denied, unless it holds a substitution, which runs.
 *
 * Matching more only declines a request. This is a guardrail, not a sandbox: a command can still dodge the words, as
 * a script file written first and run next does.
 */
object DeniedCommands {
    const val LOOP: String = "loop"

    internal const val GIT = "git"

    /** How deep a quoted script is read for its commit messages. */
    private const val MAX_DEPTH = 3

    /** The `loop` subcommands only the operator may run (m2-24). */
    val OPERATOR_SUBCOMMANDS: List<String> = listOf("approve", "resume")

    /** The operator commands for the launcher [loop], a bare name or a path. */
    fun operatorCommands(loop: String): List<String> = OPERATOR_SUBCOMMANDS.map { "$loop $it" }

    /** The denied command prefixes of a runner without the deny list. */
    val commands: List<String> =
        listOf(
            "git push",
            "git push --force",
            "git push -f",
            "git push --force-with-lease",
            "gh",
            "git rebase",
            "git reset --hard",
            "git commit --amend",
            "git filter-branch",
            "git filter-repo",
            "git reflog expire",
            "git update-ref",
            "git replace",
        ) + operatorCommands(LOOP)

    /** [commands] as one deny list entry, `other`, the list of a runner built without the one the core hands over. */
    val ENTRIES: List<DenyEntry> = listOf(DenyEntry(DenyEntry.OTHER, DenyClass.Evidence, commands))

    private val matcher by lazy { DenyMatcher(ENTRIES) }

    /** [commands], each as its words. */
    val words: List<List<String>> get() = matcher.words

    /**
     * True when [command] holds a denied command anywhere in its text, see [DeniedCommands]. When [launcher] is set,
     * running an operator subcommand through that exact launcher path is also denied, even if its file name is not
     * `loop`.
     */
    fun isDenied(
        command: String,
        launcher: String? = null,
    ): Boolean = matcher.isDenied(command, launcher)

    /** True when [word] runs [name]: the name itself or a path to it, see [DeniedCommands]. */
    fun runs(
        word: String,
        name: String,
    ): Boolean = word == name || word.endsWith(if (name == GH) "/bin/$GH" else "/$name")

    /** The index of the first of [words] after git's own options, from [from], see [GIT_OPTIONS_WITH_VALUE]. */
    internal fun afterGitOptions(
        words: List<String>,
        from: Int,
    ): Int {
        var i = from
        while (i < words.size && words[i].startsWith("-")) i += if (words[i] in GIT_OPTIONS_WITH_VALUE) 2 else 1
        return i
    }

    /**
     * [command] as words, without the message of each `git commit` it runs; each quoted word that holds a blank may be
     * a script, so it is read the same way, down to [MAX_DEPTH] levels. A message that holds a substitution is kept.
     */
    internal fun withoutCommitMessages(
        command: String,
        depth: Int,
    ): String {
        val tokens = ShellTokens.of(command)
        val texts = tokens.map { it.text }
        val kept = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            val sub = if (!token.separator && runs(token.text, GIT)) afterGitOptions(texts, i + 1) else -1
            if (sub in tokens.indices && texts[sub] == "commit") {
                kept += texts.subList(i, sub + 1)
                i = sub + 1
                while (i < tokens.size && !tokens[i].separator) {
                    val word = texts[i]
                    val cluster = SHORT_MESSAGE.matchEntire(word)
                    when {
                        word == "--message" || (cluster != null && cluster.groupValues[1].isEmpty()) -> {
                            kept += word
                            val value = tokens.getOrNull(i + 1)
                            if (value != null && !value.separator) {
                                if (substitutes(value.text)) kept += value.text
                                i++
                            }
                        }
                        word.startsWith("--message=") || cluster != null -> if (substitutes(word)) kept += word
                        else -> kept += word
                    }
                    i++
                }
            } else {
                val script = !token.separator && depth < MAX_DEPTH && token.text.any { it.isWhitespace() }
                kept += if (script) withoutCommitMessages(token.text, depth + 1) else token.text
                i++
            }
        }
        return kept.joinToString(" ")
    }

    /** True when [text] holds a substitution, which a shell runs even inside a message. */
    private fun substitutes(text: String): Boolean = "$(" in text || "`" in text

    internal const val GH = "gh"

    /** A short option cluster of `git commit` that ends in `m`, `-m` or `-am`, with the message attached to it or not. */
    private val SHORT_MESSAGE = Regex("-[A-Za-z]*?m(.*)")

    /** The options git reads before its subcommand that take a separate value. */
    private val GIT_OPTIONS_WITH_VALUE = setOf("-c", "-C", "--git-dir", "--work-tree", "--namespace", "--super-prefix", "--config-env")

    /**
     * What splits a command into words: blanks, quotes, the shell's operators and list punctuation, once with `=` and
     * once without, so `git -c x=y push` keeps `x=y` as the value of `-c` and `--exec=gh` still names `gh`.
     */
    internal val WORD_BREAKS = listOf(Regex("""[\s'"`;|&<>(){}\[\],=]+"""), Regex("""[\s'"`;|&<>(){}\[\],]+"""))
}

/**
 * The matcher fed from the deny list (m5-08): [entries] as the core hands them to a runner, the built in ones and those
 * `deny:` adds. [isDenied] matches as [DeniedCommands] always did, a run of whole words at any place, every command and
 * executable of the list. [idOf] tells which entry a denied command matched, for its `policy_denied` event.
 */
class DenyMatcher(
    val entries: List<DenyEntry>,
) {
    /** Every command prefix and executable of [entries], in order, each once. */
    val commands: List<String> = entries.flatMap { it.commands + it.executables }.distinct()

    /** [commands], each as its words. */
    val words: List<List<String>> = commands.map { it.split(" ") }

    /** Each entry's prefixes as words. */
    private val prefixes: List<Pair<DenyEntry, List<String>>> =
        entries.flatMap { entry -> (entry.commands + entry.executables).map { entry to it.split(" ") } }

    /**
     * True when [command] holds a denied command anywhere in its text, see [DeniedCommands]. When [launcher] is set,
     * running an operator subcommand through that exact launcher path is also denied, even if its file name is not
     * `loop`.
     */
    fun isDenied(
        command: String,
        launcher: String? = null,
    ): Boolean {
        val launcherPath = launcherPath(launcher)
        // A backslash a shell drops is dropped, and a backtick is read as the `$` of a substitution.
        val text = DeniedCommands.withoutCommitMessages(command, depth = 0).replace("\\", "").replace("`", " $ ")
        return DeniedCommands.WORD_BREAKS.any { breaks ->
            val tokens = text.split(breaks).filter { it.isNotEmpty() }
            tokens.indices.any { start -> tokens.holdsDeniedAt(start, launcherPath) }
        }
    }

    /**
     * The id of the entry [command] matched, null when it matches none. Of every entry it matches, the violation wins,
     * then the one of the most words, then one narrowed to a ref (`release_branch` over `push_base`).
     *
     * The command is read as the commands it runs ([ShellCommands], Loop-163): a quoted argument is one word, read as
     * a script only when a shell or `eval` runs it (`bash -lc 'git push'`), so a body, a title or an `echo` that only
     * names a command is not one; a `$(...)` or a backtick outside single quotes runs, so it is read; a `#` comment
     * and the body of a heredoc not fed to a shell ([Heredocs]) are not commands. A denied command may start at any
     * word of a command (`env git push`).
     *
     * After the program, git's own options aside, the subcommand words of a prefix may have options and an option's
     * value between them (`gh -R o/r pr merge`). An option word of a prefix (`--force`) may stand anywhere among the
     * command's arguments, a short one also in a cluster (`-uf`). For `git push`, a `+refspec` and every `--force`
     * form count as `--force`. A `gh api` call that merges a pull request counts as `gh pr merge`, and `gh auth status
     * --show-token` as `gh auth token`. A ref narrowed entry needs an argument that names a branch under one of its
     * refs, `release/1.2`, `HEAD:release/1.2` or `refs/heads/release/1.2`. A git subcommand from a substitution or a
     * variable may be any one word subcommand.
     */
    fun idOf(
        command: String,
        launcher: String? = null,
    ): String? {
        val launcherPath = launcherPath(launcher)
        var best: Pair<DenyEntry, Rank>? = null
        for (words in commandsOf(Heredocs.withoutBodies(command), depth = 0)) {
            for (start in words.indices) {
                val forms = equivalents(words.subList(start, words.size))
                for ((entry, prefix) in prefixes) {
                    if (forms.none { it.matches(prefix, entry.refs, launcherPath) }) continue
                    val rank = Rank(entry.denyClass == DenyClass.Violation, prefix.size, entry.refs.isNotEmpty())
                    if (best == null || rank > best.second) best = entry to rank
                }
            }
        }
        return best?.first?.id
    }

    /**
     * The commands [text] runs, each as its words, see [idOf]: its own, then those of each substitution, and of each
     * quoted argument a shell or `eval` runs, down to [MAX_DEPTH] levels.
     */
    private fun commandsOf(
        text: String,
        depth: Int,
    ): List<List<String>> =
        ShellCommands.of(text).flatMap { command ->
            val shell = command.indexOfFirst { word -> !word.quoted && SCRIPT_RUNNERS.any { DeniedCommands.runs(word.text, it) } }
            val nested =
                if (depth >= MAX_DEPTH) {
                    emptyList()
                } else {
                    command.flatMapIndexed { index, word ->
                        val scripts = word.scripts + listOfNotNull(word.text.takeIf { word.quoted && shell in 0 until index })
                        scripts.flatMap { commandsOf(it, depth + 1) }
                    }
                }
            listOf(command.map { it.text }) + nested
        }

    /**
     * [words] and, when they are a `gh` call that does what a denied one does another way, that call's words: a merge
     * through `gh api`, by its REST endpoint with `PUT` or the `mergePullRequest` mutation, is `gh pr merge`, and
     * `gh auth status --show-token` (or `-t`) is `gh auth token`.
     */
    private fun equivalents(words: List<String>): List<List<String>> {
        val program = words[0]
        if (!DeniedCommands.runs(program, DeniedCommands.GH)) return listOf(words)
        val api = words.indexOfSubcommand("api", 1)
        val auth = words.indexOfSubcommand("auth", 1)
        val status = auth?.let { words.indexOfSubcommand("status", it + 1) }
        val equivalent =
            when {
                api != null && mergesByApi(words.drop(api + 1)) -> listOf(program, "pr", "merge")
                status != null && words.drop(status + 1).any { it == "--show-token" || it == "-t" } -> listOf(program, "auth", "token")
                else -> null
            }
        return listOfNotNull(words, equivalent)
    }

    /** True when these `gh api` [arguments] merge a pull request, see [equivalents]. */
    private fun mergesByApi(arguments: List<String>): Boolean {
        val put =
            arguments.indices.any { k ->
                val word = arguments[k]
                val method =
                    when {
                        word == "-X" || word == "--method" -> arguments.getOrNull(k + 1)
                        word.startsWith("--method=") -> word.removePrefix("--method=")
                        word.startsWith("-X") -> word.removePrefix("-X")
                        else -> null
                    }
                method.equals("PUT", ignoreCase = true)
            }
        val rest = put && arguments.any { MERGE_ENDPOINT.containsMatchIn(it) }
        return rest || ("graphql" in arguments && arguments.any { "mergePullRequest" in it })
    }

    /** How strongly an entry matched, see [idOf]. */
    private data class Rank(
        val violation: Boolean,
        val words: Int,
        val narrowed: Boolean,
    ) : Comparable<Rank> {
        override fun compareTo(other: Rank): Int = compareValuesBy(this, other, { it.violation }, { it.words }, { it.narrowed })
    }

    /** True when these words, one command from its program, match [prefix] and, when set, name a branch under [refs]. */
    private fun List<String>.matches(
        prefix: List<String>,
        refs: List<String>,
        launcherPath: String?,
    ): Boolean {
        val program = prefix[0]
        if (!DeniedCommands.runs(this[0], program) && !(program == DeniedCommands.LOOP && this[0] == launcherPath)) return false
        var i = if (program == DeniedCommands.GIT) DeniedCommands.afterGitOptions(this, 1) else 1
        val (options, positional) = prefix.drop(1).partition { it.startsWith("-") }
        if (positional.isNotEmpty()) {
            if (program == DeniedCommands.GIT && i < size && (this[i].startsWith("$") || this[i].startsWith("`"))) {
                // A subcommand from a substitution or a variable may be any one word subcommand.
                if (positional.size != 1) return false
                i++
            } else {
                for (word in positional) i = (indexOfSubcommand(word, i) ?: return false) + 1
            }
        }
        val arguments = drop(i).let { if (program == DeniedCommands.GIT && positional == listOf(PUSH)) it + forcedBy(it) else it }
        if (options.any { option -> arguments.none { sameOption(it, option) } }) return false
        return refs.isEmpty() || arguments.any { argument -> !argument.startsWith("-") && namesRef(argument, refs) }
    }

    /**
     * The index of [word] in these words from [from], when only options and the value of an option stand before it:
     * an option is a word that starts with `-`, and the word after one without `=` may be its value. Null otherwise.
     */
    private fun List<String>.indexOfSubcommand(
        word: String,
        from: Int,
    ): Int? {
        var value = false
        for (i in from until size) {
            val current = this[i]
            when {
                current == word -> return i
                current.length > 1 && current.startsWith("-") -> value = '=' !in current
                value -> value = false
                else -> return null
            }
        }
        return null
    }

    /** `--force` once for each of these `git push` [arguments] that forces: a `+refspec` or a `--force` form. */
    private fun forcedBy(arguments: List<String>): List<String> =
        arguments.filter { (it.length > 1 && it.startsWith("+")) || it.startsWith(FORCE) }.map { FORCE }

    /** True when [argument] gives the prefix's [option]: the option itself, with a value, or in a short cluster. */
    private fun sameOption(
        argument: String,
        option: String,
    ): Boolean =
        argument == option ||
            argument.startsWith("$option=") ||
            (SHORT_OPTION.matches(option) && SHORT_CLUSTER.matches(argument) && option[1] in argument.drop(1))

    /** True when the refspec [argument] names a branch under one of [refs], on either side of its `:`. */
    private fun namesRef(
        argument: String,
        refs: List<String>,
    ): Boolean =
        argument.split(":").any { side ->
            val branch = side.removePrefix("+").removePrefix("refs/heads/")
            refs.any { branch.startsWith(it) }
        }

    /** True when these words, from [start], hold a denied command or an operator command via [launcherPath]. */
    private fun List<String>.holdsDeniedAt(
        start: Int,
        launcherPath: String?,
    ): Boolean {
        if (launcherPath != null &&
            this[start] == launcherPath &&
            start + 1 < size &&
            this[start + 1] in DeniedCommands.OPERATOR_SUBCOMMANDS
        ) {
            return true
        }
        return words.any { prefix ->
            if (!DeniedCommands.runs(this[start], prefix[0])) return@any false
            var i = start + 1
            if (prefix[0] == DeniedCommands.GIT) {
                i = DeniedCommands.afterGitOptions(this, i)
                // A subcommand from a substitution or a variable may be any of them.
                if (i < size && this[i].startsWith("$")) return@any true
            }
            prefix.drop(1).all { word -> (i < size && this[i] == word).also { i++ } }
        }
    }

    private companion object {
        /** How deep a quoted script or a substitution is read for its commands. */
        const val MAX_DEPTH = 3

        const val PUSH = "push"

        const val FORCE = "--force"

        /** The programs that run a quoted argument as a script. */
        val SCRIPT_RUNNERS = Heredocs.SHELLS + "eval"

        /** A short option of a prefix, `-f`, and a cluster of short options an argument may give it in, `-uf`. */
        val SHORT_OPTION = Regex("-[A-Za-z0-9]")
        val SHORT_CLUSTER = Regex("-[A-Za-z0-9]{2,}")

        /** The REST endpoint that merges a pull request, `repos/<owner>/<repo>/pulls/<number>/merge`. */
        val MERGE_ENDPOINT = Regex("""(^|/)repos/[^/]+/[^/]+/pulls/[^/]+/merge/?$""")

        fun launcherPath(launcher: String?): String? = launcher?.takeIf { it.isNotBlank() && it != DeniedCommands.LOOP }
    }
}

/**
 * The heredocs of a shell command (m5-08): a body is text a program reads, not a command, unless a shell reads it,
 * `bash <<EOF` or `cat <<EOF | sh`. [withoutBodies] drops the other bodies, so a document an agent writes with `cat >
 * notes.md <<'EOF'` that names `git push` does not count as a push. It is not a shell: a body fed to `python3 -` is
 * dropped too, so a script it runs is not read.
 *
 * Only a real heredoc starts a body (Loop-163): a `<<` outside quotes, comments and arithmetic, not a here-string
 * `<<<`, followed by a whole delimiter word (`<<END-MSG`, `<<'EOF'`). A `<<` inside a `$(...)` counts, also within
 * double quotes, as in `git commit -m "$(cat <<'EOF'`. When in doubt the lines are kept: a body whose delimiter line
 * never comes is not dropped.
 */
internal object Heredocs {
    /** The shells whose heredoc body is a script. */
    val SHELLS = setOf("sh", "bash", "zsh", "dash", "ksh")

    /** One body to read: the [delimiter] that ends it, and whether [tabs] may indent that line (`<<-`). */
    private class Body(
        val delimiter: String,
        val tabs: Boolean,
    ) {
        fun endsAt(line: String): Boolean = (if (tabs) line.trimStart('\t') else line) == delimiter
    }

    /** [command] without the body of each heredoc that no shell reads, see [Heredocs]. */
    fun withoutBodies(command: String): String {
        if ("<<" !in command) return command
        val lines = command.split("\n")
        val kept = mutableListOf<String>()
        val scanner = Scanner()
        var next = 0
        while (next < lines.size) {
            val line = lines[next++]
            kept += line
            val bodies = scanner.read(line)
            if (bodies.isEmpty()) continue
            val shell = line.split(DeniedCommands.WORD_BREAKS[1]).any { word -> SHELLS.any { DeniedCommands.runs(word, it) } }
            for (body in bodies) {
                val end = (next until lines.size).firstOrNull { body.endsAt(lines[it]) } ?: break
                if (shell) kept += lines.subList(next, end)
                next = end + 1
            }
        }
        return kept.joinToString("\n")
    }

    /**
     * Reads a command line by line, outside heredoc bodies, keeping what it is in from one line to the next: a single
     * or a double quote, a substitution `$(`, a backtick, or arithmetic `$((` or `((`.
     */
    private class Scanner {
        private val open = ArrayDeque<Char>()

        /** The heredocs [line] starts, in order. */
        fun read(line: String): List<Body> {
            val bodies = mutableListOf<Body>()
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when (open.lastOrNull()) {
                    SINGLE -> if (c == SINGLE) open.removeLast()
                    DOUBLE ->
                        when {
                            c == '\\' -> i++
                            c == DOUBLE -> open.removeLast()
                            line.startsWith("$((", i) -> i += opened(ARITHMETIC, 2)
                            line.startsWith("$(", i) -> i += opened(SUBSTITUTION, 1)
                            c == BACKTICK -> open.addLast(BACKTICK)
                        }
                    ARITHMETIC, ARITHMETIC_PAREN ->
                        when {
                            c == '(' -> open.addLast(ARITHMETIC_PAREN)
                            c == ')' && open.last() == ARITHMETIC_PAREN -> open.removeLast()
                            c == ')' -> i += closedArithmetic(line, i)
                        }
                    else ->
                        when {
                            c == '\\' -> i++
                            c == SINGLE || c == DOUBLE -> open.addLast(c)
                            c == BACKTICK -> if (open.lastOrNull() == BACKTICK) open.removeLast() else open.addLast(BACKTICK)
                            c == '#' && (i == 0 || line[i - 1].isWhitespace() || line[i - 1] in ";&|()") -> return bodies
                            line.startsWith("$((", i) -> i += opened(ARITHMETIC, 2)
                            line.startsWith("((", i) -> i += opened(ARITHMETIC, 1)
                            line.startsWith("$(", i) -> i += opened(SUBSTITUTION, 1)
                            c == '(' -> open.addLast(SUBSTITUTION)
                            c == ')' -> if (open.lastOrNull() == SUBSTITUTION) open.removeLast()
                            line.startsWith("<<<", i) -> i += 2
                            line.startsWith("<<", i) -> i = heredocAt(line, i, bodies)
                        }
                }
                i++
            }
            return bodies
        }

        private fun opened(
            context: Char,
            skipped: Int,
        ): Int {
            open.addLast(context)
            return skipped
        }

        /** Closes the arithmetic at the `)` at [i] of [line], `))`, and gives how many more characters it took. */
        private fun closedArithmetic(
            line: String,
            i: Int,
        ): Int {
            open.removeLast()
            return if (line.getOrNull(i + 1) == ')') 1 else 0
        }

        /**
         * Reads the heredoc operator at [start] of [line]: `<<` or `<<-`, blanks, then the delimiter, a whole shell word
         * with its quotes removed. Adds it to [bodies] when the word is not empty, and gives the index of its last
         * character.
         */
        private fun heredocAt(
            line: String,
            start: Int,
            bodies: MutableList<Body>,
        ): Int {
            var i = start + 2
            val tabs = line.getOrNull(i) == '-'
            if (tabs) i++
            while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
            val delimiter = StringBuilder()
            while (i < line.length && !line[i].isWhitespace() && line[i] !in WORD_END) {
                val c = line[i]
                when (c) {
                    SINGLE, DOUBLE -> {
                        val end = line.indexOf(c, i + 1).let { if (it < 0) line.length else it }
                        delimiter.append(line, i + 1, end)
                        i = end
                    }
                    '\\' -> if (i + 1 < line.length) delimiter.append(line[++i])
                    else -> delimiter.append(c)
                }
                i++
            }
            if (delimiter.isNotEmpty()) bodies += Body(delimiter.toString(), tabs)
            return i - 1
        }
    }

    private const val SINGLE = '\''
    private const val DOUBLE = '"'
    private const val BACKTICK = '`'
    private const val SUBSTITUTION = '('
    private const val ARITHMETIC = 'a'
    private const val ARITHMETIC_PAREN = 'p'

    /** What ends a shell word besides a blank: the shell's operators. */
    private const val WORD_END = ";&|()<>"
}

/**
 * A shell command as the commands it runs (Loop-163), for [DenyMatcher.idOf]: each command its [Word]s, a command
 * ending at `;`, `&`, `|`, a newline, `(`, `)`, or a `{` or `}` that starts a word. Blanks, `<` and `>` end a word.
 * Quotes are removed, a backslash outside quotes keeps the next character (an escaped blank ends the word, an escaped
 * newline joins the lines), and a `#` that starts a word comments out the rest of its line. A `$(...)` and a backtick
 * outside single quotes stay in their word as written and are given as the word's scripts; a `$((...))` and a `${...}`
 * stay in their word. Nothing is expanded, and an unterminated quote or substitution runs to the end of the text. It
 * reads which commands a text runs, it is not a shell.
 */
internal object ShellCommands {
    /** One word: its [text] without quotes, whether any part of it was [quoted], and the [scripts] it substitutes. */
    data class Word(
        val text: String,
        val quoted: Boolean,
        val scripts: List<String>,
    )

    private const val COMMAND_ENDS = ";&|\n()"

    private const val DOUBLE_QUOTE_ESCAPES = "\"\\\$`"

    fun of(text: String): List<List<Word>> {
        val commands = mutableListOf<List<Word>>()
        var command = mutableListOf<Word>()
        val word = StringBuilder()
        val scripts = mutableListOf<String>()
        var inWord = false
        var quoted = false

        fun endWord() {
            if (inWord) command += Word(word.toString(), quoted, scripts.toList())
            word.clear()
            scripts.clear()
            inWord = false
            quoted = false
        }

        fun endCommand() {
            endWord()
            if (command.isNotEmpty()) commands += command
            command = mutableListOf()
        }

        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c in COMMAND_ENDS -> endCommand()
                (c == '{' || c == '}') && !inWord -> endCommand()
                c.isWhitespace() || c == '<' || c == '>' -> endWord()
                c == '#' && !inWord -> {
                    i = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                    continue
                }
                c == '\'' -> {
                    val end = text.indexOf('\'', i + 1).let { if (it < 0) text.length else it }
                    word.append(text, i + 1, end)
                    quoted = true
                    inWord = true
                    i = end
                }
                c == '"' -> {
                    i = doubleQuoted(text, i + 1, word, scripts)
                    quoted = true
                    inWord = true
                }
                c == '`' || c == '$' && text.startsWith("$(", i) || c == '$' && text.startsWith("\${", i) -> {
                    i = substitution(text, i, word, scripts)
                    inWord = true
                }
                c == '\\' -> {
                    val next = text.getOrNull(i + 1)
                    when {
                        next == null -> {}
                        next == '\n' -> {}
                        next.isWhitespace() -> endWord()
                        else -> {
                            word.append(next)
                            inWord = true
                        }
                    }
                    i++
                }
                else -> {
                    word.append(c)
                    inWord = true
                }
            }
            i++
        }
        endCommand()
        return commands
    }

    /**
     * Appends the double quoted text that starts at [start] of [text] to [word], its substitutions to [scripts], and
     * gives the index of the closing quote.
     */
    private fun doubleQuoted(
        text: String,
        start: Int,
        word: StringBuilder,
        scripts: MutableList<String>,
    ): Int {
        var i = start
        while (i < text.length && text[i] != '"') {
            val c = text[i]
            when {
                c == '\\' && text.getOrNull(i + 1) == '\n' -> i++
                c == '\\' && i + 1 < text.length && text[i + 1] in DOUBLE_QUOTE_ESCAPES -> word.append(text[++i])
                c == '`' || text.startsWith("$(", i) -> i = substitution(text, i, word, scripts)
                else -> word.append(c)
            }
            i++
        }
        return i
    }

    /**
     * Appends the substitution, the arithmetic or the `${...}` that starts at [start] of [text] to [word] as written, a
     * substitution's script also to [scripts], and gives the index of its last character.
     */
    private fun substitution(
        text: String,
        start: Int,
        word: StringBuilder,
        scripts: MutableList<String>,
    ): Int {
        val end =
            when {
                text[start] == '`' -> text.indexOf('`', start + 1).let { if (it < 0) text.length else it }
                text.startsWith("\${", start) -> text.indexOf('}', start).let { if (it < 0) text.length else it }
                else -> closingParen(text, start + 1)
            }
        val last = minOf(end, text.length - 1)
        when {
            text[start] == '`' -> scripts += text.substring(start + 1, minOf(end, text.length))
            text.startsWith("$((", start) || text.startsWith("\${", start) -> {}
            else -> scripts += text.substring(start + 2, minOf(end, text.length))
        }
        word.append(text, start, last + 1)
        return last
    }

    /** The index of the `)` that closes the `(` at [open] of [text], quotes skipped, or the text's length. */
    private fun closingParen(
        text: String,
        open: Int,
    ): Int {
        var depth = 0
        var i = open
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i++
                '\'' -> i = text.indexOf('\'', i + 1).let { if (it < 0) text.length else it }
                '"' -> {
                    i++
                    while (i < text.length && text[i] != '"') i += if (text[i] == '\\') 2 else 1
                }
                '(' -> depth++
                ')' -> if (--depth == 0) return i
            }
            i++
        }
        return text.length
    }
}

/**
 * A shell command as words (bl-135): split at blanks outside quotes, quotes removed, a backslash outside quotes
 * escaping the next character, and `;`, `&`, `|` and a newline as separator tokens. Nothing is expanded, and an
 * unterminated quote runs to the end of the text. It reads which commands a text runs for [DeniedCommands], it is not
 * a shell.
 */
internal object ShellTokens {
    /** One word, or a separator between two commands. */
    data class Token(
        val text: String,
        val separator: Boolean = false,
    )

    private const val SEPARATORS = ";&|\n"

    private const val DOUBLE_QUOTE_ESCAPES = "\"\\\$`"

    fun of(command: String): List<Token> {
        val tokens = mutableListOf<Token>()
        val word = StringBuilder()
        var inWord = false

        fun endWord() {
            if (inWord) tokens += Token(word.toString())
            word.clear()
            inWord = false
        }

        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                c in SEPARATORS -> {
                    endWord()
                    tokens += Token(c.toString(), separator = true)
                }
                c.isWhitespace() -> endWord()
                c == '\'' -> {
                    val end = command.indexOf('\'', i + 1).let { if (it < 0) command.length else it }
                    word.append(command, i + 1, end)
                    inWord = true
                    i = end
                }
                c == '"' -> {
                    i++
                    while (i < command.length && command[i] != '"') {
                        if (command[i] == '\\' && i + 1 < command.length && command[i + 1] in DOUBLE_QUOTE_ESCAPES) i++
                        word.append(command[i])
                        i++
                    }
                    inWord = true
                }
                c == '\\' -> {
                    if (i + 1 < command.length && command[i + 1] != '\n') word.append(command[i + 1])
                    inWord = true
                    i++
                }
                else -> {
                    word.append(c)
                    inWord = true
                }
            }
            i++
        }
        endWord()
        return tokens
    }
}

/**
 * Loop's holdout folder (m2-14) as runner approval rules see it (m3-20): a path or a command touches it when it names
 * the folder.
 *
 * A path is resolved before it is compared: a relative one against the `cwd` of its request, `~` against [home],
 * symlinks by real path, and the comparison ignores case, since macOS paths do. A command names the folder when its
 * text holds the folder's path, also spelled from `~` or `$HOME`, or when one of its words resolves under it. Matching
 * more only declines a request that did not need it; matching less would let a read or an edit through.
 */
class HoldoutFolder(
    dir: Path,
    private val home: Path?,
) {
    /** The folder by its normalized path and by its real path, lower case. */
    private val forms: List<String> = forms(dir.toAbsolutePath())

    /** True when [path], as a request gives it, is the folder or lies under it; a relative path is read from [cwd]. */
    fun covers(
        path: String,
        cwd: Path,
    ): Boolean = resolve(path, cwd)?.let { under(it) } ?: false

    /** True when the shell [command] names the folder, see [HoldoutFolder]; a relative word is read from [cwd]. */
    fun names(
        command: String,
        cwd: Path,
    ): Boolean {
        val text = command.lowercase(Locale.ROOT)
        val homeForms = home?.let { forms(it.toAbsolutePath()) }.orEmpty()
        val spelled =
            forms.flatMap { folder ->
                listOf(folder) +
                    homeForms.filter { folder.startsWith("$it/") }.flatMap { h ->
                        val rest = folder.removePrefix(h)
                        listOf("~$rest", "\$home$rest", "\${home}$rest")
                    }
            }
        if (spelled.any { text.contains(it) }) return true
        return command.split(WORD_BREAK).filter { it.isNotEmpty() }.any { word -> covers(word, cwd) }
    }

    private fun under(path: Path): Boolean {
        val candidates = forms(path)
        return forms.any { folder -> candidates.any { it == folder || it.startsWith("$folder/") } }
    }

    /** [text] as an absolute path: `~` from [home], a relative one from [base]; null when it cannot be one. */
    private fun resolve(
        text: String,
        base: Path,
    ): Path? =
        try {
            val expanded =
                when {
                    text == "~" -> home
                    text.startsWith("~/") -> home?.resolve(text.removePrefix("~/"))
                    else -> Path.of(text)
                } ?: return null
            if (expanded.isAbsolute) expanded else base.resolve(expanded)
        } catch (e: InvalidPathException) {
            null
        }

    internal companion object {
        /** What splits a shell command into words: blanks, quotes and the shell's operators. */
        val WORD_BREAK = Regex("""[\s'"`;|&<>()=]+""")

        /** [path] normalized and by real path, lower case, without a trailing `/`. */
        fun forms(path: Path): List<String> {
            val absolute = path.normalize()
            return listOf(absolute, real(absolute)).map { it.toString().lowercase(Locale.ROOT).trimEnd('/') }.distinct()
        }

        /**
         * The real path of [path], or of its nearest existing parent with the rest appended when it does not exist.
         * Also follows a dangling symlink whose target does not exist yet, so a symlink to a non-existent protected
         * root still resolves to its target.
         */
        fun real(
            path: Path,
            depth: Int = 0,
        ): Path {
            if (depth > 8) return path
            var existing: Path? = path
            while (existing != null && !Files.exists(existing) && !Files.isSymbolicLink(existing)) existing = existing.parent
            existing ?: return path
            if (!Files.exists(existing) && Files.isSymbolicLink(existing)) {
                return try {
                    val target = Files.readSymbolicLink(existing)
                    val resolvedTarget = (if (target.isAbsolute) target else existing.parent.resolve(target)).normalize()
                    val tail = existing.relativize(path)
                    real(if (tail.toString().isEmpty()) resolvedTarget else resolvedTarget.resolve(tail).normalize(), depth + 1)
                } catch (e: IOException) {
                    path
                }
            }
            return try {
                existing.toRealPath().resolve(existing.relativize(path)).normalize()
            } catch (e: IOException) {
                path
            }
        }
    }
}

/**
 * Workspace customization roots that `agy` loads with highest priority (`.agents/`, `.agent/`, `_agents/`, `_agent/`)
 * in the workspace and in every ancestor directory up to the repository root (the first folder containing `.git`).
 *
 * Runners use this matcher to block writes, edits and shell commands targeting those roots, and to detect added or
 * modified customization files (`hooks.json`, `mcp_config.json`, `skills.json`, plugins, rules) against the attempt's
 * base commit before every session and every turn. This is a guardrail, not a sandbox.
 */
class ProtectedWorkspaceRoots(
    workspace: Path,
    private val home: Path?,
) {
    /** Every protected root folder from [workspace] up to the repository root. */
    val roots: List<Path> = rootsOf(workspace)

    private val matchers: List<HoldoutFolder> = roots.map { HoldoutFolder(it, home) }

    /** True when [path] is one of the protected roots or lies under one; a relative path is read from [cwd]. */
    fun covers(
        path: String,
        cwd: Path,
    ): Boolean = matchers.any { it.covers(path, cwd) }

    /** True when the shell [command] targets one of the protected roots; a relative word is read from [cwd]. */
    fun names(
        command: String,
        cwd: Path,
    ): Boolean = matchers.any { it.names(command, cwd) }

    companion object {
        /** The workspace customization directory names loaded by `agy`. */
        val ROOT_NAMES: List<String> = listOf(".agents", ".agent", "_agents", "_agent")

        private val ROOT_NAMES_LOWER: Set<String> = ROOT_NAMES.map { it.lowercase(Locale.ROOT) }.toSet()

        private val DANGEROUS_FILES: Set<String> =
            setOf("hooks.json", "mcp_config.json", "skills.json", "rules.json", "plugins.json")

        private val DANGEROUS_SUBDIRS: Set<String> = setOf("plugins", "rules", "hooks")

        /**
         * The protected root folders from [workspace] up to the repository root (the first directory holding `.git`,
         * or [workspace] alone when no ancestor holds `.git`).
         */
        fun rootsOf(workspace: Path): List<Path> {
            val start = workspace.toAbsolutePath().normalize()
            val dirs = mutableListOf<Path>()
            var dir: Path? = start
            var foundGit = false
            while (dir != null) {
                dirs.add(dir)
                if (dir.resolve(".git").exists()) {
                    foundGit = true
                    break
                }
                dir = dir.parent
            }
            val scoped = if (foundGit) dirs else listOf(start)
            return scoped.flatMap { parent -> ROOT_NAMES.map { name -> parent.resolve(name) } }.distinct()
        }

        /**
         * True when [relativePath] (slash-separated path relative to the workspace or repository root) is a workspace
         * customization file that `agy` can execute or load: `hooks.json`, `mcp_config.json`, `skills.json`,
         * `rules.json`, `plugins.json`, or any file under `plugins/`, `rules/` or `hooks/` inside a protected root.
         */
        fun isCustomizationPath(relativePath: String): Boolean {
            val segments =
                relativePath
                    .replace('\\', '/')
                    .split('/')
                    .filter { it.isNotEmpty() && it != "." }
                    .map { it.lowercase(Locale.ROOT) }
            val rootIndex = segments.indexOfFirst { it in ROOT_NAMES_LOWER }
            if (rootIndex < 0 || rootIndex + 1 >= segments.size) return false
            val entry = segments[rootIndex + 1]
            return entry in DANGEROUS_FILES || entry in DANGEROUS_SUBDIRS
        }
    }
}
