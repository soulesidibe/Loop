package loop.runner.claudecode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.DenyEntry
import loop.api.SandboxPath
import loop.api.SandboxProfile
import loop.runner.process.DeniedCommands
import loop.runner.process.DenyMatcher
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * The Claude Code settings file the runner passes with `--settings` for each Attempt.
 *
 * Since m5-08 its `permissions.deny` prefix rules come from the deny list the core hands the runner, built in entries
 * and those `deny:` adds: one `Bash(<prefix>:*)` rule per command and per executable of every entry, so they block
 * `git push`, `gh`, the history rewrites, `git stash`, `--no-verify` and the token readers. A runner built without the
 * list uses the shared [DeniedCommands]. The rules hold under `--permission-mode bypassPermissions`. This is a
 * guardrail, not a sandbox: a prefix rule can be dodged, for example with `sh -c "gh ..."` or `git -C . push`, and an
 * option word only counts where the prefix puts it, so `git commit -m x --no-verify` is not denied.
 *
 * It also denies the operator commands of the list, `loop approve` and `loop resume` (m2-24), by the bare name on
 * `PATH` and by the attempt's launcher path: an approval and a resume are the operator's, and the evidence summary an
 * agent reads on its issue names the approval.
 *
 * It also denies `Read` and `Edit` under each hidden folder, the holdout folder (m2-14), so
 * Claude Code's file tools cannot open or change a holdout check. A shell command such as
 * `cat` is not a file tool, so this is a guardrail too.
 */
internal object ClaudeSettingsFile {
    /** The Bash command prefixes the agent may not run: every command and executable of [denyList], each once. */
    fun deniedCommands(denyList: List<DenyEntry> = DeniedCommands.ENTRIES): List<String> = DenyMatcher(denyList).commands

    /**
     * True when the Bash [command] holds a command the deny rules generated from [denyList] block, anywhere in its
     * text: a [deniedCommands] prefix, or an operator command of the list run through a launcher path, which ends in
     * `/loop`, whatever the attempt's launcher was. Claude Code matches its rules on the text of the whole command, so
     * it also denies a command that only quotes one, in a heredoc body, a quoted string, after `&&` or `;`, or in a
     * `python3 -` script (bl-33). The command is split into words at blanks, quotes, backslashes and the shell's
     * operators, and a denied command, split the same way, matches as a run of whole words at any place, so `git\ push`
     * and an added `npm publish --tag=x` match too (Loop-163). Matching more than Claude Code does only keeps a turn
     * going after a denial the agent already saw; matching less would fail the turn as `turn_input_required`.
     */
    fun isDenied(
        command: String,
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
    ): Boolean {
        val prefixes = deniedCommands(denyList).map { wordsOf(it) }.filter { it.isNotEmpty() }
        val words = wordsOf(command)
        return words.indices.any { start -> startsDenied(words.subList(start, words.size), prefixes) }
    }

    private fun wordsOf(text: String): List<String> = text.split(WORD_BREAK).filter { it.isNotEmpty() }

    /** True when [words] start with one of [prefixes], an operator one also through a launcher path. */
    private fun startsDenied(
        words: List<String>,
        prefixes: List<List<String>>,
    ): Boolean =
        prefixes.any { prefix ->
            words.size >= prefix.size &&
                (words[0] == prefix[0] || (prefix[0] == DeniedCommands.LOOP && words[0].endsWith("/${DeniedCommands.LOOP}"))) &&
                words.subList(1, prefix.size) == prefix.drop(1)
        }

    /** What splits a command into words: blanks, quotes, backslashes, the shell's operators and list punctuation. */
    private val WORD_BREAK = Regex("""[\s'"`\\;|&<>(){}\[\],=]+""")

