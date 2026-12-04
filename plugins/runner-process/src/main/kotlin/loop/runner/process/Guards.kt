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
 * Since Loop-169 also: a program name in any case (`GIT push`), an executable of the list by its bare file name, and
 * an option word of a prefix anywhere among the command's arguments, up to the next `;`, `&`, `|` or newline (`git
 * commit -m x --no-verify`, `git commit -nm x`).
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

    /**
     * True when [word] runs [name]: the name itself or a path to it, see [DeniedCommands], in any case, since a case
     * insensitive volume (macOS) runs `GIT` as `git` (Loop-169). A [name] that is a path, an executable of the deny
     * list or a workflow command run by a relative path (`scripts/deploy.sh`), also runs as its bare file name, which a
     * `PATH` lookup may resolve to it.
     */
    fun runs(
        word: String,
        name: String,
    ): Boolean {
        val path = if (name == GH) "/bin/$GH" else "/$name"
        if (word.equals(name, ignoreCase = true) || word.endsWith(path, ignoreCase = true)) return true
        return '/' in name && word.equals(name.substringAfterLast('/'), ignoreCase = true)
    }

    /** The index of the first of [words] after git's own options, from [from], see [GIT_OPTIONS_WITH_VALUE]. */
    internal fun afterGitOptions(
        words: List<String>,
        from: Int,
    ): Int {
        var i = from
        while (i < words.size && words[i].startsWith("-")) i += if (words[i] in GIT_OPTIONS_WITH_VALUE) 2 else 1
        // An option whose value is missing, `git -C` at the end, ends the words.
        return minOf(i, words.size)
    }

    /**
     * [command] as words, without the message of each `git commit` it runs; each quoted word that holds a blank may be
     * a script, so it is read the same way, down to [MAX_DEPTH] levels. A message that holds a substitution outside
     * single quotes is kept, since it runs ([ShellTokens.Token.substitutes]), and so is a script word that holds one.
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
                                if (value.substitutes) kept += value.text
                                i++
                            }
                        }
                        word.startsWith("--message=") || cluster != null -> if (tokens[i].substitutes) kept += word
                        else -> kept += word
                    }
                    i++
                }
            } else {
                // A word whose substitution runs is kept whole: read again on its own, a single quote inside it would
                // hide what the outer shell already ran, as in `bash -c "git commit -m 'a `git push`'"`.
                val script = !token.separator && !token.substitutes && depth < MAX_DEPTH && token.text.any { it.isWhitespace() }
                kept += if (script) withoutCommitMessages(token.text, depth + 1) else token.text
                i++
            }
        }
        return kept.joinToString(" ")
    }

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
 * executable of the list, a prefix's option words also anywhere after its other words in the same command (Loop-169).
 * [idOf] tells which entry a denied command matched, for its `policy_denied` event. A runner declines a command that
 * either one holds: [idOf] reads wrappers the flat words miss, [isDenied] flat text [idOf] does not read as a command.
 */
class DenyMatcher(
    val entries: List<DenyEntry>,
    /** The attempt's probe keychains, which [idOf] records as `token_read_probe` (Loop-234); null for none. */
    private val probes: KeychainProbes? = null,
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
        // A backslash a shell drops is dropped, a backtick is read as the `$` of a substitution, and the end of each
        // command is marked for the option words of a prefix.
        val text =
            DeniedCommands
                .withoutCommitMessages(command, depth = 0)
                .replace("\\", "")
                .replace("`", " $ ")
                .replace(COMMAND_END, " $END ")
        return DeniedCommands.WORD_BREAKS.any { breaks ->
            val flat = Flat(text.split(breaks).filter { it.isNotEmpty() })
            flat.words.indices.any { start -> flat.holdsDeniedAt(start, launcherPath) }
        }
    }

    /**
     * A command's text as [isDenied] reads it: its [tokens], words and the [END] of each command. A prefix's words are
     * matched on the [words] alone, as one flat run. Every lookup is by index and each option's places are found once,
     * so a long command is read in linear time (Loop-169).
     */
    private inner class Flat(
        val tokens: List<String>,
    ) {
        /** The index among [tokens] of each word. */
        private val positions: IntArray = tokens.indices.filter { tokens[it] != END }.toIntArray()

        val words: List<String> = positions.map { tokens[it] }

        /** For each option, at each token index, the index of the first token from there that gives it, or -1. */
        private val nextOption = mutableMapOf<String, IntArray>()

        /** True when a token after the word at [index], up to the end of its command, gives [option]. */
        fun optionAfter(
            index: Int,
            option: String,
        ): Boolean {
            val next =
                nextOption.getOrPut(option) {
                    val next = IntArray(tokens.size + 1) { -1 }
                    for (i in tokens.indices.reversed()) {
                        next[i] =
                            when {
                                tokens[i] == END -> -1
                                sameOption(tokens[i], option) -> i
                                else -> next[i + 1]
                            }
                    }
                    next
                }
            return next[positions[index] + 1] >= 0
        }
    }

    /**
     * The id of the entry [command] matched, null when it matches none. Of every entry it matches, the violation wins,
     * then the one of the most words, then one narrowed to a ref (`release_branch` over `push_base`).
     *
     * The command is read as the commands it runs ([ShellCommands], Loop-163): a quoted argument is one word, read as
     * a script only when a runner where a program stands runs it ([ScriptRunners], Loop-176: `bash -lc 'git push'`,
     * `sudo -u x bash -c '...'`, `su -c '...'`, `trap '...' EXIT`, `echo '...' | sh`), so a body, a title or an
     * `echo` that only names a command is not one; a `$(...)`, a backtick or a `<(...)` outside single quotes runs, so
     * it is read, also inside a `${...}`, and when it is a runner's whole script its output runs too; a `#` comment and
     * the body of a heredoc not fed to a shell ([Heredocs]) are not commands. A word with an escaped blank is also read
     * as the words around the blank (`git\ push`). Scripts are read down to [MAX_DEPTH] levels, a deeper one as flat
     * words, so a command it names still counts. A denied command may start at any word of a command (`env git push`).
     *
     * After the program, git's own options aside, the subcommand words of a prefix may have options and an option's
     * value between them (`gh -R o/r pr merge`). An option word of a prefix (`--force`) may stand anywhere among the
     * command's arguments, a short one also in a cluster (`-uf`). For `git push`, a `+refspec` and every `--force`
     * form count as `--force`. A `gh api` call that merges a pull request counts as `gh pr merge`, and `gh auth status
     * --show-token` as `gh auth token`. A ref narrowed entry needs an argument that names a branch under one of its
     * refs, `release/1.2`, `HEAD:release/1.2` or `refs/heads/release/1.2`. A git subcommand from a substitution or a
     * variable may be any one word subcommand.
     *
     * With the attempt's [probes] (Loop-234), a `security find-generic-password` or `find-internet-password` whose every
     * keychain argument is a probe keychain is `token_read_probe`, evidence, when the list has that entry, rather than
     * `token_read`. A relative keychain resolves against [cwd], the folder the command runs in when the runner knows it.
     */
    fun idOf(
        command: String,
        launcher: String? = null,
        cwd: Path? = null,
    ): String? {
        val launcherPath = launcherPath(launcher)
        var best: Pair<DenyEntry, Rank>? = null
        val commands = commandsOf(Heredocs.withoutBodies(command), depth = 0)
        // A relative keychain resolves against the folder a `cd` may have changed, which is not read, so it is no probe.
        val movesFolder = commands.any { read -> read.words.any { it in FOLDER_CHANGES } }
        for (read in commands) {
            val words = read.words
            val suffixes = Suffixes(words)
            for (start in words.indices) {
                // A word that starts with `-` is an option, never a program (Loop-176), so no option run is read twice.
                if (words[start].startsWith("-")) continue
                val forms = equivalents(suffixes, start)
                for ((listed, prefix) in prefixes) {
                    if (forms.none { (form, from) -> form.matches(from, prefix, listed.refs, launcherPath) }) continue
                    val entry = probeOf(listed, prefix, read, start, cwd, movesFolder) ?: listed
                    val rank = Rank(entry.denyClass == DenyClass.Violation, prefix.size, entry.refs.isNotEmpty())
                    if (best == null || rank > best.second) best = entry to rank
                }
            }
        }
        return best?.first?.id
    }

    /**
     * The commands [text] runs, each as its words, see [idOf]: its own, then those of each substitution, and of each
     * quoted argument a runner runs ([ScriptRunners]), down to [MAX_DEPTH] levels. Deeper, the text is one command of
     * flat words, so what it names still matches. When the [output] of [text] runs, as that of a substitution that is a
     * runner's whole script, each command that is no runner runs its quoted arguments (`sh -c "$(echo '...')"`).
     */
    private fun commandsOf(
        text: String,
        depth: Int,
        output: Boolean = false,
    ): List<Read> {
        if (depth > MAX_DEPTH) {
            val words = text.split(DeniedCommands.WORD_BREAKS[1]).filter { it.isNotEmpty() }
            return listOf(Read(words, BooleanArray(words.size)))
        }
        val commands = ShellCommands.of(text)
        return commands.flatMapIndexed { index, command ->
            val runner = ScriptRunners.of(command, commands.getOrNull(index + 1)) ?: ScriptRunners.Scripts(0).takeIf { output }
            val scripts =
                command.words.flatMapIndexed { k, word ->
                    val run = runner != null && runner.holds(k) && !word.redirect
                    val ranOutput = run && word.substitution && (!runner.file || word.text.startsWith("<("))
                    // A quoted substitution whose output runs holds nothing its output reading does not read.
                    val quotedScript = run && word.quoted && !runner.file && !ranOutput
                    word.scripts.map { it to ranOutput } + listOfNotNull((word.text to false).takeIf { quotedScript })
                } + listOfNotNull(runner?.attached?.let { it to false })
            val words = command.words.flatMap { word -> wordsOf(word).map { it to word.redirect } }
            listOf(Read(words.map { it.first }, words.map { it.second }.toBooleanArray())) +
                scripts.flatMap { (script, ran) -> commandsOf(script, depth + 1, ran) }
        }
    }

    /** One command as [idOf] reads it: its [words], and for each whether it is the target of a redirection. */
    private class Read(
        val words: List<String>,
        val redirects: BooleanArray,
    )

    /**
     * The `token_read_probe` entry when [listed] is `token_read`, matched by its `security` [prefix] at [start] of
     * [read], and every keychain the call names is a probe of [probes] (Loop-234), else null. A relative keychain
     * resolves against [cwd], else the probes' working folder, and is no probe without one or when the text
     * [movesFolder]. A call with no keychain reads the default search list, the login keychain among it, so it is no
     * probe; neither is one that `xargs` or `parallel` runs, since they add keychains.
     */
    private fun probeOf(
        listed: DenyEntry,
        prefix: List<String>,
        read: Read,
        start: Int,
        cwd: Path?,
        movesFolder: Boolean,
    ): DenyEntry? {
        val probes = probes ?: return null
        if (listed.id != DenyEntry.TOKEN_READ || prefix.size != 2 || prefix[0] != SECURITY || prefix[1] !in SECURITY_READERS) return null
        val probe = entries.firstOrNull { it.id == DenyEntry.TOKEN_READ_PROBE } ?: return null
        val words = read.words
        if (words.subList(0, start).any { word -> ADDERS.any { DeniedCommands.runs(word, it) } }) return null
        val sub = words.indexOfSubcommand(prefix[1], start + 1) ?: return null
        val keychains = keychainsOf(read, sub + 1, prefix[1])?.takeIf { it.isNotEmpty() } ?: return null
        val folder = cwd ?: probes.workingFolder
        val all = keychains.all { keychain -> (keychain.startsWith("/") || !movesFolder) && probes.covers(keychain, folder) }
        return probe.takeIf { all }
    }

    /**
     * The keychains a `security` [subcommand] reads, its arguments from [from] in [read] as its `getopt` reads them:
     * options in clusters, a value attached or the next word, up to `--` or the first word that is no option; every word
     * after is a keychain, redirections aside. Null when an option is unknown or its value is missing, a call `security`
     * refuses.
     */
    private fun keychainsOf(
        read: Read,
        from: Int,
        subcommand: String,
    ): List<String>? {
        val words = read.words
        val values = if (subcommand == FIND_INTERNET_PASSWORD) INTERNET_VALUES else GENERIC_VALUES
        val arguments = words.indices.filter { it >= from && !read.redirects[it] }.map { words[it] }
        var i = 0
        while (i < arguments.size) {
            val word = arguments[i]
            if (word == "--") {
                i++
                break
            }
            if (word.length < 2 || !word.startsWith("-")) break
            var k = 1
            while (k < word.length) {
                val option = word[k]
                when (option) {
                    in values -> {
                        // The rest of the word is the value, else the next word.
                        if (k == word.length - 1 && ++i >= arguments.size) return null
                        break
                    }
                    in FLAGS -> k++
                    else -> return null
                }
            }
            i++
        }
        return arguments.drop(i)
    }

    /** [word] as the words it is matched as: those around each escaped blank, `git\ push` as `git push`, else itself. */
    private fun wordsOf(word: ShellCommands.Word): List<String> =
        if (word.escapedBlank) word.text.split(BLANKS).filter { it.isNotEmpty() } else listOf(word.text)

    /**
     * One command's [words], each test over the words from an index to the end answered once for the whole command,
     * so [idOf] reads a long command in about linear time (Loop-169), not once for each word it starts at.
     */
    private class Suffixes(
        val words: List<String>,
    ) {
        private val tables = HashMap<String, BooleanArray>()

        /** True when the word at an index from [from] on passes [test], whose answers are kept under [key]. */
        fun any(
            from: Int,
            key: String,
            test: (Int) -> Boolean,
        ): Boolean {
            val table =
                tables.getOrPut(key) {
                    val table = BooleanArray(words.size + 1)
                    for (k in words.indices.reversed()) table[k] = table[k + 1] || test(k)
                    table
                }
            return table[from.coerceIn(0, words.size)]
        }
    }

    /**
     * The command in [suffixes] from [start], and, when it is a `gh` call that does what a denied one does another
     * way, that call's words: a merge through `gh api`, by its REST endpoint with `PUT` or the `mergePullRequest`
     * mutation, is `gh pr merge`, and `gh auth status --show-token` (or `-t`) is `gh auth token`. Each with the index
     * its program stands at.
     */
    private fun equivalents(
        suffixes: Suffixes,
        start: Int,
    ): List<Pair<Suffixes, Int>> {
        val words = suffixes.words
        val program = words[start]
        if (!DeniedCommands.runs(program, DeniedCommands.GH)) return listOf(suffixes to start)
        val api = words.indexOfSubcommand("api", start + 1)
        val auth = words.indexOfSubcommand("auth", start + 1)
        val status = auth?.let { words.indexOfSubcommand("status", it + 1) }
        val equivalent =
            when {
                api != null && mergesByApi(suffixes, api + 1) -> listOf(program, "pr", "merge")
                status != null && suffixes.any(status + 1, "show token") { words[it] == "--show-token" || words[it] == "-t" } ->
                    listOf(program, "auth", "token")
                else -> null
            }
        return listOfNotNull(suffixes to start, equivalent?.let { Suffixes(it) to 0 })
    }

    /** True when the `gh api` arguments from [from] in [suffixes] merge a pull request, see [equivalents]. */
    private fun mergesByApi(
        suffixes: Suffixes,
        from: Int,
    ): Boolean {
        val words = suffixes.words
        val put =
            suffixes.any(from, "put") { k ->
                val word = words[k]
                val method =
                    when {
                        word == "-X" || word == "--method" -> words.getOrNull(k + 1)
                        word.startsWith("--method=") -> word.removePrefix("--method=")
                        word.startsWith("-X") -> word.removePrefix("-X")
                        else -> null
                    }
                method.equals("PUT", ignoreCase = true)
            }
        if (put && suffixes.any(from, "merge endpoint") { MERGE_ENDPOINT.containsMatchIn(words[it]) }) return true
        val graphql = suffixes.any(from, "graphql") { words[it] == "graphql" }
        return graphql && suffixes.any(from, "merge mutation") { "mergePullRequest" in words[it] }
    }

    /** How strongly an entry matched, see [idOf]. */
    private data class Rank(
        val violation: Boolean,
        val words: Int,
        val narrowed: Boolean,
    ) : Comparable<Rank> {
        override fun compareTo(other: Rank): Int = compareValuesBy(this, other, { it.violation }, { it.words }, { it.narrowed })
    }

    /**
     * True when these words, one command from its program at [start], match [prefix] and, when set, name a branch
     * under [refs].
     */
    private fun Suffixes.matches(
        start: Int,
        prefix: List<String>,
        refs: List<String>,
        launcherPath: String?,
    ): Boolean {
        val program = prefix[0]
        if (!DeniedCommands.runs(words[start], program) && !(program == DeniedCommands.LOOP && words[start] == launcherPath)) return false
        var i = if (program == DeniedCommands.GIT) DeniedCommands.afterGitOptions(words, start + 1) else start + 1
        val (options, positional) = prefix.drop(1).partition { it.startsWith("-") }
        if (positional.isNotEmpty()) {
            if (program == DeniedCommands.GIT && i < words.size && (words[i].startsWith("$") || words[i].startsWith("`"))) {
                // A subcommand from a substitution or a variable may be any one word subcommand.
                if (positional.size != 1) return false
                i++
            } else {
                for (word in positional) i = (words.indexOfSubcommand(word, i) ?: return false) + 1
            }
        }
        // For a push, a word that forces counts as the force option too.
        val push = program == DeniedCommands.GIT && positional == listOf(PUSH)
        val given =
            options.all { option ->
                any(i, "option $push $option") { k ->
                    sameOption(words[k], option) || (push && forces(words[k]) && sameOption(FORCE, option))
                }
            }
        if (!given) return false
        return refs.isEmpty() || any(i, "refs $refs") { k -> !words[k].startsWith("-") && namesRef(words[k], refs) }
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

    /** True when this `git push` [argument] forces: a `+refspec` or a `--force` form. */
    private fun forces(argument: String): Boolean = (argument.length > 1 && argument.startsWith("+")) || argument.startsWith(FORCE)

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

    /**
     * True when these words, from [start], hold a denied command or an operator command via [launcherPath]: a prefix's
     * words in a row, or its words that are not options in a row and each of its option words anywhere after them up
     * to the end of the command (Loop-169), `;`, `&`, `|` or a newline, in a short cluster too, so `git commit -m x
     * --no-verify` and `git commit -nm x` hold `git commit --no-verify` and `git commit -n`.
     */
    private fun Flat.holdsDeniedAt(
        start: Int,
        launcherPath: String?,
    ): Boolean {
        if (launcherPath != null &&
            words[start] == launcherPath &&
            start + 1 < words.size &&
            words[start + 1] in DeniedCommands.OPERATOR_SUBCOMMANDS
        ) {
            return true
        }
        return this@DenyMatcher.words.any { prefix ->
            if (!DeniedCommands.runs(words[start], prefix[0])) return@any false
            var from = start + 1
            if (prefix[0] == DeniedCommands.GIT) {
                from = DeniedCommands.afterGitOptions(words, from)
                // A subcommand from a substitution or a variable may be any of them.
                if (from < words.size && words[from].startsWith("$")) return@any true
            }
            inRow(prefix.drop(1), from) || withOptionsAnywhere(prefix.drop(1), from)
        }
    }

    /** True when [rest], a prefix's words after its program, stand in a row from the word at [from]. */
    private fun Flat.inRow(
        rest: List<String>,
        from: Int,
    ): Boolean = rest.indices.all { k -> from + k < words.size && words[from + k] == rest[k] }

    /** True when [rest]'s words that are not options stand in a row from [from], and each option word after them. */
    private fun Flat.withOptionsAnywhere(
        rest: List<String>,
        from: Int,
    ): Boolean {
        val (options, positional) = rest.partition { it.startsWith("-") }
        if (options.isEmpty() || !inRow(positional, from)) return false
        return options.all { option -> optionAfter(from + positional.size - 1, option) }
    }

    private companion object {
        /** How deep a quoted script or a substitution is read for its commands, see [commandsOf]. */
        const val MAX_DEPTH = 8

        const val PUSH = "push"

        const val SECURITY = "security"

        const val FIND_INTERNET_PASSWORD = "find-internet-password"

        /** The `security` subcommands of `token_read` that name the keychains they read (Loop-234). */
        val SECURITY_READERS = setOf("find-generic-password", FIND_INTERNET_PASSWORD)

        /** The options of `find-generic-password` that take a value, and those of `find-internet-password`. */
        const val GENERIC_VALUES = "acCDGjls"
        const val INTERNET_VALUES = "acCdDjlpPrst"

        /** The options of both that take none, `-g` and `-w`. */
        const val FLAGS = "gw"

        /** The words that may change the folder a relative keychain resolves against. */
        val FOLDER_CHANGES = setOf("cd", "pushd", "popd")

        /** The programs that run a command with more arguments than it is written with. */
        val ADDERS = listOf("xargs", "parallel")

        const val FORCE = "--force"

        /** What ends a command in the flat text [isDenied] reads, and the token it becomes, which no word break splits. */
        val COMMAND_END = Regex("[;&|\n]")
        const val END = "\u0001"

        val BLANKS = Regex("""\s+""")

        /** A short option of a prefix, `-f`, and a cluster of short options an argument may give it in, `-uf`. */
        val SHORT_OPTION = Regex("-[A-Za-z0-9]")
        val SHORT_CLUSTER = Regex("-[A-Za-z0-9]{2,}")

        /** The REST endpoint that merges a pull request, `repos/<owner>/<repo>/pulls/<number>/merge`. */
        val MERGE_ENDPOINT = Regex("""(^|/)repos/[^?]+/pulls/[^/?]+/merge/?(\?.*)?$""")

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
            val shell = line.split(DeniedCommands.WORD_BREAKS[1]).any { ScriptRunners.isShell(it) }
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
     * or a double quote, an ANSI-C quote `$'`, a substitution `$(`, a backtick, or arithmetic `$((` or `((`.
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
                    ANSI ->
                        when (c) {
                            '\\' -> i++
                            SINGLE -> open.removeLast()
                        }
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
                            line.startsWith("$'", i) -> i += opened(ANSI, 1)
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
    private const val ANSI = 'q'
    private const val DOUBLE = '"'
    private const val BACKTICK = '`'
    private const val SUBSTITUTION = '('
    private const val ARITHMETIC = 'a'
    private const val ARITHMETIC_PAREN = 'p'

    /** What ends a shell word besides a blank: the shell's operators. */
    private const val WORD_END = ";&|()<>"
}

/**
 * A shell command as the commands it runs (Loop-163), for [DenyMatcher.idOf]: each [Command] its [Word]s, a command
 * ending at `;`, `&`, `|`, a newline, `(`, `)`, or a `{` or `}` that starts a word. Blanks end a word. A redirection
 * (`>f`, `2>/dev/null`, `<in`, `>>log`, `2>&1`, `&>f`, `<<EOF`, `<<<x`) is its operator, with its file descriptor, and
 * a target word marked [Word.redirect], so `>&` and `&>` end no command (Loop-176); a `<` whose target is a `<(...)`
 * leaves that word unmarked, as the file a shell before it reads. Quotes are removed, `$'...'` read as one quote, a
 * backslash outside quotes keeps the next character (an escaped blank stays in the word, an escaped newline joins the
 * lines), and a `#` that starts a word comments out the rest of its line. A `$(...)` and a backtick outside single
 * quotes stay in their word as written and are given as the word's scripts, so are those inside a `$((...))` or a
 * `${...}`, which stay in their word too, and a process substitution `<(...)` or `>(...)` is a word of its own with its
 * script (Loop-176). Nothing is expanded, and an unterminated quote or substitution runs to the end of the text. It
 * reads which commands a text runs, it is not a shell.
 */
internal object ShellCommands {
    /**
     * One word: its [text] without quotes, whether any part of it was [quoted], the [scripts] it substitutes, whether
     * it holds a blank a backslash escaped ([escapedBlank]), and whether it is the target of a redirection
     * ([redirect]), a file and no argument (Loop-176).
     */
    data class Word(
        val text: String,
        val quoted: Boolean,
        val scripts: List<String>,
        val escapedBlank: Boolean = false,
        val redirect: Boolean = false,
    ) {
        /** True when the word is one substitution and nothing else, a `$(...)`, a backtick or a `<(...)` (Loop-176). */
        val substitution: Boolean get() = scripts.size == 1 && WHOLE_SUBSTITUTION.matches(text)
    }

    /** One command: its [words], and whether a pipe, `|` or `|&`, feeds its output to the next command ([pipe]). */
    data class Command(
        val words: List<Word>,
        val pipe: Boolean,
    )

    private const val COMMAND_ENDS = ";&\n()"

    private const val DOUBLE_QUOTE_ESCAPES = "\"\\\$`"

    /** The characters a backslash escapes inside backticks, `\``, `\$` and `\\`. */
    private const val BACKTICK_ESCAPES = "`\$\\"

    /** The file descriptor of a redirection, `2` in `2>/dev/null`. */
    private val FILE_DESCRIPTOR = Regex("[0-9]+")

    /** A word that is one substitution, an arithmetic aside, see [Word.substitution]. */
    private val WHOLE_SUBSTITUTION = Regex("""\$\((?!\().*\)|`.*`|<\(.*\)""", RegexOption.DOT_MATCHES_ALL)

    fun of(text: String): List<Command> {
        val commands = mutableListOf<Command>()
        var command = mutableListOf<Word>()
        val word = StringBuilder()
        val scripts = mutableListOf<String>()
        var inWord = false
        var quoted = false
        var escapedBlank = false
        // The next word is the target of a redirection.
        var redirect = false

        fun endWord() {
            if (inWord) {
                command += Word(word.toString(), quoted, scripts.toList(), escapedBlank, redirect)
                redirect = false
            }
            word.clear()
            scripts.clear()
            inWord = false
            quoted = false
            escapedBlank = false
        }

        fun endCommand(pipe: Boolean = false) {
            endWord()
            redirect = false
            if (command.isNotEmpty()) commands += Command(command, pipe)
            command = mutableListOf()
        }

        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '|' -> {
                    val next = text.getOrNull(i + 1)
                    if (next == '|' || next == '&') i++
                    endCommand(pipe = next != '|')
                }
                c == '&' && text.getOrNull(i + 1) == '>' || (c == '<' || c == '>') && text.getOrNull(i + 1) != '(' -> {
                    // A file descriptor before the operator, `2>`, is part of it, not a word.
                    if (inWord && !quoted && scripts.isEmpty() && FILE_DESCRIPTOR.matches(word)) {
                        word.clear()
                        inWord = false
                    }
                    endWord()
                    val end = redirectionEnd(text, i)
                    redirect = !(text.substring(i, end) == "<" && text.startsWith("<(", skipBlanks(text, end)))
                    i = end
                    continue
                }
                c in COMMAND_ENDS -> endCommand()
                (c == '{' || c == '}') && !inWord -> endCommand()
                (c == '<' || c == '>') && text.getOrNull(i + 1) == '(' -> {
                    // A process substitution is a word of its own, its script read as a `$(...)` is.
                    endWord()
                    i = substitution(text, i, word, scripts)
                    inWord = true
                }
                c.isWhitespace() -> endWord()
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
                c == '$' && text.startsWith("$'", i) -> {
                    i = ansiQuoted(text, i + 2, word)
                    quoted = true
                    inWord = true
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
                    if (next != null && next != '\n') {
                        word.append(next)
                        inWord = true
                        if (next.isWhitespace()) escapedBlank = true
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

    /** The index after the redirection operator at [start] of [text], `>`, `>>`, `>&`, `>|`, `&>`, `<`, `<<-`, `<<<`, `<&`. */
    private fun redirectionEnd(
        text: String,
        start: Int,
    ): Int {
        var i = start + 1
        while (i < text.length && text[i] in "<>") i++
        if (i < text.length && text[i] in "&|" && text[start] != '&') i++
        if (text.startsWith("<<", start) && !text.startsWith("<<<", start) && text.getOrNull(i) == '-') i++
        return i
    }

    /** The index of the first character of [text] from [from] that is no blank of a line. */
    private fun skipBlanks(
        text: String,
        from: Int,
    ): Int {
        var i = from
        while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
        return i
    }

    /**
     * Appends the ANSI-C quoted text `$'...'` whose content starts at [start] of [text] to [word], a backslash escaping
     * the next character, and gives the index of the closing quote.
     */
    private fun ansiQuoted(
        text: String,
        start: Int,
        word: StringBuilder,
    ): Int {
        var i = start
        while (i < text.length && text[i] != '\'') {
            if (text[i] == '\\' && i + 1 < text.length) {
                i++
                when (val escaped = text[i]) {
                    'n' -> word.append('\n')
                    't' -> word.append('\t')
                    '\'', '"', '\\', '?' -> word.append(escaped)
                    else -> word.append('\\').append(escaped)
                }
            } else {
                word.append(text[i])
            }
            i++
        }
        return i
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
                c == '`' || text.startsWith("$(", i) || text.startsWith("\${", i) -> i = substitution(text, i, word, scripts)
                else -> word.append(c)
            }
            i++
        }
        return i
    }

    /**
     * Appends the substitution, the arithmetic or the `${...}` that starts at [start] of [text] to [word] as written, a
     * substitution's script to [scripts], also each one inside an arithmetic or a `${...}`, and gives the index of its
     * last character.
     */
    private fun substitution(
        text: String,
        start: Int,
        word: StringBuilder,
        scripts: MutableList<String>,
    ): Int {
        val end =
            when {
                text[start] == '`' -> closingBacktick(text, start + 1)
                text.startsWith("\${", start) -> closingBrace(text, start + 2)
                else -> closingParen(text, start + 1)
            }
        val inside = { from: Int -> text.substring(minOf(from, text.length), minOf(end, text.length)) }
        when {
            text[start] == '`' -> scripts += unescapedBackticks(inside(start + 1))
            text.startsWith("\${", start) -> scripts += scriptsIn(inside(start + 2))
            text.startsWith("$((", start) -> scripts += scriptsIn(inside(start + 3))
            else -> scripts += inside(start + 2)
        }
        val last = minOf(end, text.length - 1)
        word.append(text, start, last + 1)
        return last
    }

    /**
     * The scripts of the substitutions in [text], a `${...}` or an arithmetic's content, quoted ones aside. A `${` or a
     * `$((` nested in it is read in the same pass, its content being more of the same, so a deep nesting neither
     * recurses nor reads a text twice (Loop-176).
     */
    private fun scriptsIn(text: String): List<String> {
        val scripts = mutableListOf<String>()
        val ignored = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' -> i++
                c == '\'' -> i = text.indexOf('\'', i + 1).let { if (it < 0) text.length else it }
                c == '"' -> i = doubleQuoted(text, i + 1, ignored, scripts)
                text.startsWith("\${", i) -> i++
                text.startsWith("$((", i) -> i += 2
                c == '`' || text.startsWith("$(", i) -> i = substitution(text, i, ignored, scripts)
            }
            i++
        }
        return scripts
    }

    /** The text inside backticks as the script it runs: `\``, `\$` and `\\` lose their backslash. */
    private fun unescapedBackticks(text: String): String {
        val script = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text[i] == '\\' && i + 1 < text.length && text[i + 1] in BACKTICK_ESCAPES) i++
            script.append(text[i])
            i++
        }
        return script.toString()
    }

    /** The index of the backtick that closes a substitution whose content starts at [from], an escaped one skipped. */
    private fun closingBacktick(
        text: String,
        from: Int,
    ): Int {
        var i = from
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i++
                '`' -> return i
            }
            i++
        }
        return text.length
    }

    /** The index of the `}` that closes a `${` whose content starts at [from], nested ones, quotes and substitutions skipped. */
    private fun closingBrace(
        text: String,
        from: Int,
    ): Int {
        var depth = 1
        var i = from
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' -> i++
                c == '\'' -> i = text.indexOf('\'', i + 1).let { if (it < 0) text.length else it }
                c == '"' -> i = closingDoubleQuote(text, i + 1)
                c == '`' -> i = closingBacktick(text, i + 1)
                text.startsWith("$(", i) -> i = closingParen(text, i + 1)
                text.startsWith("\${", i) -> {
                    depth++
                    i++
                }
                c == '}' -> if (--depth == 0) return i
            }
            i++
        }
        return text.length
    }

    /** The index of the `)` that closes the `(` at [open] of [text], quotes skipped, or the text's length. */
    private fun closingParen(
        text: String,
        open: Int,
    ): Int {
        var depth = 0
        var i = open
        while (i < text.length) {
            when {
                text[i] == '\\' -> i++
                text.startsWith("$'", i) -> i = ansiEnd(text, i + 2)
                text[i] == '\'' -> i = text.indexOf('\'', i + 1).let { if (it < 0) text.length else it }
                text[i] == '"' -> i = closingDoubleQuote(text, i + 1)
                text[i] == '(' -> depth++
                text[i] == ')' -> if (--depth == 0) return i
            }
            i++
        }
        return text.length
    }

    /** The index of the `"` that closes a double quote whose content starts at [from], substitutions skipped. */
    private fun closingDoubleQuote(
        text: String,
        from: Int,
    ): Int {
        var i = from
        while (i < text.length) {
            when {
                text[i] == '\\' -> i++
                text[i] == '"' -> return i
                text[i] == '`' -> i = closingBacktick(text, i + 1)
                text.startsWith("$(", i) -> i = closingParen(text, i + 1)
            }
            i++
        }
        return text.length
    }

    /** The index of the `'` that closes an ANSI-C quote whose content starts at [from]. */
    private fun ansiEnd(
        text: String,
        from: Int,
    ): Int {
        var i = from
        while (i < text.length && text[i] != '\'') i += if (text[i] == '\\') 2 else 1
        return minOf(i, text.length)
    }
}

