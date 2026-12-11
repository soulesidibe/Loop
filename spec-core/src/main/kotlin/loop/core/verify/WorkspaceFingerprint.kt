package loop.core.verify

import loop.core.workspace.LinkedWorkspace
import loop.core.workspace.WorkspaceHold
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlin.io.path.name
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.relativeTo

/** Computes the fingerprint of a workspace (m2-05); the seam the orchestrator calls before a verification's checks. */
fun interface Fingerprinter {
    /** The fingerprint of [workspace] now, or the failure that kept it from being computed. */
    fun of(workspace: Path): Result<String>

    /**
     * The fingerprint of [workspace] as a folder, `tree:<hash>`, whether or not it is a git work tree (m4-20): the one a
     * `workspace: plain` kind gets. [of] by default, for a fingerprinter that cannot tell.
     */
    fun tree(workspace: Path): Result<String> = of(workspace)

    /**
     * The files of [workspace] that a commit does not hold (m2-25), named in the finding of a work tree refuted for
     * them. None by default, for a fingerprinter that cannot tell.
     */
    fun uncommitted(workspace: Path): Result<UncommittedFiles> = Result.success(UncommittedFiles(emptyList(), emptyList()))

    /**
     * This fingerprinter with its git run under [roots], the clone workspaces of the workflow in effect (bl-253): the
     * layout check and the pins of [WorkspaceGit]. Itself by default, for a fingerprinter that runs no git of its own.
     */
    fun withClones(roots: CloneRoots): Fingerprinter = this

    /**
     * This fingerprinter with its [restore] run on the workspace held aside while [hold] says so (m5-23), the workflow
     * in effect under a sandbox: see [loop.core.workspace.WorkspaceHold]. Itself by default, for a fingerprinter that
     * restores nothing.
     */
    fun withHold(hold: () -> Boolean): Fingerprinter = this

    /**
     * This fingerprinter with its git started through [sandboxes] (Loop-302): in a workspace under the sandbox in effect,
     * in the git profile. Itself by default, for a fingerprinter that runs no git of its own.
     */
    fun withSandbox(sandboxes: GitSandboxes): Fingerprinter = this

    /**
     * Puts the work tree of [workspace] back to its commit (m2-25): the tracked files a check rewrote, and the untracked
     * files a check created, so a later verification does not refute the agent for them. Ignored files and the result
     * file stay. Nothing by default, for a fingerprinter that cannot tell.
     */
    fun restore(workspace: Path): Result<Unit> = Result.success(Unit)
}

/**
 * The files of a git work tree that its commit does not hold (m2-25), each list sorted by path: the [changed] tracked
 * files, staged or not, and the [untracked] files git does not ignore. The result file is in neither.
 */
data class UncommittedFiles(
    val changed: List<String>,
    val untracked: List<String>,
)

/**
 * The workspace fingerprint (m2-05, PLAN 6.4): the state a verification ran on, so two verifications
 * of the same state give the same value and one changed file changes it.
 *
 * - When the workspace is the top of a git work tree: `git:<HEAD>:<diff>:<untracked>`. `<HEAD>` is the
 *   commit, or `none` before the first one. `<diff>` hashes `git diff HEAD --binary`, staged and
 *   unstaged changes alike, so staging a file changes nothing. `<untracked>` hashes the path and the
 *   content of every untracked file git does not ignore, in path order. Ignored files, such as build
 *   output, are not workspace state.
 * - Otherwise, a folder that is not a repository or only a folder inside one: `tree:<hash>` of the path
 *   and content of every file under it, in path order. [tree] gives this one for any folder, for a
 *   `workspace: plain` kind (m4-20). The `.git` entry at the top, git's own state, is never part of it.
 *
 * The result file `.loop/result.json` at the top of the workspace is left out of both (m2-15): it is what the
 * agent tells Loop, not the work. Every other file under `.loop/` counts. Each hash is sha256, cut to its first
 * 16 hex characters.
 * A symlink counts by its target, never followed.
 */
