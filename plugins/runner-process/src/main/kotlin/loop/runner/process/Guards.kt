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

    /** The `loop` subcommands only the operator may run (m2-24), `deny` since m5-30. */
    val OPERATOR_SUBCOMMANDS: List<String> = listOf("approve", "resume", "deny")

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

    private const val GH = "gh"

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
     * then the one of the most words, then one narrowed to a ref (`release_branch` over `push_base`). The program and
     * its subcommand words must follow each other, git's own options aside; an option word of a prefix (`--force`)
     * may stand anywhere among the command's arguments, up to the next `;`, `&`, `|` or newline. A ref narrowed entry
     * needs an argument that names a branch under one of its refs, `release/1.2`, `HEAD:release/1.2` or
     * `refs/heads/release/1.2`. A commit message and the body of a heredoc not fed to a shell are not commands
     * ([Heredocs]), and a git subcommand from a substitution or a variable may be any one word subcommand.
     */
    fun idOf(
        command: String,
        launcher: String? = null,
    ): String? {
        val launcherPath = launcherPath(launcher)
        val text =
            DeniedCommands
                .withoutCommitMessages(Heredocs.withoutBodies(command), depth = 0)
                .replace("\\", "")
                .replace("`", " $ ; ")
                .replace("$(", " $ ; ")
        val tokens = TOKEN.findAll(text).map { it.value }.toList()
        var best: Pair<DenyEntry, Rank>? = null
        for (start in tokens.indices) {
            if (tokens[start] in SEPARATORS) continue
            val end = (start until tokens.size).firstOrNull { tokens[it] in SEPARATORS } ?: tokens.size
            val words = tokens.subList(start, end)
            for ((entry, prefix) in prefixes) {
                if (!words.matches(prefix, entry.refs, launcherPath)) continue
                val rank = Rank(entry.denyClass == DenyClass.Violation, prefix.size, entry.refs.isNotEmpty())
                if (best == null || rank > best.second) best = entry to rank
            }
        }
        return best?.first?.id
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
            if (program == DeniedCommands.GIT && i < size && this[i].startsWith("$")) {
                // A subcommand from a substitution or a variable may be any one word subcommand.
                if (positional.size != 1) return false
                i++
            } else {
                if (positional.indices.any { k -> getOrNull(i + k) != positional[k] }) return false
                i += positional.size
            }
        }
        val arguments = drop(i)
        if (options.any { option -> arguments.none { it == option || it.startsWith("$option=") } }) return false
        return refs.isEmpty() || arguments.any { argument -> !argument.startsWith("-") && namesRef(argument, refs) }
    }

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
        /** What ends one command: the shell's separators and grouping. */
        val SEPARATORS = setOf(";", "&", "|", "(", ")", "{", "}", "\n")

        /** A separator, or a word: what lies between blanks, quotes, redirections and list punctuation. */
        val TOKEN = Regex("""[;&|(){}\n]|[^\s'";&|(){}<>\[\],]+""")

        fun launcherPath(launcher: String?): String? = launcher?.takeIf { it.isNotBlank() && it != DeniedCommands.LOOP }
    }
}

/**
 * The heredocs of a shell command (m5-08): a body is text a program reads, not a command, unless a shell reads it,
 * `bash <<EOF` or `cat <<EOF | sh`. [withoutBodies] drops the other bodies, so a document an agent writes with `cat >
 * notes.md <<'EOF'` that names `git push` does not count as a push. It is not a shell: a body fed to `python3 -` is
 * dropped too, so a script it runs is not read.
 */
internal object Heredocs {
    /** The shells whose heredoc body is a script. */
    private val SHELLS = setOf("sh", "bash", "zsh", "dash", "ksh")

    /** The start of a heredoc, `<<EOF`, `<<-EOF`, `<< 'EOF'` or `<<"EOF"`, its delimiter in group 3. */
    private val START = Regex("""<<(-?)\s*(['"]?)([A-Za-z_][A-Za-z0-9_]*)\2""")

    /** [command] without the body of each heredoc that no shell reads, see [Heredocs]. */
    fun withoutBodies(command: String): String {
        if ("<<" !in command) return command
        val kept = mutableListOf<String>()
        // The bodies still to read, in order: the delimiter, whether tabs may indent it, and whether a shell reads it.
        val pending = ArrayDeque<Triple<String, Boolean, Boolean>>()
        for (line in command.split("\n")) {
            val body = pending.firstOrNull()
            if (body != null) {
                val (delimiter, tabs, shell) = body
                if ((if (tabs) line.trimStart('\t') else line) == delimiter) {
                    pending.removeFirst()
                } else if (shell) {
                    kept += line
                }
                continue
            }
            kept += line
            val shell = line.split(DeniedCommands.WORD_BREAKS[1]).any { word -> SHELLS.any { DeniedCommands.runs(word, it) } }
            START.findAll(line).forEach { pending.addLast(Triple(it.groupValues[3], it.groupValues[1] == "-", shell)) }
        }
        return kept.joinToString("\n")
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