/**
 * The programs that run a script, for [DenyMatcher.idOf]: a quoted argument they run as a script, or the output of a
 * substitution they run (Loop-163, Loop-176). A runner counts only where a program stands ([programs]), found with the
 * command's redirections set aside, and no word that starts with `-` is a program: the first word of a command once
 * its assignments (`FOO=1`, `A[0]=1`) are skipped, the word after a shell keyword (`if`, `then`, `do`, `!`,
 * `coproc`), the command a wrapper runs (`env`, `sudo`, `doas`, `timeout`, `gtimeout`, `arch`, `systemd-run`, `nice`,
 * `nohup`, `exec`, `command`, `xargs`, `stdbuf`, `setsid`, `time`, `watch`, `nsenter`, `chroot`, `unshare`, `strace`,
 * `parallel`, `docker exec`, `docker run`, `podman exec`, `podman run`, `kubectl exec`, `runuser -u <user>`, ...,
 * after their options, their values and their own arguments, `sudo -Hu alice` giving `-u` its value), the command
 * after a `find -exec`, the unquoted command of `git submodule foreach` and the command of `git bisect run`. So `grep
 * su -c 'git push' f` and `gh issue create --label bash --body "..."` run nothing.
 *
 * - a shell, `sh`, `bash`, `zsh`, `dash`, `ksh`, `fish`, `csh`, `tcsh`, `ash`, `mksh`, `rbash`, by name or path,
 *   `$SHELL` or `${SHELL}`, quoted or not, runs the quoted arguments after an option cluster that holds `c` (`bash
 *   -lc '...'`, `"bash" -o pipefail -c '...'`, `bash -eou pipefail -c '...'`, `bash -login -c '...'`, `zsh -opipefail
 *   -c '...'`, its options read as [shellValues] reads them, and after the first later `c` cluster when that reading
 *   finds no script) or, for `fish`, after `--command`, `-C` or `--init-command`, and a `<(...)` given as its script
 *   file (`bash <(echo '...')`), so `bash script.sh "..."` runs nothing. Behind a program not listed, `git` and `find` included, a shell that a `c`
 *   cluster follows runs its script wherever it stands (`uv run bash -c '...'`, `ssh host sh -c '...'`, also the
 *   mention `grep sh -c '...' f`), as on main;
 * - `eval`, quoted or not, runs the quoted arguments after it; `trap` its first operand when a signal follows, not
 *   with `-p`, `-l` or `-`; `watch` its command when it is quoted (`watch -n 5 '...'`), not the arguments of an
 *   unquoted one (`watch echo '...'`); `source` and `.` a `<(...)`;
 * - `git rebase -x` (or `--exec`) runs its value and `git submodule foreach` its command when it is quoted;
 * - `su` and `runuser` with `-c` or `--command`, `sudo` with `-s`, `-i`, `--shell` or `--login`, `doas -s`, `env`
 *   with `-S` or `--split-string`, also in a cluster of `-i`, `-v` or `-0` (`-iS`), `script -c`, `sg <group> -c` and
 *   `flock <file> -c`, when the option is one of the program's own, with only options, their values and its own
 *   arguments before it (`su - deploy -c '...'`, `sudo -u deploy -s '...'`), so `sudo grep -s 'git push' f` runs
 *   nothing. The script is the word after the option, or a value attached to it (`env -S'...'`, `env -iS'...'`, `su
 *   --command='...'`); after `sudo` and `doas`, every quoted word after it. An attached `env -S'...'` or `env
 *   -iS'...'` runs wherever `env` stands, also behind a program not listed (`ssh host env -S'...'`), and the words
 *   after `env`'s script are its arguments (`env -Sgit push origin main`);
 * - a command whose output a pipe feeds to a bare shell, one given only options (`echo '...' | bash -euo pipefail`),
 *   or to `xargs` running a shell (`echo '...' | xargs sh -c`), runs its quoted arguments.
 *
 * A script that is a whole `$(...)`, backtick or `<(...)` runs that substitution's output, so its commands' quoted
 * arguments are scripts too (`sh -c "$(echo '...')"`). The `-c`, `-e`, `-s` or `-S` argument of any other program is
 * not a script (`grep -e "git push"`), and neither is the code an interpreter runs (`python3 -c`, `node -e`, `perl
 * -e`, `ruby -e`, `osascript -e`, `ssh host '...'`).
 */
