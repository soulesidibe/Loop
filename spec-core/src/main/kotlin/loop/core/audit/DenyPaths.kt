package loop.core.audit

import loop.core.sandbox.DenyList
import loop.core.sandbox.Profiles
import loop.core.verify.Holdouts
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale

/**
 * The deny list paths and executables of the audit (m5-27): a `sandbox_denied` event whose target is one of them is a
 * violation, any other only evidence. The paths are those every sandbox profile keeps unreadable ([Profiles], m5-18): the
 * holdout folder, the secret folders and files of the home folder, Loop's keychain file and `sandbox.deny_read`, each
 * matched with what it holds. The executables are those of the deny list: the absolute paths of its entries, and by name
 * `gh` and every `git-credential-*` helper, wherever installed. A path on a case blind volume (the macOS default) is
 * matched whatever the case a denial names it with, as the volume opens it.
 */
class DenyPaths private constructor(
    private val folders: List<Entry>,
    private val files: List<Entry>,
    private val executables: List<Entry>,
) {
    /** A deny list path, and whether its volume compares names case blind. */
    private class Entry(
        val path: Path,
        val caseBlind: Boolean,
    ) {
        private val folded: Path = fold(path)

        fun holds(form: Path): Boolean = if (caseBlind) fold(form).startsWith(folded) else form.startsWith(path)

        fun isAt(form: Path): Boolean = if (caseBlind) fold(form) == folded else form == path
    }

    /**
     * The resolved paths of the deny list folders, files and executables, each in every form [of] resolved it to. Read
     * from what is held, with no file system call, so a test can check where they sit without a stat (Loop-324).
     */
    internal val entryPaths: List<Path>
        get() = (folders + files + executables).map { it.path }

    /** True when [target], a path as a sandbox denial names it, is a deny list path or executable. */
    fun matches(target: String): Boolean {
        val path =
            try {
                Path.of(target.trim()).normalize()
            } catch (e: InvalidPathException) {
                return false
            }
        if (!path.isAbsolute) return false
        val forms = forms(path)
        if (forms.any { form -> folders.any { it.holds(form) } }) return true
        if (forms.any { form -> (files + executables).any { it.isAt(form) } }) return true
        val name = path.fileName?.toString() ?: return false
        return name == GH || name.startsWith(GIT_CREDENTIAL)
    }

    companion object {
        private const val GH = "gh"
        private const val GIT_CREDENTIAL = "git-credential-"
        private const val PRIVATE = "/private"

        /**
         * The deny paths of an attempt: the holdout folder of [loopHome], the secrets of [home], Loop's [keychainFile],
         * the [denyRead] folders of the `sandbox:` block and the executables of [deny]. [caseBlind] tells whether the
         * volume of a path compares names case blind, by default as the file system answers ([caseBlind]).
         */
        fun of(
            loopHome: Path,
            home: Path,
            keychainFile: Path,
            deny: DenyList,
            denyRead: List<Path> = emptyList(),
            caseBlind: (Path) -> Boolean = ::caseBlind,
        ): DenyPaths {
            val folders = listOf(Holdouts.dir(loopHome)) + Profiles.SECRET_FOLDERS.map { home.resolve(it) } + denyRead
            // A Path is an Iterable of its names: the keychain file goes in as one element, never as its names.
            val files = Profiles.SECRET_FILES.map { home.resolve(it) } + listOf(keychainFile)
            val executables = deny.entries.flatMap { it.executables }.map { Path.of(it) }
            val entries = { paths: List<Path> -> paths.flatMap(::forms).map { Entry(it, caseBlind(it)) } }
            return DenyPaths(entries(folders), entries(files), entries(executables))
        }

        /**
         * True when the volume of [path] compares names case blind: its nearest folder or file that exists opens under
         * its name with every letter's case swapped as the same file. False when nothing of it exists or it has no letter.
         */
        fun caseBlind(path: Path): Boolean =
            try {
                var existing: Path? = path.toAbsolutePath().normalize()
                while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
                val text = existing?.toString().orEmpty()
                val swapped = text.map { if (it.isUpperCase()) it.lowercaseChar() else it.uppercaseChar() }.joinToString("")
                existing != null &&
                    swapped != text &&
                    Files.exists(Path.of(swapped), LinkOption.NOFOLLOW_LINKS) &&
                    Files.isSameFile(existing, Path.of(swapped))
            } catch (e: IOException) {
                false
            } catch (e: InvalidPathException) {
                false
            } catch (e: SecurityException) {
                false
            }

        /** [path] with its letters in one case, as a case blind volume compares it. */
        private fun fold(path: Path): Path = Path.of(path.toString().lowercase(Locale.ROOT))

        /** [path] as written, its real path, and both without the `/private` macOS puts before `/var` and `/tmp`. */
        private fun forms(path: Path): List<Path> {
            val written = path.toAbsolutePath().normalize()
            return listOf(written, Profiles.real(written))
                .flatMap { form ->
                    val text = form.toString()
                    listOf(form) + if (text.startsWith("$PRIVATE/")) listOf(Path.of(text.removePrefix(PRIVATE))) else emptyList()
                }.distinct()
        }
    }
}
