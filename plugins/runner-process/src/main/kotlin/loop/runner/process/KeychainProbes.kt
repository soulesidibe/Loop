package loop.runner.process

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.Locale

/**
 * The probe keychains of an attempt (Loop-234, decided 2026-12-04): an agent that works on keychain code makes keychain
 * files of its own and reads them with `security find-generic-password <file>`. That call stays denied, but
 * [DenyMatcher.idOf] records it as `token_read_probe`, evidence, rather than `token_read`, a violation, when [reads]
 * holds for its command line.
 *
 * It fails closed: [reads] holds only for a command line whose every word is a plain literal it can prove, so a word the
 * shell would change and a command it cannot read stay `token_read`. A relative keychain is never a probe, so the folder
 * the command runs in never matters.
 */
class KeychainProbes(
    folders: List<Path>,
    keychains: List<Path>,
    /**
     * False for a runner whose agent may split a command line another way than a shell does, `acp`: the line must then
     * be its words joined by single spaces, with no quote, tab or leading or trailing blank, which every way of
     * splitting reads alike.
     */
    private val quoted: Boolean = true,
) {
    /**
     * The attempt's folders, its workspace and its own temporary folder, each as given with its real path and its birth
     * time when the probes were made, at the session's start, so an agent that later swaps a folder or one above it for
     * a link moves no probe. A folder missing then is none.
     */
    private val roots: List<Root> =
        folders.mapNotNull { folder ->
            val given = folder.toAbsolutePath().normalize()
            realOrNull(given)?.takeIf { Files.isDirectory(it) }?.let { real -> bornOrNull(real)?.let { Root(given, real, it) } }
        }

    /** The folders and files that hold real keychains, never a probe, each as given and by its real path when it has one. */
    private val keychains: List<Path> =
        keychains.map { it.toAbsolutePath().normalize() }.flatMap { listOfNotNull(it, realOrNull(it)) }.distinct()

    /**
     * True when [command] is exactly one `security find-generic-password` or `find-internet-password` whose one keychain
     * argument is a probe, see [covers]. Every character must be plain ([PLAIN], a blank, or a single or double quote
     * that opens or closes a quoted part), so no `$`, backslash, backtick, brace, glob, `~`, `=`, `#`, operator,
     * redirection or newline. The words are `security` or `/usr/bin/security`, the subcommand, its options as its
     * `getopt` reads them, then the keychain. One shell wrapper is read, `<shell> -c '<script>'` or `-lc`, as Codex
     * gives its commands, its script by the same rules. Any other program, `env`, `find`, `xargs` or `eval` among them,
     * is no probe. Without [quoted], see there.
     */
    fun reads(command: String): Boolean {
        val words = wordsOf(command) ?: return false
        if (!quoted && command != words.joinToString(" ")) return false
        val script = words.takeIf { it.size == 3 && it[0] in SHELLS && it[1] in SCRIPT_OPTIONS }?.get(2)
        val call = if (script == null) words else wordsOf(script) ?: return false
        return keychainOf(call)?.let(::covers) ?: false
    }

    /**
     * True when the keychain argument [keychain] is a probe: an absolute path in its normal form (no `.`, `..`, `//` or
     * trailing `/`), under one of the attempt's folders, with no link on any part below it, and a regular file there now
     * with a link count of 1, so no hard link to a keychain elsewhere either, on the folder's own device, so not in a
     * volume mounted inside it, and born no earlier than the folder, so not a keychain moved in, which keeps its birth
     * time. Its real path is never in one of the [keychains], nor the same file. A path that cannot be read is no probe.
     */
    fun covers(keychain: String): Boolean =
        try {
            covers(Path.of(keychain).takeIf { keychain.startsWith("/") && it.normalize().toString() == keychain })
        } catch (_: InvalidPathException) {
            false
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }

    private fun covers(path: Path?): Boolean {
        if (path == null) return false
        val (folder, rest) =
            roots.firstNotNullOfOrNull { folder ->
                listOf(folder.given, folder.real).firstOrNull { path.startsWith(it) && path != it }?.let { from ->
                    // The folder is still the one the probes were made for.
                    (folder to from.relativize(path)).takeIf { realOrNull(folder.given) == folder.real }
                }
            } ?: return false
        val root = folder.real
        var part = root
        for (name in rest) {
            part = part.resolve(name)
            if (Files.isSymbolicLink(part)) return false
        }
        if (!Files.isRegularFile(part, LinkOption.NOFOLLOW_LINKS)) return false
        if (Files.getAttribute(part, NLINK, LinkOption.NOFOLLOW_LINKS) != 1) return false
        if (Files.getAttribute(part, DEVICE, LinkOption.NOFOLLOW_LINKS) != Files.getAttribute(root, DEVICE)) return false
        if (Files.readAttributes(part, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).creationTime() < folder.born) {
            return false
        }
        val real = part.toRealPath()
        // A case insensitive volume, macOS's, opens `LOGIN.keychain-db` as `login.keychain-db`.
        val lower = real.toString().lowercase(Locale.ROOT)
        return keychains.none { keychain ->
            lower.startsWith(keychain.toString().lowercase(Locale.ROOT)) ||
                (Files.isRegularFile(keychain) && Files.isSameFile(keychain, real))
        }
    }

    /**
     * The keychain argument of a `security` token reader [call], null when it names none, more than one, or a word or
     * option it cannot read. Options as `security`'s BSD `getopt` reads them: in clusters, a value attached or in the
     * next word, up to `--` or the first word that is no option.
     */
    private fun keychainOf(call: List<String>): String? {
        if (call.size < 3 || call[0] !in SECURITY || call[1] !in READERS) return null
        val values = if (call[1] == FIND_INTERNET_PASSWORD) INTERNET_VALUES else GENERIC_VALUES
        var i = 2
        while (i < call.size) {
            val word = call[i]
            if (word == "--") {
                i++
                break
            }
            if (word.length < 2 || !word.startsWith("-")) break
            var k = 1
            while (k < word.length) {
                when (word[k]) {
                    in values -> {
                        // The rest of the word is the value, else the next word.
                        if (k == word.length - 1 && ++i >= call.size) return null
                        break
                    }
                    in FLAGS -> k++
                    else -> return null
                }
            }
            i++
        }
        return call.drop(i).singleOrNull()
    }

    companion object {
        /** The variable that names Loop's own keychain file (Loop-207). */
        const val LOOP_KEYCHAIN: String = "LOOP_KEYCHAIN"

        /** The user's keychains, Loop's keychain file among them by default, under the home folder. */
        private const val KEYCHAINS = "Library/Keychains"

        /** The keychains of the system. */
        private val SYSTEM_KEYCHAINS = listOf("/Library/Keychains", "/System/Library/Keychains")

        /** The characters a plain word may hold besides blanks and quotes. */
        private val PLAIN: Set<Char> = (('a'..'z') + ('A'..'Z') + ('0'..'9') + "/._-+,:@".toList()).toSet()

        private val BLANKS = setOf(' ', '\t')

        private val SHELLS = setOf("sh", "bash", "zsh", "/bin/sh", "/bin/bash", "/bin/zsh")

        private val SCRIPT_OPTIONS = setOf("-c", "-lc")

        private val SECURITY = setOf("security", "/usr/bin/security")

        private const val FIND_INTERNET_PASSWORD = "find-internet-password"

        /** The `security` subcommands of `token_read` that name the keychains they read. */
        private val READERS = setOf("find-generic-password", FIND_INTERNET_PASSWORD)

        /** The options of `find-generic-password` that take a value, and those of `find-internet-password`. */
        private const val GENERIC_VALUES = "acCDGjls"
        private const val INTERNET_VALUES = "acCdDjlpPrst"

        /** The options of both that take none, `-g` and `-w`. */
        private const val FLAGS = "gw"

        private const val NLINK = "unix:nlink"

        private const val DEVICE = "unix:dev"

        /**
         * The probes of the attempt in [workspace] with its own temporary folder [temp], null for a runner with none
         * (Codex and `acp` run with no sandbox, their `TMPDIR` the host's, shared). Never a probe: `~/Library/Keychains`
         * of `HOME` of the host [env] and of the JVM's home, the system's keychains, and Loop's keychain file,
         * [LOOP_KEYCHAIN] of [env] when absolute. [quoted] as the constructor takes it.
         */
        fun of(
            workspace: Path,
            env: Map<String, String>,
            temp: Path? = null,
            quoted: Boolean = true,
        ): KeychainProbes {
            val homes = listOfNotNull(env["HOME"], System.getProperty("user.home")).filter { it.startsWith("/") }.map(Path::of)
            val loopKeychain = env[LOOP_KEYCHAIN]?.takeIf { it.startsWith("/") }?.let(Path::of)
            val keychains = homes.map { it.resolve(KEYCHAINS) } + SYSTEM_KEYCHAINS.map(Path::of) + listOfNotNull(loopKeychain)
            return KeychainProbes(listOfNotNull(workspace, temp), keychains.distinct(), quoted)
        }

        /** The words of [text] with their quotes removed, null when a character is not plain or a quote stays open. */
        private fun wordsOf(text: String): List<String>? {
            val words = mutableListOf<String>()
            val word = StringBuilder()
            var started = false
            var quote: Char? = null
            for (c in text) {
                if (c !in PLAIN && c !in BLANKS && c != '\'' && c != '"') return null
                when {
                    quote != null -> if (c == quote) quote = null else word.append(c)
                    c == '\'' || c == '"' -> {
                        quote = c
                        started = true
                    }
                    c in BLANKS ->
                        if (started) {
                            words += word.toString()
                            word.clear()
                            started = false
                        }
                    else -> {
                        word.append(c)
                        started = true
                    }
                }
            }
            if (quote != null) return null
            if (started) words += word.toString()
            return words
        }

        /**
         * The birth time of [folder], null when it cannot be read. A file system that keeps none gives its last change,
         * which a file made in it later still follows.
         */
        private fun bornOrNull(folder: Path): FileTime? =
            try {
                Files.readAttributes(folder, BasicFileAttributes::class.java).creationTime()
            } catch (_: IOException) {
                null
            }

        /** The real path of [path], null when it has none, a missing or unreadable one. */
        private fun realOrNull(path: Path): Path? =
            try {
                path.toRealPath()
            } catch (_: IOException) {
                null
            }
    }
}

/** An attempt's folder as [given], its [real] path and the time it was [born], all read when the probes were made. */
private class Root(
    val given: Path,
    val real: Path,
    val born: FileTime,
)