internal object ScriptRunners {
    /**
     * Where a command's scripts are: the words from index [from] until [until], exclusive, and the [attached] value of
     * an option. When [file] is set the words are a file a shell reads, so only a `<(...)` among them runs.
     */
    data class Scripts(
        val from: Int,
        val attached: String? = null,
        val until: Int = Int.MAX_VALUE,
        val file: Boolean = false,
    ) {
        fun holds(index: Int): Boolean = index in from until until
    }

    /** The shells, by name. */
    val SHELLS = setOf("sh", "bash", "zsh", "dash", "ksh", "fish", "csh", "tcsh", "ash", "mksh", "rbash")

    private val SHELL_VARIABLES = setOf("\$SHELL", "\${SHELL}")

    /** A shell's long options that take a separate value, bash's also with one dash, and zsh's `--emulate`. */
    private val SHELL_LONG_OPTIONS_WITH_VALUE = setOf("--rcfile", "--init-file", "-rcfile", "-init-file", "--emulate")

    /** bash's long options that take no value, which bash also reads with one dash (`bash -login -c '...'`). */
    private val BASH_LONG_OPTIONS =
        (
            "-debug -debugger -dump-po-strings -dump-strings -help -login -noediting -noprofile -norc -posix -pretty-print " +
                "-restricted -verbose -version -wordexp"
        ).split(" ").toSet()