open class WorkspaceFingerprinter(
    private val workspaceGit: WorkspaceGit = WorkspaceGit(),
    private val hold: () -> Boolean = { false },
) : Fingerprinter {
    override fun withClones(roots: CloneRoots): Fingerprinter = WorkspaceFingerprinter(workspaceGit.withClones(roots), hold)

    override fun withHold(hold: () -> Boolean): Fingerprinter = WorkspaceFingerprinter(workspaceGit, hold)

    override fun withSandbox(sandboxes: GitSandboxes): Fingerprinter = WorkspaceFingerprinter(workspaceGit.withSandbox(sandboxes), hold)

    override fun of(workspace: Path): Result<String> =
        try {
            val root = realWorkspace(workspace)
            Result.success(if (isGitTop(root)) git(root) else "tree:${treeHash(root)}")
        } catch (e: Exception) {
            // Files.walk throws UncheckedIOException, a process start IOException: both mean no fingerprint.
            Result.failure(e)
        }

    /** `tree:<hash>` of [workspace] even when it is the top of a git work tree (m4-20), for a `workspace: plain` kind. */
    override fun tree(workspace: Path): Result<String> =
        try {
            Result.success("tree:${treeHash(realWorkspace(workspace))}")
        } catch (e: Exception) {
            Result.failure(e)
        }

    /**
     * The changed and untracked files of the git work tree at [workspace] (m2-25), as the `<diff>` and `<untracked>`
     * parts of its fingerprint see them; a failure when it is not the top of a git work tree or git fails.
     */
    override fun uncommitted(workspace: Path): Result<UncommittedFiles> =
        try {
            val root = realWorkspace(workspace)
            if (!isGitTop(root)) throw IOException("$root is not the top of a git work tree")
            val hasHead = gitText(root, "rev-parse", "--verify", "-q", "HEAD").first == 0
            val changed =
                if (hasHead) {
                    names(root, "diff", "HEAD", "--name-only", "-z", *DIFF_OPTIONS, *PATHS)
                } else {
                    names(root, "diff", "--cached", "--name-only", "-z", *DIFF_OPTIONS, *PATHS) +
                        names(root, "diff", "--name-only", "-z", *DIFF_OPTIONS, *PATHS)
                }
            val untracked = names(root, "ls-files", "--others", "--exclude-standard", "-z", *PATHS)
            Result.success(UncommittedFiles(changed.distinct().sorted(), untracked.distinct().sorted()))
        } catch (e: Exception) {
            Result.failure(e)
        }

    /**
     * Puts the git work tree at [workspace] back to its `HEAD` (m2-25): staged and unstaged changes to tracked files
     * are undone, then the untracked files git does not ignore are deleted, the result file aside, and so are the
     * folders their deletion left empty. A nested repository stays. A failure when it is not the top of a git work
     * tree with a commit, or git fails.
     *
     * Under a sandbox ([withHold]) the restore runs on the workspace held aside ([WorkspaceHold]): renamed under a name
     * the agent's, the reviewer's, the check and the holdout profiles deny, so a process a check left, one that escaped
     * its process group, can swap no folder of it for a link while Loop acts. Loop's git there runs in the git profile
     * (Loop-302), which writes the held folder, and a process a filter of git's leaves running there can still swap a
     * folder; so the deletes run in that git too ([cleanIn], Loop-303), never host side by path, and nothing outside the
     * workspace can be deleted through a link. Under the sandbox kind `none` the restore runs in place and Loop deletes
     * host side, where such a process can write anywhere anyway: a file under a folder that is a link is skipped, never
     * deleted through it. Either way, the folder must still be the one the restore began on, by its file key, before
     * each delete and at the end, else the restore fails with nothing more deleted.
     */
    override fun restore(workspace: Path): Result<Unit> =
        try {
            val root = realWorkspace(workspace)
            if (hold()) WorkspaceHold.hold(root) { restoreIn(it, inGit = true) } else restoreIn(root, inGit = false)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }

    /**
     * The restore of [restore] in the folder [root], the workspace's real path or the held one. [inGit] on the held one:
     * the deletes run in git ([cleanIn]), never host side.
     */
    private fun restoreIn(
        root: Path,
        inGit: Boolean,
    ) {
        val key = fileKey(root)
        if (!isGitTop(root)) throw IOException("$root is not the top of a git work tree")
        if (gitText(root, "rev-parse", "--verify", "-q", "HEAD").first != 0) throw IOException("$root has no commit")
        gitInto(root, digest(), "restore", "--source=HEAD", "--staged", "--worktree", "--quiet", *PATHS)
        val untracked =
            names(root, "ls-files", "--others", "--exclude-standard", "-z", *PATHS)
                .filterNot { it.endsWith("/") }
                .filter { root.resolve(it).normalize().let { file -> file.startsWith(root) && file != root } }
        if (inGit) {
            requireSameFolder(root, key)
            cleanIn(root, untracked)
            requireSameFolder(root, key)
            return
        }
        untracked
            .map { root.resolve(it).normalize() }
            .forEach { file ->
                requireSameFolder(root, key)
                if (inLink(root, file)) return@forEach
                Files.deleteIfExists(file)
                var dir = file.parent
                while (dir != null && dir != root && dir.startsWith(root) && isEmptyFolder(dir)) {
                    requireSameFolder(root, key)
                    Files.delete(dir)
                    dir = dir.parent
                }
            }
        requireSameFolder(root, key)
    }

    /**
     * Deletes the untracked [files] of the workspace held aside at [root], paths relative to it, and the folders their
     * deletion left empty, in git (Loop-303): `git clean` of each file by its literal path, then `git clean -d` of each
     * top folder that now holds nothing but folders the same deletes emptied. Under a sandbox that git runs in the git
     * profile, so when a process left running in the workspace swaps a folder of it for a link, nothing outside the
     * workspace is deleted: the profile writes the workspace only. Git deletes a link itself, never what it points to.
     * Loop reads the folders to tell which are empty, and deletes nothing itself.
     */
    private fun cleanIn(
        root: Path,
        files: List<String>,
    ) {
        if (files.isEmpty()) return
        clean(root, files, folders = false)
        clean(root, emptiedFolders(root, files), folders = true)
    }

    /** Runs `git clean` on [paths] of [root], each a literal path, in batches that keep the command line short. */
    private fun clean(
        root: Path,
        paths: List<String>,
        folders: Boolean,
    ) {
        val options = if (folders) listOf("clean", "-f", "-d", "-q", "--") else listOf("clean", "-f", "-q", "--")
        var batch = mutableListOf<String>()
        var chars = 0

        fun flush() {
            if (batch.isEmpty()) return
            // Through run, so a failure names what the wrapped git printed first, not only its exit code.
            val outcome = workspaceGit.run(root, *(options + batch).toTypedArray(), extra = mapOf("GIT_OPTIONAL_LOCKS" to "0"))
            if (outcome.code != 0) throw IOException("git clean exited with code ${outcome.code}: ${outcome.firstLine()}")
            batch = mutableListOf()
            chars = 0
        }
        for (path in paths) {
            val spec = LITERAL + path
            if (batch.size >= CLEAN_BATCH || chars + spec.length > CLEAN_BATCH_CHARS) flush()
            batch += spec
            chars += spec.length
        }
        flush()
    }

    /**
     * The top folders, relative to [root], among those holding the deleted [files] that now hold nothing but folders that
     * themselves hold nothing, the same ones an in place restore deletes; deepest first, so a folder sees its subfolders'
     * answers. A folder that held something else before, an empty folder of the work tree's own, stays.
     */
    private fun emptiedFolders(
        root: Path,
        files: List<String>,
    ): List<String> {
        val candidates =
            files
                .flatMap { file -> generateSequence(parentOf(file)) { parentOf(it) }.toList() }
                .distinct()
                .sortedByDescending { dir -> dir.count { it == '/' } }
        val emptied = mutableSetOf<String>()
        for (dir in candidates) {
            val folder = root.resolve(dir)
            if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) continue
            val empty = Files.list(folder).use { entries -> entries.allMatch { "$dir/${it.fileName}" in emptied } }
            if (empty) emptied += dir
        }
        return emptied.filter { dir -> parentOf(dir)?.let { it in emptied } != true }.sorted()
    }

    /** The parent of the relative git path [path], null at the top. */
    private fun parentOf(path: String): String? = path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }

    /** The file key of the folder [root] itself, its device and inode, never through a link. */
    private fun fileKey(root: Path): Any? = Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()

    /**
     * Fails when [root] is no longer the folder of file key [key]: a link now, or another folder, the workspace swapped
     * while the restore ran (m5-23).
     */
    private fun requireSameFolder(
        root: Path,
        key: Any?,
    ) {
        val now = runCatching { Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
        if (now == null || !now.isDirectory || now.fileKey() != key) {
            throw IOException("the workspace $root is a link, or another folder, since the restore began; Loop deleted nothing more")
        }
    }

    /** Whether a folder between [root] and [file] is a link or no folder: [file] is then skipped, never deleted through it. */
    private fun inLink(
        root: Path,
        file: Path,
    ): Boolean =
        generateSequence(file.parent) { it.parent }
            .takeWhile { it != root && it.startsWith(root) }
            .any { !Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }

    /**
     * The real path of [workspace], or an [IOException] when it is a link or sits in one (m5-23): a check or an agent
     * that swapped its workspace for a link to the project's checkout never gets that checkout restored, its files
     * deleted or its state read.
     */
    private fun realWorkspace(workspace: Path): Path {
        val root = LinkedWorkspace.resolve(workspace).getOrElse { throw IOException(it.message, it) }
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) throw NoSuchFileException(root.toString())
        return root
    }

    private fun isEmptyFolder(dir: Path): Boolean =
        Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && Files.list(dir).use { !it.findFirst().isPresent }

    /** The NUL separated paths git prints for [args] in [root]. */
    private fun names(
        root: Path,
        vararg args: String,
    ): List<String> {
        val output = digest(keep = true)
        gitInto(root, output, *args)
        return String(output.stored, Charsets.UTF_8).split('\u0000').filter { it.isNotEmpty() }
    }

    private fun isGitTop(root: Path): Boolean {
        val (code, output) = gitText(root, "rev-parse", "--show-toplevel")
        if (code != 0) return false
        return runCatching { Path.of(output.trim()).toRealPath() == root }.getOrDefault(false)
    }

    private fun git(root: Path): String {
        val (headCode, headOutput) = gitText(root, "rev-parse", "--verify", "-q", "HEAD")
        val head = if (headCode == 0) headOutput.trim() else null
        val diff = digest()
        if (head != null) {
            gitInto(root, diff, "diff", "HEAD", *DIFF_OPTIONS, *PATHS)
        } else {
            // No commit yet: the staged files against nothing, then the unstaged changes against the index.
            gitInto(root, diff, "diff", "--cached", *DIFF_OPTIONS, *PATHS)
            gitInto(root, diff, "diff", *DIFF_OPTIONS, *PATHS)
        }
        val names = digest(keep = true)
        gitInto(root, names, "ls-files", "--others", "--exclude-standard", "-z", *PATHS)
        val untracked = digest()
        String(names.stored, Charsets.UTF_8)
            .split('\u0000')
            .filter { it.isNotEmpty() }
            .sorted()
            .forEach { name -> entry(untracked, name, root.resolve(name)) }
        return "git:${head ?: NO_HEAD}:${hex(diff)}:${hex(untracked)}"
    }

    private fun treeHash(root: Path): String {
        val hash = digest()
        val files =
            Files.walk(root).use { stream ->
                stream
                    .filter { it != root && !Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                    .filter { !it.startsWith(root.resolve(ResultFile.PATH)) && !it.startsWith(root.resolve(GIT_DIR)) }
                    .map { it.relativeTo(root).joinToString("/") { part -> part.name } to it }
                    .toList()
            }
        files.sortedBy { it.first }.forEach { (name, path) -> entry(hash, name, path) }
        return hex(hash)
    }

    /** One file in a hash: its kind, its path and its content, each length prefixed so no two lists collide. */
    private fun entry(
        hash: Hash,
        name: String,
        path: Path,
    ) {
        val (kind, content) =
            when {
                Files.isSymbolicLink(path) -> "link" to path.readSymbolicLink().toString().toByteArray()
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> "file" to null
                // A nested repository or another special entry counts by its name.
                else -> "other" to ByteArray(0)
            }
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        hash.update("$kind ${nameBytes.size}\n".toByteArray())
        hash.update(nameBytes)
        if (content != null) {
            hash.update("\n${content.size}\n".toByteArray())
            hash.update(content)
        } else {
            hash.update("\n${Files.size(path)}\n".toByteArray())
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { hash.updateFrom(it) }
        }
    }

    private fun gitText(
        root: Path,
        vararg args: String,
    ): Pair<Int, String> {
        val hash = digest(keep = true)
        val code = runGit(root, args.toList()) { hash.updateFrom(it) }
        return code to String(hash.stored, Charsets.UTF_8)
    }

    private fun gitInto(
        root: Path,
        hash: Hash,
        vararg args: String,
    ) {
        val code = runGit(root, args.toList()) { hash.updateFrom(it) }
        if (code != 0) throw IOException("git ${args.first()} exited with code $code")
    }

    /**
     * Runs git in [root] through [workspaceGit] (m2-25, m2-26): only `PATH`, `HOME` and the locale of the host env, so
     * no `GIT_` variable can point it at another repository and a command the work tree's config names, such as a
     * filter, never sees a token or an Anthropic key; no hook, no fsmonitor, and a timeout.
     */
    private fun runGit(
        root: Path,
        args: List<String>,
        read: (InputStream) -> Unit,
    ): Int =
        // A read only look: never take the index lock to refresh it.
        workspaceGit.stream(root, args, mapOf("GIT_OPTIONAL_LOCKS" to "0"), read = read)

    private fun digest(keep: Boolean = false): Hash = Hash(keep)

    private fun hex(hash: Hash): String = hash.digest().joinToString("") { "%02x".format(it) }.take(HEX_CHARS)

    /** A sha256 digest that can also keep the bytes it saw, for the short git outputs read as text. */
    private class Hash(
        private val keep: Boolean,
    ) {
        private val sha = MessageDigest.getInstance("SHA-256")
        private val kept = java.io.ByteArrayOutputStream()

        val stored: ByteArray get() = kept.toByteArray()

        fun update(bytes: ByteArray) {
            sha.update(bytes)
            if (keep) kept.write(bytes)
        }

        fun updateFrom(input: InputStream) {
            val chunk = ByteArray(CHUNK)
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                sha.update(chunk, 0, read)
                if (keep) kept.write(chunk, 0, read)
            }
        }

        fun digest(): ByteArray = sha.digest()
    }

    private companion object {
        val DIFF_OPTIONS = arrayOf("--binary", "--no-ext-diff", "--no-textconv", "--no-color", "--no-renames")

        /** Every path of the work tree but the result file (m2-15), as a literal path so no glob widens it. */
        val PATHS = arrayOf("--", ".", ":(exclude,literal)${ResultFile.PATH}")
        const val NO_HEAD = "none"

        /** The magic of a pathspec git takes as the path itself, no glob. */
        const val LITERAL = ":(literal)"

        /** The most paths, and the most of their characters, one `git clean` of the held restore takes (Loop-303). */
        const val CLEAN_BATCH = 1_000
        const val CLEAN_BATCH_CHARS = 100_000

        /** Git's own state at the top of a folder, left out of a `tree:` hash (m4-20): a read only git command can change it. */
        const val GIT_DIR = ".git"

        const val HEX_CHARS = 16
        const val CHUNK = 8192
    }
}

/**
 * The workspace fingerprint with the host's git and environment, the one the orchestrator uses unless told otherwise,
 * and the helpers that read a fingerprint.
 */
object WorkspaceFingerprint : WorkspaceFingerprinter() {
    /** The hash of nothing, sha256 cut like every hash here: the `<diff>` and `<untracked>` of a clean work tree. */
    const val EMPTY_HASH: String = "e3b0c44298fc1c14"

    /**
     * The commit a `git:` [fingerprint] names when it also says the work tree was clean, nothing uncommitted and no
     * untracked file (m2-25): what a push of that commit carries is exactly what was verified. Null otherwise, for a
     * `tree:` fingerprint, a work tree with no commit or one with changes.
     */
    fun committedHead(fingerprint: String): String? {
        val parts = fingerprint.split(':')
        if (parts.size != GIT_PARTS || parts[0] != "git") return null
        val (_, head, diff, untracked) = parts
        if (!COMMIT.matches(head) || diff != EMPTY_HASH || untracked != EMPTY_HASH) return null
        return head
    }

    private val COMMIT = Regex("[0-9a-f]{40}|[0-9a-f]{64}")

    private const val GIT_PARTS = 4
}
