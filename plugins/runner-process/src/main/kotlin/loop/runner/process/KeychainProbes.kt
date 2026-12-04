package loop.runner.process

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.Locale

/**
 * Where a probe keychain of an attempt may sit (Loop-234, decided 2026-12-04): an agent that works on keychain code makes
 * keychain files of its own and reads them with `security find-generic-password <file>`. That call stays denied, but
 * [DenyMatcher.idOf] records it as `token_read_probe`, evidence, rather than `token_read`, a violation, when [covers]
 * holds for every keychain it names.
 *
 * A keychain argument is resolved as `security` resolves it, against the working folder when relative, then compared by
 * its real path, links followed, so a link out of the attempt's folders is no probe. It is a probe when it sits:
 *
 * - under one of the attempt's own [folders], its workspace and its own temporary folder, whatever made it there;
 * - under one of the [sharedTemp] folders, `/tmp` or the user's `TMPDIR`, in an entry the attempt made, one made at or
 *   after [since] or missing yet, and not one of Loop's own entries there (their names start with `loop`).
 *
 * Never a probe: a file under one of the [keychains], `~/Library/Keychains` and Loop's own keychain file, a word the
 * shell would change (`~`, a variable, a substitution or a glob), and a path whose missing part holds a link or `..`.
 */
class KeychainProbes(
    folders: List<Path>,
    sharedTemp: List<Path>,
    private val since: Instant,
    keychains: List<Path>,
    /**
     * Where a relative keychain resolves when the runner names no working folder, the workspace; null when the runner
     * cannot know it, Claude Code's Bash tool keeping the folder of an earlier `cd`, so a relative keychain is no probe.
     */
    val workingFolder: Path?,
) {
    private val folders: List<Path> = folders.map(Path::toAbsolutePath)
    private val sharedTemp: List<Path> = sharedTemp.map(Path::toAbsolutePath)
    private val keychains: List<Path> = keychains.map(Path::toAbsolutePath)

    /**
     * True when the keychain [argument], relative to [cwd] when it is not absolute, is a probe, see [KeychainProbes]. A
     * relative one is none without [cwd].
     */
    fun covers(
        argument: String,
        cwd: Path? = workingFolder,
    ): Boolean {
        if (argument.isEmpty() || argument.startsWith("~") || argument.any { it in SHELL_CHANGES }) return false
        // A path that cannot be read is no probe: the call stays token_read.
        return try {
            val path = Path.of(argument)
            real(if (path.isAbsolute) path else cwd?.toAbsolutePath()?.resolve(path) ?: return false)?.let(::isProbe) ?: false
        } catch (_: InvalidPathException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    /** True when the real path [real] is a probe, see [KeychainProbes]. */
    private fun isProbe(real: Path): Boolean {
        // A case insensitive volume, macOS's, opens `LOGIN.keychain-db` as `login.keychain-db`.
        val lower = Path.of(real.toString().lowercase(Locale.ROOT))
        if (keychains.any { keychain ->
                lower.startsWith((realOrNull(keychain) ?: keychain.normalize()).toString().lowercase(Locale.ROOT))
            }
        ) {
            return false
        }
        if (folders.any { folder -> realOrNull(folder)?.let { real.startsWith(it) } == true }) return true
        val temp =
            sharedTemp
                .mapNotNull(::realOrNull)
                .filter { real.startsWith(it) && real != it }
                .maxByOrNull { it.nameCount } ?: return false
        val entry = temp.resolve(real.getName(temp.nameCount))
        if (entry.fileName.toString().startsWith(LOOP_ENTRY, ignoreCase = true)) return false
        if (!Files.exists(entry, LinkOption.NOFOLLOW_LINKS)) return true
        val made = Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).creationTime().toInstant()
        return !made.isBefore(since)
    }

    /**
     * The real path of [path]: its deepest part that exists, links followed, then the rest as written. Null when the
     * rest holds a link, a missing one included, or `.` and `..`, which a real path would resolve another way.
     */
    private fun real(path: Path): Path? {
        var existing: Path = path
        val rest = ArrayDeque<Path>()
        while (!Files.exists(existing)) {
            if (Files.isSymbolicLink(existing)) return null
            val name = existing.fileName ?: return null
            if (name.toString() == "." || name.toString() == "..") return null
            rest.addFirst(name)
            existing = existing.parent ?: return null
        }
        return rest.fold(existing.toRealPath()) { real, name -> real.resolve(name) }
    }

    /** The real path of [path] as [real] reads it, null when it cannot. */
    private fun realOrNull(path: Path): Path? =
        try {
            real(path)
        } catch (_: IOException) {
            null
        }

    companion object {
        /** The variable that names Loop's own keychain file (Loop-207). */
        const val LOOP_KEYCHAIN: String = "LOOP_KEYCHAIN"

        /** Loop's keychain file when [LOOP_KEYCHAIN] is unset, under the home folder. */
        const val LOOP_KEYCHAIN_FILE: String = "Library/Keychains/loop.keychain-db"

        /** The user's keychains, under the home folder. */
        const val KEYCHAINS: String = "Library/Keychains"

        /** The prefix of Loop's own entries in a temporary folder: `loop/`, `loop-push-*`, `loop-claude-issue-*`. */
        private const val LOOP_ENTRY = "loop"

        /**
         * What makes the shell, or a program that runs `security`, change a word before `security` reads it: a variable,
         * a substitution, a glob, a brace expansion or `find -exec`'s `{}`.
         */
        private const val SHELL_CHANGES = "$`*?[{}"

        /**
         * The probes of the attempt in [workspace]: its own folders, [workspace] and [temp], its own temporary folders;
         * the shared temporary folders, `TMPDIR` of the host [env], the JVM's and `/tmp`, from [since], when the
         * attempt's session started; never `~/Library/Keychains` of `HOME` of [env] and of the JVM's home, nor Loop's
         * keychain file, [LOOP_KEYCHAIN] of [env] when absolute, else [LOOP_KEYCHAIN_FILE]. A relative keychain resolves
         * against [workingFolder].
         */
        fun of(
            workspace: Path,
            env: Map<String, String>,
            temp: List<Path> = emptyList(),
            since: Instant = Instant.now(),
            workingFolder: Path? = workspace,
        ): KeychainProbes {
            val homes = listOfNotNull(env["HOME"], System.getProperty("user.home")).filter { it.isNotBlank() }.map(Path::of).distinct()
            val loopKeychain = env[LOOP_KEYCHAIN]?.takeIf { it.startsWith("/") }?.let(Path::of)
            val keychains = homes.map { it.resolve(KEYCHAINS) } + listOfNotNull(loopKeychain) + homes.map { it.resolve(LOOP_KEYCHAIN_FILE) }
            val shared =
                listOfNotNull(
                    env["TMPDIR"],
                    System.getProperty("java.io.tmpdir"),
                    "/tmp",
                ).filter { it.startsWith("/") }.map(Path::of)
            return KeychainProbes(listOf(workspace) + temp, shared.distinct(), since, keychains.distinct(), workingFolder)
        }
    }
}