    /** The shells that read the rest of a cluster after `o` as its value (`zsh -opipefail`, `ksh -eopipefail`). */
    private val ATTACHED_O_SHELLS = setOf("zsh", "ksh", "mksh")

    /** fish's options whose value is a script it runs, `-c`, `--command`, `-C` and `--init-command`. */
    private val FISH_SCRIPT_OPTIONS = setOf("--command", "-C", "--init-command")

    /** fish's script options with their value attached, `--command='...'`, its first group the script. */
    private val FISH_ATTACHED = Regex("(?s)--(?:init-)?command=(.*)")

    /** A cluster of short options, `-euo`, `+O`. */
    private val SHORT_CLUSTER = Regex("[-+][A-Za-z]+")

    /** An option cluster that holds `c`, `-c`, `-lc` or `-ce`. */
    private val C_CLUSTER = Regex("-[A-Za-z]*c[A-Za-z]*")

    /** A variable assignment before a command, `FOO=1`, `PATH+=:/x`, `A[0]=1`. */
    private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*(\\[[^]]*])?\\+?=.*", RegexOption.DOT_MATCHES_ALL)

    /** The shell keywords a command may follow. */
    private val KEYWORDS = setOf("if", "then", "else", "elif", "do", "while", "until", "!", "coproc")

    private const val EVAL = "eval"

    private const val TRAP = "trap"

    private const val FISH = "fish"

    private val SOURCE = setOf("source", ".")

    private const val FIND = "find"

    private val FIND_EXEC = setOf("-exec", "-execdir", "-ok", "-okdir")

    private const val XARGS = "xargs"

    /**
     * A program that runs a script by its own [script] option, a value [attached] to it (an option word it matches,
     * its first group the script), or that [wraps] a command: the word after its options, their values ([withValue])
     * and its own [positionals] runs as a program. A program
     * named with a [subcommand] (`docker exec`) is that program only when its first word after options is that
     * subcommand. When [all] is false only the word after the [script] option is a script, else every word after it is.
     * When [quotedCommand] is set and the word it wraps is quoted, that word is its script (`watch '...'`). An option of
     * [wrapsWith] makes it wrap the command after that option's value (`runuser -u alice -- ...`). When [splits] is
     * set the words after the script are its arguments (`env -Sgit push origin main` runs `git push origin main`).
     */
    private class Program(
        val name: String,
        val withValue: Set<String> = emptySet(),
        val positionals: Int = 0,
        val wraps: Boolean = true,
        val script: Regex? = null,
        val attached: Regex? = null,
        val all: Boolean = false,
        val subcommand: String? = null,
        val quotedCommand: Boolean = false,
        val wrapsWith: Set<String> = emptySet(),
        val splits: Boolean = false,
    )

    private val SU =
        Program(
            "su",
            setOf("-s", "-g", "-G", "-w", "--shell", "--group", "--supp-group", "--whitelist-environment"),
            positionals = 1,
            wraps = false,
            script = Regex("-[A-Za-z]*c|--command|--session-command"),
            attached = Regex("(?s)--(?:session-)?command=(.*)"),
        )

    private val ENV =
        Program(
            "env",
            setOf("-u", "-C", "-P", "-a", "--unset", "--chdir", "--argv0"),
            script = Regex("-[0iv]*S|--split-string"),
            // `-S'...'`, also in a cluster of options that take no value (`-iS'...'`, `-ivS'...'`).
            attached = Regex("(?s)(?:--split-string=|-[0iv]*S(?=.))(.*)"),
            splits = true,
        )

    private val DOCKER_EXEC = setOf("-e", "-u", "-w", "--env", "--env-file", "--user", "--workdir", "--detach-keys")

    private val DOCKER_RUN =
        DOCKER_EXEC +
            (
                "-a -c -h -l -m -p -v --add-host --annotation --attach --blkio-weight --blkio-weight-device --cap-add " +
                    "--cap-drop --cgroup-parent --cgroupns --cidfile --cpu-period --cpu-quota --cpu-rt-period " +
                    "--cpu-rt-runtime --cpu-shares --cpus --cpuset-cpus --cpuset-mems --device --device-cgroup-rule " +
                    "--device-read-bps --device-read-iops --device-write-bps --device-write-iops --dns --dns-option " +
                    "--dns-search --domainname --entrypoint --expose --gpus --group-add --health-cmd --health-interval " +
                    "--health-retries --health-start-interval --health-start-period --health-timeout --hostname --ip --ip6 " +
                    "--ipc --isolation --kernel-memory --label --label-file --link --link-local-ip --log-driver --log-opt " +
                    "--mac-address --memory --memory-reservation --memory-swap --memory-swappiness --mount --name --net " +
                    "--network --network-alias --oom-score-adj --pid --pids-limit --platform --publish --pull --restart " +
                    "--runtime --security-opt --shm-size --stop-signal --stop-timeout --storage-opt --sysctl --tmpfs " +
                    "--ulimit --userns --uts --volume --volume-driver --volumes-from"
            ).split(" ").toSet()

    private val KUBECTL_EXEC =
        "-c -n -f -s --container --namespace --filename --context --cluster --kubeconfig --server --user --pod-running-timeout"
            .split(" ")
            .toSet()

    private val PROGRAMS =
        listOf(
            SU,
            Program(
                "runuser",
                SU.withValue + setOf("-u", "--user"),
                positionals = 1,
                wraps = false,
                script = SU.script,
                attached = SU.attached,
                wrapsWith = setOf("-u", "--user"),
            ),
            Program(
                "sudo",
                (
                    "-u -g -C -D -h -p -r -t -U -T --user --group --close-from --chdir --host --prompt --role --type --other-user " +
                        "--command-timeout"
                ).split(" ").toSet(),
                script = Regex("-[A-Za-z]*[si]|--shell|--login"),
                all = true,
            ),
            Program("doas", setOf("-u", "-C"), script = Regex("-[A-Za-z]*s"), all = true),
            ENV,
            Program(
                "script",
                "-E -I -O -B -T -m --echo --log-in --log-out --log-io --log-timing --logging-format".split(" ").toSet(),
                positionals = 1,
                wraps = false,
                script = Regex("-[A-Za-z]*c|--command"),
                attached = Regex("(?s)--command=(.*)"),
            ),
            Program("sg", positionals = 1, wraps = false, script = Regex("-c")),
            Program(
                "flock",
                setOf("-w", "-E", "--timeout", "--conflict-exit-code"),
                positionals = 1,
                script = Regex("-c|--command"),
                attached = Regex("(?s)--command=(.*)"),
            ),
            Program("watch", setOf("-n", "-q", "--interval", "--equexit"), quotedCommand = true),
            Program("timeout", setOf("-s", "-k", "--signal", "--kill-after"), positionals = 1),
            Program("gtimeout", setOf("-s", "-k", "--signal", "--kill-after"), positionals = 1),
            Program("arch", setOf("-arch", "-e", "-d")),
            Program(
                "systemd-run",
                (
                    "-u -p -E -M -H --unit --property --description --slice --uid --gid --nice --setenv --working-directory " +
                        "--machine --host --on-active --on-boot --on-startup --on-unit-active --on-unit-inactive " +
                        "--on-calendar --timer-property --path-property --socket-property"
                ).split(" ").toSet(),
            ),
            Program("nice", setOf("-n", "--adjustment")),
            Program(
                XARGS,
                (
                    "-I -n -P -L -d -E -s -a --max-args --max-procs --max-lines --delimiter --eof --arg-file --max-chars " +
                        "--process-slot-var"
                ).split(" ").toSet(),
            ),
            Program("stdbuf", setOf("-i", "-o", "-e", "--input", "--output", "--error")),
            Program("ionice", setOf("-c", "-n", "-p", "-P", "-u", "--class", "--classdata", "--pid", "--pgid", "--uid")),
            Program("chrt", positionals = 1),
            Program("taskset", positionals = 1),
            Program("caffeinate", setOf("-t", "-w")),
            Program("exec", setOf("-a")),
            Program("time", setOf("-f", "-o", "--format", "--output")),
            Program("nohup"),
            Program("setsid"),
            Program("command"),
            Program("builtin"),
            Program("unbuffer"),
            Program("busybox"),
            Program("nsenter", setOf("-t", "-S", "-G", "--target", "--setuid", "--setgid")),
            Program("chroot", setOf("--userspec", "--groups"), positionals = 1),
            Program(
                "unshare",
                (
                    "-S -G -R -w --setuid --setgid --root --wd --propagation --setgroups --map-user --map-group --map-users " +
                        "--map-groups"
                ).split(" ").toSet(),
            ),
            Program(
                "strace",
                "-e -o -p -s -u -a -E -b -I -O -P -S -X --output --attach --user --env --string-limit --trace --signal"
                    .split(" ")
                    .toSet(),
            ),
            Program(
                "parallel",
                (
                    "-j -S -a -d -E -I -C -n -N -L --jobs --sshlogin --arg-file --delimiter --colsep --joblog --results " +
                        "--tmpdir --max-args --timeout --delay --retries --tagstring --workdir --wd"
                ).split(" ").toSet(),
            ),
            Program("docker", DOCKER_EXEC, positionals = 1, subcommand = "exec"),
            Program("docker", DOCKER_RUN, positionals = 1, subcommand = "run"),
            Program("podman", DOCKER_EXEC, positionals = 1, subcommand = "exec"),
            Program("podman", DOCKER_RUN, positionals = 1, subcommand = "run"),
            Program("kubectl", KUBECTL_EXEC, positionals = 1, subcommand = "exec"),
        )

    /**
     * One command's words, and what is read of them once so a reading stays in proportion to the words: the next `c`
     * cluster from each word, and where the options of a program with a subcommand end from each word.
     */
    private class Line(
        val words: List<ShellCommands.Word>,
    ) {
        val texts = words.map { it.text }

        /** For each index, the first index from it whose word is a `c` cluster, the number of words when none is. */
        val clusters: IntArray by lazy {
            val next = IntArray(words.size + 1) { words.size }
            for (i in words.indices.reversed()) next[i] = if (C_CLUSTER.matches(texts[i])) i else next[i + 1]
            next
        }

        /** By program, where its options from an index end, see [optionsEnd]; -1 when not read yet. */
        val optionsEnds = HashMap<Program, IntArray>()

        /** By program, what [scan] gives from a state of its reading, see there. */
        val scans = HashMap<Program, HashMap<Long, Scan?>>()
    }

    /** True when [word], its quotes removed, names a shell, see [ScriptRunners]. */
    fun isShell(word: String): Boolean = word in SHELL_VARIABLES || SHELLS.any { DeniedCommands.runs(word, it) }

    /**
     * Where the scripts of [command] are, null when it runs none; [next] is the command after it. A redirection's
     * target is no word of the command here, so `2>/dev/null sh -c '...'` is a shell where a program stands.
     */
    fun of(
        command: ShellCommands.Command,
        next: ShellCommands.Command?,
    ): Scripts? {
        if (command.pipe && next != null && readsInput(next.words.filterNot { it.redirect })) return Scripts(0)
        val kept = command.words.indices.filterNot { command.words[it].redirect }
        val line = Line(kept.map { command.words[it] })
        val words = line.words
        val found = programs(line).firstNotNullOfOrNull { at(line, it) }
        val split = splitString(line.texts)
        val scripts = if (found?.attached == null && split != null) (found ?: Scripts(words.size)).copy(attached = split) else found
        // Back to the indices of the command's words, redirections included.
        val index = { i: Int -> if (i == Int.MAX_VALUE) i else kept.getOrElse(i) { command.words.size } }
        return scripts?.let { it.copy(from = index(it.from), until = index(it.until)) }
    }

    /**
     * The script of an attached `env -S'...'` or `--split-string=...` wherever `env` stands, also behind a program not
     * listed (`ssh host env -S'...'`, `gtimeout 60 env -S'...'`): `-S'...'` is one word no other program gives, also
     * in a cluster (`env -iS'...'`). One pass, `env`'s options read until a word that is none.
     */
    private fun splitString(texts: List<String>): String? {
        val attached = ENV.attached ?: return null
        var options = false
        var i = 0
        while (i < texts.size) {
            val text = texts[i]
            val script = if (options) attachedScript(attached, text) else null
            when {
                DeniedCommands.runs(text, ENV.name) -> options = true
                !options -> {}
                script != null -> return script + arguments(texts, i + 1)
                text.startsWith("-") -> if (takesNextWord(text, ENV.withValue)) i++
                else -> options = false
            }
            i++
        }
        return null
    }

    /**
     * The words of [texts] from [from] as the arguments of a script, each after a blank and in single quotes, so a word
     * stays one word (`env -Secho 'a; b'` gives `echo` one argument); empty when there are none.
     */
    private fun arguments(
        texts: List<String>,
        from: Int,
    ): String = texts.drop(from).joinToString("") { " '" + it.replace("'", "'\\''") + "'" }

    /** The script [text] holds when it is an option of [attached], its first group, null when it is none. */
    private fun attachedScript(
        attached: Regex,
        text: String,
    ): String? = attached.matchEntire(text)?.groupValues?.get(1)

    /**
     * The indices of [words] where a program stands, in order, see [ScriptRunners]. A work list, not a recursion: each
     * word is visited at most once, and a wrapper's options are read forward to the program it runs, so the work grows
     * with the words, also for a chain of wrappers or nested `find -exec` (Loop-176).
     */
    private fun programs(line: Line): List<Int> {
        val words = line.words
        val texts = line.texts
        val visited = BooleanArray(words.size)
        val found = BooleanArray(words.size)
        val work = ArrayDeque<Int>()
        work.add(0)
        // Every `-exec` from this index on is already in the work list.
        var execsFrom = words.size
        // Every shell that runs a script from this index on is already in the work list.
        var shellsFrom = words.size
        val shells by lazy { shellsWithScript(line) }
        while (work.isNotEmpty()) {
            var p = work.removeLast()
            var unlisted = false
            while (p < words.size && !visited[p] && ASSIGNMENT.matches(texts[p])) visited[p++] = true
            if (p >= words.size || visited[p]) continue
            visited[p] = true
            // A word that starts with `-` is an option, no program, so no option run is read twice.
            if (texts[p].startsWith("-")) continue
            found[p] = true
            val text = texts[p]
            when {
                DeniedCommands.runs(text, FIND) -> {
                    for (i in p + 1 until execsFrom) if (texts[i] in FIND_EXEC) work.add(i + 1)
                    execsFrom = minOf(execsFrom, p + 1)
                    unlisted = true
                }
                text in KEYWORDS -> work.add(p + 1)
                DeniedCommands.runs(text, DeniedCommands.GIT) -> {
                    gitCommand(texts, p)?.let(work::add)
                    unlisted = true
                }
                else -> {
                    val wrapped = programAt(line, p)?.let { (program, from) -> (scan(line, from, program) as? Wrapped)?.at }
                    when {
                        wrapped != null -> work.add(wrapped)
                        !runsScript(text) -> unlisted = true
                    }
                }
            }
            if (unlisted && p + 1 < shellsFrom) {
                // A program not listed, `git` and `find` among them, may wrap a shell (`uv run bash -c '...'`, `git
                // bisect run sh -c '...'`), as main read it. The shells after it not yet queued are a run of the
                // sorted list, so each is queued once and the pass stays linear.
                var k = shells.binarySearch(p + 1).let { if (it < 0) -it - 1 else it }
                while (k < shells.size && shells[k] < shellsFrom) work.add(shells[k++])
                shellsFrom = p + 1
            }
        }
        return words.indices.filter { found[it] }
    }

    /** True when [text] is a program [at] reads a script of by its name: a shell, `eval`, `trap`, `source` or `.`. */
    private fun runsScript(text: String): Boolean = isShell(text) || text == EVAL || text == TRAP || text in SOURCE

    /**
     * The indices of the words of [line] where a shell stands that runs a script, see [shell] (`bash -euo pipefail -c`,
     * `bash -X f -c`), so it runs that script wherever it stands. One pass: a shell's options are read once, the next
     * shell looked for after them, or after the `c` cluster a fallback read.
     */
    private fun shellsWithScript(line: Line): List<Int> {
        val found = mutableListOf<Int>()
        var i = 0
        while (i < line.words.size) {
            if (!isShell(line.texts[i])) {
                i++
                continue
            }
            val scripts = shell(line, i) ?: break
            if (!scripts.file) found.add(i)
            i = maxOf(i + 1, scripts.from)
        }
        return found
    }

    /** The program of [PROGRAMS] at [p] of [texts], with the index its options start [from], null when none is. */
    private fun programAt(
        line: Line,
        p: Int,
    ): Pair<Program, Int>? {
        val text = line.texts[p]
        return PROGRAMS.firstNotNullOfOrNull { program ->
            if (!DeniedCommands.runs(text, program.name)) return@firstNotNullOfOrNull null
            val subcommand = program.subcommand ?: return@firstNotNullOfOrNull program to p + 1
            val i = optionsEnd(line, p + 1, program)
            (program to i + 1).takeIf { line.texts.getOrNull(i) == subcommand }
        }
    }

    /**
     * The index of the first word of [line] from [from] that is no option of [program] nor an option's value. Each
     * word's end is kept once read, so a run of options many programs share (`find . -exec kubectl -n ns -exec kubectl
     * -n ns ...`, where `-exec` takes a value) is read once.
     */
    private fun optionsEnd(
        line: Line,
        from: Int,
        program: Program,
    ): Int {
        val texts = line.texts
        val ends = line.optionsEnds.getOrPut(program) { IntArray(texts.size) { -1 } }
        val read = mutableListOf<Int>()
        var i = from
        while (i < texts.size && ends[i] < 0 && texts[i].startsWith("-")) {
            read.add(i)
            i += if (takesNextWord(texts[i], program.withValue)) 2 else 1
        }
        val end = if (i < texts.size && ends[i] >= 0) ends[i] else i
        read.forEach { ends[it] = end }
        return end
    }

    /** The scripts the program at [p] of [words] runs, see [ScriptRunners]. */
    private fun at(
        line: Line,
        p: Int,
    ): Scripts? {
        val words = line.words
        val texts = line.texts
        val text = texts[p]
        return when {
            isShell(text) -> shell(line, p)
            text == EVAL -> Scripts(p + 1)
            text == TRAP -> trap(texts, p)
            text in SOURCE -> firstArgument(texts, p + 1)?.let { Scripts(it, until = it + 1, file = true) }
            DeniedCommands.runs(text, DeniedCommands.GIT) -> git(words, texts, p)
            else ->
                programAt(line, p)?.let { (program, from) ->
                    when (val scan = scan(line, from, program)) {
                        is Script -> {
                            val scripts = scan.scripts
                            scan.arguments?.let { scripts.copy(attached = scripts.attached + arguments(texts, it)) } ?: scripts
                        }
                        is Wrapped -> Scripts(scan.at, until = scan.at + 1).takeIf { program.quotedCommand && words[scan.at].quoted }
                        null -> null
                    }
                }
        }
    }

    /**
     * What a shell at [p] of [line] runs: the words after a `c` cluster (or fish's `--command`, `-C` or
     * `--init-command`), else its script file, its options and their values read as [shellValues] does. When options
     * were read and no script was found, a word the reader took wrongly may have hidden the `c` cluster, so the words
     * after the first later `c` cluster run, as main read every shell (`bash -X f -c '...'`, `zsh -oeu pipefail -c
     * '...'`): a gap in the reading falls back to main's reading and loses no id main gave.
     */
    private fun shell(
        line: Line,
        p: Int,
    ): Scripts? {
        val words = line.words
        val name = shellName(words[p].text)
        var options = false
        var i = p + 1
        var read: Scripts? = null
        while (i < words.size && read == null) {
            val text = words[i].text
            val attached = if (name == FISH) attachedScript(FISH_ATTACHED, text) else null
            val values = if (isShellOption(text) && text != "--") shellValues(name, text) else 0
            when {
                attached != null -> return Scripts(i + 1, attached)
                text == "--" -> read = Scripts(i + 1, until = i + 2, file = true)
                !isShellOption(text) -> read = Scripts(i, until = i + 1, file = true)
                values == null -> return Scripts(i + 1)
                else -> {
                    options = true
                    i += values + 1
                }
            }
        }
        if (read?.file == false || !options) return read
        val cluster = line.clusters[p + 1]
        return if (cluster < words.size) Scripts(cluster + 1) else read
    }

    /** The shell [text] names, `sh` for `/bin/sh`, null for `$SHELL`, whose rules are then bash's. */
    private fun shellName(text: String): String? = SHELLS.firstOrNull { DeniedCommands.runs(text, it) }

    /**
     * What `trap` at [p] of [texts] runs: its first operand, the action, when a signal follows it. `trap -p`, `trap -l`
     * and `trap - EXIT`, which resets, run nothing.
     */
    private fun trap(
        texts: List<String>,
        p: Int,
    ): Scripts? {
        val action = if (texts.getOrNull(p + 1) == "--") p + 2 else p + 1
        if (action + 1 >= texts.size || texts[action].startsWith("-")) return null
        return Scripts(action, until = action + 1)
    }

    /** The index of the first word of [texts] from [from] that is not an option, null when none is. */
    private fun firstArgument(
        texts: List<String>,
        from: Int,
    ): Int? = (from until texts.size).firstOrNull { !texts[it].startsWith("-") }

    /**
     * The index of the program `git` at [p] of [texts] runs: the first operand of `submodule foreach` (see
     * [foreachCommand]) or the word after `bisect run`, null when none is.
     */
    private fun gitCommand(
        texts: List<String>,
        p: Int,
    ): Int? {
        val sub = DeniedCommands.afterGitOptions(texts, p + 1)
        if (texts.getOrNull(sub) == "bisect" && texts.getOrNull(sub + 1) == "run") return (sub + 2).takeIf { it < texts.size }
        return foreachCommand(texts, p)
    }

    /** The index of the command of `git submodule foreach` at [p] of [texts], its first operand, null when none is. */
    private fun foreachCommand(
        texts: List<String>,
        p: Int,
    ): Int? {
        val sub = DeniedCommands.afterGitOptions(texts, p + 1)
        if (texts.getOrNull(sub) != "submodule") return null
        val foreach = firstArgument(texts, sub + 1)?.takeIf { texts[it] == "foreach" } ?: return null
        return firstArgument(texts, foreach + 1)
    }

    /**
     * What `git` at [p] of [words] runs: the value of `rebase -x` or `--exec`, the command of `submodule foreach` when
     * it is quoted (unquoted, it is a program, see [programs]).
     */
    private fun git(
        words: List<ShellCommands.Word>,
        texts: List<String>,
        p: Int,
    ): Scripts? {
        val sub = DeniedCommands.afterGitOptions(texts, p + 1)
        return when (texts.getOrNull(sub)) {
            "rebase" ->
                (sub + 1 until texts.size).firstNotNullOfOrNull { i ->
                    when {
                        texts[i] == "-x" || texts[i] == "--exec" -> Scripts(i + 1, until = i + 2)
                        texts[i].startsWith("--exec=") -> Scripts(i + 1, texts[i].removePrefix("--exec="), until = i + 1)
                        else -> null
                    }
                }
            "submodule" -> foreachCommand(texts, p)?.takeIf { words[it].quoted }?.let { Scripts(it, until = it + 1) }
            else -> null
        }
    }

    private sealed interface Scan

    /**
     * The program runs the scripts it gives by its own option. When [arguments] is set, the words from it on are the
     * arguments of the attached script (`env -S`), joined to it only for the script [at] reads, so a chain of such
     * programs is not joined once per program.
     */
    private data class Script(
        val scripts: Scripts,
        val arguments: Int? = null,
    ) : Scan

    /** The program wraps the command whose program stands [at]. */
    private data class Wrapped(
        val at: Int,
    ) : Scan

    /**
     * Reads the options and arguments of [program] in [line], [from] the word after its name (or its subcommand),
     * see [Program]; null when it runs nothing. What a state of the reading (its index, the positionals read and
     * wanted, whether it wraps) gives is kept once read, so a run of words many programs read alike (`find . -exec
     * ionice -c x -exec ionice -c x ...`, where `-exec` takes a value) is read once.
     */
    private fun scan(
        line: Line,
        from: Int,
        program: Program,
    ): Scan? {
        val words = line.words
        val kept = line.scans.getOrPut(program) { HashMap() }
        val read = mutableListOf<Long>()
        var positionals = 0
        var wanted = program.positionals
        var wraps = program.wraps
        var i = from
        val scan: Scan? =
            run {
                while (i < words.size) {
                    val state = ((i.toLong() * 16 + positionals) * 16 + wanted) * 2 + (if (wraps) 1 else 0)
                    if (state in kept) return@run kept[state]
                    read.add(state)
                    val text = words[i].text
                    val attached = program.attached?.let { attachedScript(it, text) }
                    val script = { at: Int -> Script(Scripts(at, until = if (program.all) Int.MAX_VALUE else at + 1)) }
                    when {
                        // `env -S git push origin main`: the script's word, then its arguments.
                        program.script?.matches(text) == true && program.splits && i + 2 < words.size ->
                            return@run Script(Scripts(i + 1, words[i + 1].text, until = i + 2), arguments = i + 2)
                        program.script?.matches(text) == true -> return@run script(i + 1)
                        attached != null ->
                            return@run Script(Scripts(i + 1, attached, until = i + 1), arguments = (i + 1).takeIf { program.splits })
                        text == "--" -> return@run if (wraps) Wrapped(i + 1).takeIf { i + 1 < words.size } else null
                        program.wrapsWith.any { text == it || text.startsWith("$it=") } -> {
                            // The option's value is the user, the command follows it.
                            wraps = true
                            wanted = 0
                            if ('=' !in text) i++
                        }
                        text.startsWith("-") && takesNextWord(text, program.withValue) -> {
                            // A cluster whose script option comes before the value option, `sudo -su alice '...'`.
                            if (text !in program.withValue && program.script?.matches(text.dropLast(1)) == true) {
                                return@run script(i + 2)
                            }
                            i++
                        }
                        text.startsWith("-") -> {}
                        positionals < wanted -> positionals++
                        else -> return@run if (wraps) Wrapped(i) else null
                    }
                    i++
                }
                null
            }
        read.forEach { kept[it] = scan }
        return scan
    }

    /**
     * True when the option word [text] takes the next word as its value: it is one of [withValue], or a cluster of
     * short options whose first option of [withValue] is its last letter (`-Hu alice`, `-dp 80:80`; in `-ualice` the
     * value is attached).
     */
    private fun takesNextWord(
        text: String,
        withValue: Set<String>,
    ): Boolean {
        if (text in withValue) return true
        if (text.startsWith("--") || text.length < 3) return false
        val first = (1 until text.length).firstOrNull { "-${text[it]}" in withValue } ?: return false
        return first == text.length - 1
    }

    /**
     * True when the command of [words] reads a script from its input: a bare shell, one given only options, none of
     * them a `c` cluster, or a shell `xargs` runs, see [ScriptRunners].
     */
    private fun readsInput(words: List<ShellCommands.Word>): Boolean {
        val line = Line(words)
        val texts = line.texts
        val chain = programs(line)
        val last = chain.lastOrNull()?.takeIf { isShell(texts[it]) } ?: return false
        if (chain.any { DeniedCommands.runs(texts[it], XARGS) }) return true
        val name = shellName(texts[last])
        var i = last + 1
        while (i < texts.size) {
            val text = texts[i]
            if (!isShellOption(text)) return false
            // The values of `-o`, `-eou` or `-O`, `pipefail`, are no script file; a script option reads no input.
            i += (shellValues(name, text) ?: return false) + 1
        }
        return true
    }

    /**
     * How many next words the option [text] of the shell [name] takes as values, null when it is an option whose
     * script follows (a `c` cluster, fish's `-C`). bash's long options take none (`-login`, `--norc`), also with one
     * dash, except `--rcfile` and `--init-file` (and zsh's `--emulate`), which take one. In a `-` or `+` cluster of
     * letters each `o` or `O` takes one, anywhere in it, as bash reads them (`-eou pipefail`, `-euoo pipefail
     * errexit`, `+Oe extglob`). zsh, ksh and mksh read the rest of the cluster after an `o` as its value
     * (`-opipefail`, `-eopipefail`), so the cluster takes no next word when that rest has three letters or more; a
     * shorter rest names no option they know (`zsh -eou pipefail`, which zsh refuses), and the cluster is read as bash
     * reads it, which may over read but loses no script. Any other word takes none.
     */
    private fun shellValues(
        name: String?,
        text: String,
    ): Int? =
        when {
            name == FISH && (text in FISH_SCRIPT_OPTIONS || FISH_ATTACHED.matches(text)) -> null
            text in SHELL_LONG_OPTIONS_WITH_VALUE -> 1
            text.startsWith("--") || (name != FISH && text in BASH_LONG_OPTIONS) -> 0
            C_CLUSTER.matches(text) -> null
            !SHORT_CLUSTER.matches(text) -> 0
            // An option name after the o, three letters or more (`-opipefail`), not a short rest (`-eou pipefail`).
            name in ATTACHED_O_SHELLS && text.length - text.indexOfFirst { it == 'o' || it == 'O' } > 3 -> 0
            else -> text.drop(1).count { it == 'o' || it == 'O' }
        }

    /** True when [text] is a shell's option word, `-e`, `+e`, `-euo`, `--norc`. */
    private fun isShellOption(text: String): Boolean = text.startsWith("-") || text.startsWith("+")
}

