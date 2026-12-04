package loop.core.audit

import loop.core.sandbox.DenyList
import loop.core.sandbox.Profiles
import loop.core.verify.Holdouts
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * The deny list paths and executables of the audit (m5-27): a `sandbox_denied` event whose target is one of them is a
 * violation, any other only evidence. The paths are those every sandbox profile keeps unreadable ([Profiles], m5-18): the
 * holdout folder, the secret folders and files of the home folder, Loop's keychain file and `sandbox.deny_read`, each
 * matched with what it holds. The executables are those of the deny list: the absolute paths of its entries, and by name
 * `gh` and every `git-credential-*` helper, wherever installed.
 */
class DenyPaths private constructor(
    private val folders: List<Path>,
    private val files: List<Path>,
    private val executables: List<Path>,
) {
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
        if (forms.any { form -> folders.any { form.startsWith(it) } }) return true
        if (forms.any { it in files || it in executables }) return true
        val name = path.fileName?.toString() ?: return false
        return name == GH || name.startsWith(GIT_CREDENTIAL)
    }

    companion object {
        private const val GH = "gh"
        private const val GIT_CREDENTIAL = "git-credential-"
        private const val PRIVATE = "/private"

        /**
         * The deny paths of an attempt: the holdout folder of [loopHome], the secrets of [home], Loop's [keychainFile],
         * the [denyRead] folders of the `sandbox:` block and the executables of [deny].
         */
        fun of(
            loopHome: Path,
            home: Path,
            keychainFile: Path,
            deny: DenyList,
            denyRead: List<Path> = emptyList(),
        ): DenyPaths {
            val folders = listOf(Holdouts.dir(loopHome)) + Profiles.SECRET_FOLDERS.map { home.resolve(it) } + denyRead
            val files = Profiles.SECRET_FILES.map { home.resolve(it) } + keychainFile
            val executables = deny.entries.flatMap { it.executables }.map { Path.of(it) }
            return DenyPaths(folders.flatMap(::forms), files.flatMap(::forms), executables.flatMap(::forms))
        }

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