    /**
     * The settings as JSON text: a Bash rule per command of [denyList], `Read` and `Edit` denied under each of
     * [hiddenDirs], absolute paths, and the operator commands of the list, those of the `loop` program, denied for the
     * attempt's [launcher] path too, when it has one. An absolute path rule starts with `//` in Claude Code, a single
     * `/` is relative to the settings file.
     */
    fun json(
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
        hiddenDirs: List<Path> = emptyList(),
        launcher: String? = null,
    ): String {
        val commands = deniedCommands(denyList)
        val launcherCommands =
            launcher
                ?.takeIf { it.isNotBlank() && it != DeniedCommands.LOOP }
                ?.let { path ->
                    commands.filter { it.startsWith("${DeniedCommands.LOOP} ") }.map {
                        path +
                            it.removePrefix(DeniedCommands.LOOP)
                    }
                }.orEmpty()
        val bash = (commands + launcherCommands).distinct().map { "Bash($it:*)" }
        val files = hiddenDirs.flatMap { dir -> listOf("Read(/$dir/**)", "Edit(/$dir/**)") }
        val deny = JsonArray((bash + files).map { JsonPrimitive(it) })
        return JsonObject(mapOf("permissions" to JsonObject(mapOf("deny" to deny)))).toString()
    }

    /**
     * The paths to deny in `--settings` for [holdoutDir]: empty when [holdoutDir] is null or when [profile]'s
     * `secrets` already deny [holdoutDir] and everything under it by real path, else [pathsOf] [holdoutDir].
     */
    fun settingsHiddenDirs(
        holdoutDir: Path?,
        profile: SandboxProfile?,
    ): List<Path> {
        val dir = holdoutDir ?: return emptyList()
        if (profile != null && deniedByProfile(dir, profile)) return emptyList()
        return pathsOf(dir)
    }

    /**
     * True when [profile]'s `secrets` cover [dir] and everything under it by real path, so the sandbox already denies
     * reads and writes under [dir] at the kernel level. Fails closed (returns false) if the real path cannot be
     * resolved.
     */
    internal fun deniedByProfile(
        dir: Path,
        profile: SandboxProfile,
    ): Boolean {
        val real = realPath(dir) ?: return false
        return profile.secrets.any { secret ->
            secret.match == SandboxPath.Match.Subpath && real.startsWith(Path.of(secret.path).normalize())
        }
    }

    /**
     * The debug line, without the `loop: ` prefix, for a rule of [holdoutDir] kept although a sandbox [profile] is given
     * (Loop-330): [hiddenDirs], what [settingsHiddenDirs] returned, is not empty. Null without a profile or when the
     * profile denies the folder. A kept rule makes Claude Code probe the folder at startup, and the sandbox then parks the
     * attempt on audit, so the line names the folder that brought them back.
     */
    fun keptUnderSandbox(
        holdoutDir: Path?,
        profile: SandboxProfile?,
        hiddenDirs: List<Path>,
    ): String? =
        if (holdoutDir == null || profile == null || hiddenDirs.isEmpty()) {
            null
        } else {
            "debug: the sandbox profile does not deny the holdout folder $holdoutDir by its real path, " +
                "so its Read and Edit rules stay in --settings"
        }

    /**
     * Resolves [path] to its real path by walking up to the nearest existing ancestor, or null on an I/O error. Like
     * `Profiles.real` for a path that exists or is missing, but not for a dangling symlink: this walk stops at the link,
     * which exists itself, and returns null since the link cannot be resolved, so the rule is kept, where `Profiles.real`
     * treats the link as missing and walks up past it.
     */
    private fun realPath(path: Path): Path? {
        var existing: Path? = path.toAbsolutePath().normalize()
        val missing = ArrayDeque<Path>()
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            missing.addFirst(existing.fileName)
            existing = existing.parent
        }
        val base =
            try {
                existing?.toRealPath() ?: return null
            } catch (_: IOException) {
                return null
            }
        return missing.fold(base) { acc, part -> acc.resolve(part) }
    }

    /**
     * The paths to deny for the folder [dir]: its absolute normalized path, and its real path too when a
     * symlink makes them differ, since a rule matches the path a tool is given.
     */
    fun pathsOf(dir: Path): List<Path> {
        val absolute = dir.toAbsolutePath().normalize()
        val real =
            try {
                absolute.toRealPath()
            } catch (e: IOException) {
                absolute
            }
        return listOf(absolute, real).distinct()
    }
}