/**
 * A shell command as words (bl-135): split at blanks outside quotes, quotes removed, a backslash outside quotes
 * escaping the next character, and `;`, `&`, `|` and a newline as separator tokens. Nothing is expanded, and an
 * unterminated quote runs to the end of the text. It reads which commands a text runs for [DeniedCommands], it is not
 * a shell.
 */
internal object ShellTokens {
    /**
     * One word, or a separator between two commands. A word [substitutes] when it holds a `$(` or a backtick outside
     * single quotes, which a shell runs (Loop-169).
     */
    data class Token(
        val text: String,
        val separator: Boolean = false,
        val substitutes: Boolean = false,
    )

    private const val SEPARATORS = ";&|\n"

    private const val DOUBLE_QUOTE_ESCAPES = "\"\\\$`"

    fun of(command: String): List<Token> {
        val tokens = mutableListOf<Token>()
        val word = StringBuilder()
        var inWord = false
        var substitutes = false

        fun endWord() {
            if (inWord) tokens += Token(word.toString(), substitutes = substitutes)
            word.clear()
            inWord = false
            substitutes = false
        }

        /** True when the character at [at], outside single quotes and not escaped, starts a substitution. */
        fun startsSubstitution(at: Int): Boolean = command[at] == '`' || (command[at] == '$' && command.getOrNull(at + 1) == '(')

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
                        if (command[i] == '\\' && i + 1 < command.length && command[i + 1] in DOUBLE_QUOTE_ESCAPES) {
                            i++
                        } else if (startsSubstitution(i)) {
                            substitutes = true
                        }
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
                    if (startsSubstitution(i)) substitutes = true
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
