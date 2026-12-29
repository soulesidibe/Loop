package loop.core.verify

import loop.api.CloneLayout
import loop.api.HostGit
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Every git command Loop runs in a workspace for itself (m2-25, m2-26, part of bl-55): the fingerprint, the tree
 * restore and the merge check. The workspace's `.git/config` is shared with the project and the agent can write it,
 * so each command gets Loop's [PINS] and [MORE_PINS] on its command line (no hooks, no fsmonitor, no signing, no
 * signature check, no gpg program, no automatic gc or maintenance, no replace refs), only `PATH`,
 * `HOME` and the locale of [env] ([minimal]: no token, no Anthropic key, no `GIT_` variable that could point git at
 * another repository) plus `GIT_TERMINAL_PROMPT=0` and, last, [NO_LAZY_FETCH] (bl-246), and is stopped with what it started after [timeout]. Filters and
 * merge drivers the workspace's config names run with it: under `sandbox.kind: none` as Loop's user, under any other
 * kind in the git profile (Loop-302), since every process starts through [GitStart] with [sandboxes], read per call.
 * A root that is, or is inside, a workspace then starts wrapped, the enclosing workspace as the profile's workspace,
 * and a sandbox failure fails the call with an [IOException], never a host side git. Git in the project and in a
 * temporary repository stays host side.
 *
 * bl-253: in a clone workspace, a root [clones] covers in `workspace.git: clone`, every git process first passes
 * [CloneLayout] (a refusal runs no git and fails the call with an [IOException] naming the path or the key), then
 * runs with `GIT_DIR` and `GIT_COMMON_DIR` at the clone's `.git` and `GIT_WORK_TREE` at the clone, real paths, set after
 * the caller's variables. Git in the project and in a temporary repository gets neither.
 */
class WorkspaceGit(
    env: Map<String, String> = System.getenv(),
    private val git: String = HostGit.command(env),
    private val timeout: Duration = DEFAULT_TIMEOUT,
    private val startProcess: (ProcessBuilder) -> Process = { it.start() },
    private val workTreeLimits: WorkTreeLimits = WorkTreeLimits(),
    /** bl-253: the clone workspaces of the workflow in effect, none by default (`hooks` mode). */
    private val clones: CloneRoots = CloneRoots.NONE,
    /** Loop-302: the sandbox of git in a workspace under the workflow in effect, none by default. */
    private val sandboxes: GitSandboxes = GitSandboxes.NONE,
) {
    /** This git with [roots] as its clone workspaces, every other setting kept (bl-253). */
    fun withClones(roots: CloneRoots): WorkspaceGit = WorkspaceGit(env, git, timeout, startProcess, workTreeLimits, roots, sandboxes)

    /** This git with [sandboxes] as the sandbox of git in a workspace, every other setting kept (Loop-302). */
    fun withSandbox(sandboxes: GitSandboxes): WorkspaceGit =
        WorkspaceGit(env, git, timeout, startProcess, workTreeLimits, clones, sandboxes)

    private val gitStart = GitStart(sandboxes)

    /**
     * A switch that stops the git commands and the hashing of one read, such as [workTree], from another thread (bl-149):
     * [cancel] stops the git it started, if one runs, and every later step fails with an [IOException].
     */
    class Cancellation {
        @Volatile
        var cancelled: Boolean = false
            private set

        private var process: Process? = null

        /** Stops the read: its running git now, its next step at once. */
        fun cancel() {
            val running =
                synchronized(this) {
                    cancelled = true
                    process
                }
            running?.let(::stop)
        }

        /** The read started [started]: it is stopped at once when the read is already cancelled. */
        internal fun started(started: Process) {
            val stopNow =
                synchronized(this) {
                    process = started
                    cancelled
                }
            if (stopNow) stop(started)
        }

        /** Fails when the read was cancelled. */
        internal fun check() {
            if (cancelled) throw IOException(CANCELLED)
        }
    }

    private val env: Map<String, String> = minimal(env)

    /** What one git command printed and how it exited. */
    data class Outcome(
        val code: Int,
        val stdout: String,
        val stderr: String,
    ) {
        /** The first line of stderr, else of stdout, for a message. */
        fun firstLine(): String =
            (stderr.lineSequence() + stdout.lineSequence())
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("hint:") }
                ?: "no output"
    }

    /**
     * Runs git with [args] in [root], [read] consuming its stdout as it comes, stderr discarded; its exit code. [extra]
     * is added to the environment. A git that does not finish within the timeout is stopped and fails with an
     * [IOException], like one that cannot start.
     */
    fun stream(
        root: Path,
        args: List<String>,
        extra: Map<String, String> = emptyMap(),
        cancellation: Cancellation? = null,
        read: (InputStream) -> Unit,
    ): Int {
        val builder = ProcessBuilder(command(root, args)).redirectError(ProcessBuilder.Redirect.DISCARD)
        return start(builder, extra, cancellation, pinsFor(root, cancellation), root, args, stderrOf = null) { process ->
            process.inputStream.use(read)
            process.waitFor()
        }
    }

    /**
     * Runs git with [args] in [root] and keeps what it prints; [extra] is added to the environment, and a [cancellation]
     * stops it.
     */
    fun run(
        root: Path,
        vararg args: String,
        extra: Map<String, String> = emptyMap(),
        cancellation: Cancellation? = null,
    ): Outcome {
        val builder = ProcessBuilder(command(root, args.toList()))
        return start(builder, extra, cancellation, pinsFor(root, cancellation), root, args.toList(), stderrOf = { it.stderr }) { process ->
            collect(process)
        }
    }

    /** What [process] printed and how it exited, stderr read on a thread of its own. */
    private fun collect(process: Process): Outcome {
        val err = ByteArrayOutputStream()
        var errorRead: Result<Long>? = null
        val errors =
            Thread {
                errorRead = runCatching { process.errorStream.use { it.copyTo(err) } }
            }.apply { isDaemon = true }
        errors.start()
        val out = runCatching { process.inputStream.use { it.readBytes() } }
        val code = process.waitFor()
        errors.join()
        errorRead!!.getOrThrow()
        return Outcome(code, String(out.getOrThrow(), Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    /**
     * bl-253: every `extensions.refStorage` value of the config file [config], read with `git config --file` from the
     * temporary folder, outside any workspace, with no include followed (git reads the extensions of a repository the
     * same way), so the config it reads never decides where this read goes. No layout check and no pin. A git failure
     * other than "no such key" is an [IOException].
     */
    fun refStorage(config: Path): List<String> {
        val outside = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath()
        val args = listOf("config", "--file", config.toString(), "--no-includes", "--get-all", "extensions.refstorage")
        // Loop-302: the temporary folder is in no workspace, so this git stays host side, as the layout check needs.
        val outcome = start(ProcessBuilder(command(outside, args)), emptyMap(), null, pins = null, outside, args, { it.stderr }, ::collect)
        return when (outcome.code) {
            0 ->
                outcome.stdout
                    .lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            1 -> emptyList()
            else -> throw IOException("cannot read extensions.refStorage of $config: ${outcome.firstLine()}")
        }
    }

    /**
     * bl-253: the variables that pin git to the clone workspace [root], after [CloneLayout] passed, or null when [root]
     * is not a clone workspace in effect. A refusal is an [IOException] naming its reason, and no git runs.
     */
    private fun pinsFor(
        root: Path,
        cancellation: Cancellation?,
    ): Map<String, String>? {
        val scope = clones.current() ?: return null
        if (!scope.covers(root)) return null
        cancellation?.check()
        val workspace = root.toAbsolutePath().normalize()
        scope.refusal(workspace)?.let { throw IOException("Loop runs no git in the clone $workspace: $it") }
        // m5-17: the layout's reason names the path, so a reason cut at 200 characters, a merge check's, keeps the fix.
        CloneLayout.refusal(workspace, ::refStorage)?.let {
            throw IOException("Loop runs no git in a workspace that is not a clone of the project, $it")
        }
        return CloneLayout.pins(workspace.toRealPath())
    }

    /** The commit `HEAD` of [root] is at; a [cancellation] stops the read. */
    fun head(
        root: Path,
        cancellation: Cancellation? = null,
    ): String {
        val outcome = run(root, "rev-parse", "--verify", "-q", "HEAD", cancellation = cancellation)
        if (outcome.code != 0) throw IOException("git rev-parse HEAD exited with code ${outcome.code}: ${outcome.firstLine()}")
        return outcome.stdout.trim()
    }

    /**
     * Each file [head] changes against its merge base with [base] (m2-28), the diff of the branch's own work: its
     * path and the lines added and deleted. Renames are listed as a deletion and an addition, so both paths are seen.
     * No external diff or text conversion runs, and no attribute can hide lines (send back 2 of PR #75): a file
     * numstat prints as `-`, a binary one or one a `-diff` or `binary` line in a committed `.gitattributes`, the shared
     * `info/attributes` or a `core.attributesFile` marks, is counted from its patch as text instead. One whose patch
     * cannot be read either is kept as not [DiffEntry.counted], and so is each past the first [TEXT_COUNTS_MAX] counted
     * this way (op-17). A git failure is an [IOException].
     */
    fun diffStat(
        root: Path,
        base: String,
        head: String,
    ): List<DiffEntry> {
        val outcome = run(root, *NO_ATTRIBUTES, "diff", "--numstat", "-z", *DIFF_AS_TEXT, "$base...$head", "--")
        if (outcome.code != 0) throw IOException("git diff exited with code ${outcome.code}: ${outcome.firstLine()}")
        // op-17: one git per file counted as text, so past TEXT_COUNTS_MAX of them the rest are kept as not counted.
        var textCounted = 0
        return outcome.stdout
            .split('\u0000')
            .filter { it.isNotEmpty() }
            .map { line ->
                val parts = line.split('\t', limit = 3)
                if (parts.size != 3) throw IOException("git diff printed an unexpected line: ${line.take(LINE_MAX)}")
                val path = parts[2]
                val added = parts[0].toIntOrNull()
                val deleted = parts[1].toIntOrNull()
                if (added != null && deleted != null) {
                    DiffEntry(path, added, deleted)
                } else {
                    val counts = if (textCounted++ < TEXT_COUNTS_MAX) textCounts(root, base, head, path) else null
                    counts?.let { (plus, minus) -> DiffEntry(path, plus, minus) } ?: DiffEntry(path, 0, 0, counted = false)
                }
            }
    }

    /**
     * The lines added and deleted in the patch of the one file [path], diffed as text whatever its attributes say; null
     * when git fails or prints no patch for it, so a path that matches nothing is never counted as 0 lines (bl-96).
     * Every line after the first hunk header that starts with `+` or `-` is a change. The patch is read as it streams,
     * a few bytes of each line kept, so a very large file is counted in constant memory (op-17).
     */
    private fun textCounts(
        root: Path,
        base: String,
        head: String,
        path: String,
    ): Pair<Int, Int>? {
        val args = listOf(*NO_ATTRIBUTES, "--literal-pathspecs", "diff", "--no-color", *DIFF_AS_TEXT, "$base...$head", "--", path)
        val counter = PatchLineCounter()
        val code =
            stream(root, args) { input ->
                val buffer = ByteArray(READ_CHARS)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    for (i in 0 until read) counter.accept(buffer[i])
                }
                counter.end()
            }
        if (code != 0 || !counter.isPatch) return null
        return counter.added to counter.deleted
    }

    /** Counts the lines of one file's patch byte by byte (op-17), keeping only the start of the line it is in. */
    private class PatchLineCounter {
        var added = 0
        var deleted = 0

        /** True when the first line starts with `diff --git `, as a patch git printed does. */
        var isPatch = false
        private var lines = 0
        private var inHunks = false
        private val start = ByteArray(PATCH_HEADER.size)
        private var length = 0

        fun accept(byte: Byte) {
            if (byte == NEWLINE) {
                line()
            } else if (length < start.size) {
                start[length++] = byte
            }
        }

        /** The end of the patch: a last line with no newline is counted too. */
        fun end() {
            if (length > 0) line()
        }

        private fun line() {
            if (lines++ == 0) {
                isPatch = length == PATCH_HEADER.size && start.contentEquals(PATCH_HEADER)
            } else if (!inHunks) {
                inHunks = length >= 2 && start[0] == AT && start[1] == AT
            } else if (length > 0) {
                when (start[0]) {
                    PLUS -> added++
                    MINUS -> deleted++
                }
            }
            length = 0
        }

        private companion object {
            val PATCH_HEADER = "diff --git ".toByteArray(Charsets.US_ASCII)
            const val NEWLINE = '\n'.code.toByte()
            const val AT = '@'.code.toByte()
            const val PLUS = '+'.code.toByte()
            const val MINUS = '-'.code.toByte()
        }
    }

    /**
     * The text of the diff of [head] against its merge base with [base] (m2-28), for the merge risk reviewer, cut at
     * [maxChars]. No color, external diff or text conversion, and every file as text whatever its attributes say, as
     * [diffStat] counts it; a NUL byte of a binary file is shown as U+FFFD. Only the first [maxChars] are kept as git
     * prints, the rest read and dropped, so a large diff never sits in memory whole (bl-96). A git failure is an
     * [IOException].
     */
    fun diffText(
        root: Path,
        base: String,
        head: String,
        maxChars: Int,
    ): String {
        val text = StringBuilder()
        val args = listOf(*NO_ATTRIBUTES, "diff", "--no-color", *DIFF_AS_TEXT, "$base...$head", "--")
        val code =
            stream(root, args) { input ->
                val reader = input.reader(Charsets.UTF_8)
                val buffer = CharArray(READ_CHARS)
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    val room = maxChars - text.length
                    if (room > 0) text.appendRange(buffer, 0, minOf(read, room))
                }
            }
        if (code != 0) throw IOException("git diff exited with code $code")
        return text.toString().replace('\u0000', '\uFFFD')
    }

    /**
     * The paths of the files that differ from [from] to [to] (bl-176), or, with [sinceMergeBase], from the merge base of
     * [from] and [to] to [to]. No rename detection, so a renamed file counts under both of its paths. A git failure is
     * an [IOException].
     */
    fun changedFiles(
        root: Path,
        from: String,
        to: String,
        sinceMergeBase: Boolean,
    ): List<String> {
        val range = if (sinceMergeBase) listOf("$from...$to") else listOf(from, to)
        val outcome = run(root, *NO_ATTRIBUTES, "diff", "--name-only", "-z", "--no-renames", *range.toTypedArray(), "--")
        if (outcome.code != 0) throw IOException("git diff exited with code ${outcome.code}: ${outcome.firstLine()}")
        return outcome.stdout.split('\u0000').filter { it.isNotEmpty() }
    }

    /**
     * The paths of the files the working tree of [root] changed since [commit] (m5-44): those committed since, those
     * changed and not committed, and the untracked files git does not ignore, each once and sorted. No rename detection,
     * so a renamed file counts under both of its paths. A git failure is an [IOException].
     */
    fun changedSince(
        root: Path,
        commit: String,
    ): List<String> {
        val diff = run(root, *NO_ATTRIBUTES, "diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", commit, "--")
        if (diff.code != 0) throw IOException("git diff exited with code ${diff.code}: ${diff.firstLine()}")
        val untracked = run(root, "ls-files", "--others", "--exclude-standard", "-z")
        if (untracked.code != 0) throw IOException("git ls-files exited with code ${untracked.code}: ${untracked.firstLine()}")
        return (diff.stdout.split('\u0000') + untracked.stdout.split('\u0000')).filter { it.isNotEmpty() }.distinct().sorted()
    }

    /**
     * The paths of the files [commit] holds under the folder [dir] (m2-28), read from the commit, not the work tree;
     * empty when it holds none. A git failure is an [IOException].
     */
    fun files(
        root: Path,
        commit: String,
        dir: String,
    ): List<String> {
        val outcome = run(root, "ls-tree", "-r", "-z", "--name-only", commit, "--", dir)
        if (outcome.code != 0) throw IOException("git ls-tree exited with code ${outcome.code}: ${outcome.firstLine()}")
        return outcome.stdout.split('\u0000').filter { it.isNotEmpty() }
    }

    /**
     * Every entry of the work tree of [root] that no commit holds: the files git does not track, ignored or not, by an
     * ignore rule of any source. A folder with no tracked file is one entry that ends with `/`, so a folder of
     * dependencies is one line, but the files of `.loop/` are listed each, since the result file is among them. A git
     * failure is an [IOException].
     */
    fun untracked(root: Path): List<String> {
        val folded = untrackedIn(root, "--directory", "--no-empty-directory")
        val entries = if (LOOP_FOLDER in folded) folded - LOOP_FOLDER + untrackedIn(root, "--", LOOP_FOLDER) else folded
        return entries.sorted()
    }

    private fun untrackedIn(
        root: Path,
        vararg args: String,
    ): List<String> {
        val outcome = run(root, "ls-files", "--others", "-z", *args)
        if (outcome.code != 0) throw IOException("git ls-files exited with code ${outcome.code}: ${outcome.firstLine()}")
        return outcome.stdout.split('\u0000').filter { it.isNotEmpty() }
    }

    /**
     * A fingerprint of the work tree of [root] against its HEAD (bl-136): the SHA-256 of the path of every entry
     * `git status` lists, tracked changes and untracked files git does not ignore, each with what its file holds, so a
     * second edit of a file already changed reads differently. Ignored files, such as a gitignored `.scratch/`, are left
     * out. It takes no optional lock, so the index is never rewritten.
     *
     * bl-149: it reads file content only. The status letters are left out and each path counts once, so `git add`,
     * `git reset` or a stash and its pop with no content change read the same. A regular file reads as the hash of its
     * content, or as its size and modified time when it is over [WorkTreeLimits.fileBytes] or Loop cannot open it, so
     * one unreadable file never fails the whole read and a change to it still shows. A symbolic link reads as the name
     * of its target, a deleted file as nothing, and a nested repository or submodule as its HEAD and its own work tree
     * fingerprint, down to [WorkTreeLimits.depth]. The read is bounded: `git status` is read as it streams, more than
     * [WorkTreeLimits.entries] entries in all fail it, and a [cancellation] stops its git and its hashing at the next
     * chunk. A git failure, in a folder that is not a git work tree for one, is an [IOException].
     */
    fun workTree(
        root: Path,
        cancellation: Cancellation = Cancellation(),
    ): String = workTree(root, cancellation, depth = 0, entries = intArrayOf(0))

    /** The [workTree] of [root], a repository [depth] levels below the first, [entries] counting the entries read so far. */
    private fun workTree(
        root: Path,
        cancellation: Cancellation,
        depth: Int,
        entries: IntArray,
    ): String {
        val paths = statusPaths(root, cancellation, entries)
        val digest = MessageDigest.getInstance(SHA_256)
        paths.forEach { path ->
            digest.update(path.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(content(root.resolve(path), cancellation, depth, entries).toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    /**
     * The paths `git status` lists in [root], sorted, each once: a path both staged for deletion and untracked is one
     * path. Read as git prints them, entry by entry, with at most [WorkTreeLimits.entries] counted in [entries].
     */
    private fun statusPaths(
        root: Path,
        cancellation: Cancellation,
        entries: IntArray,
    ): Set<String> {
        val paths = sortedSetOf<String>()
        var overflow = false
        val code =
            stream(root, STATUS_ARGS, cancellation = cancellation) { input ->
                val entry = ByteArrayOutputStream()
                val buffer = ByteArray(BUFFER_BYTES)
                while (!overflow) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    for (index in 0 until read) {
                        val byte = buffer[index]
                        if (byte.toInt() != 0) {
                            if (entry.size() < ENTRY_BYTES_MAX) entry.write(byte.toInt())
                            continue
                        }
                        val line = entry.toString(Charsets.UTF_8)
                        entry.reset()
                        if (line.length <= STATUS_PREFIX) continue
                        if (++entries[0] > workTreeLimits.entries) {
                            overflow = true
                            break
                        }
                        paths += line.substring(STATUS_PREFIX)
                    }
                }
            }
        if (overflow) throw IOException("git status lists more than ${workTreeLimits.entries} entries")
        if (code != 0) throw IOException("git status exited with code $code")
        return paths
    }

    /** What the entry at [path] holds, as [workTree] reads it. */
    private fun content(
        path: Path,
        cancellation: Cancellation,
        depth: Int,
        entries: IntArray,
    ): String {
        cancellation.check()
        val attributes =
            try {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (e: NoSuchFileException) {
                return ""
            } catch (e: IOException) {
                return "unreadable"
            }
        val stamp = "${attributes.size()}:${attributes.lastModifiedTime().toMillis()}"
        return when {
            attributes.isSymbolicLink ->
                "link:" + runCatching { Files.readSymbolicLink(path).toString() }.getOrDefault("unreadable")
            attributes.isRegularFile ->
                if (attributes.size() > workTreeLimits.fileBytes) {
                    "large:$stamp"
                } else {
                    try {
                        "file:" + contentHash(path, cancellation)
                    } catch (e: IOException) {
                        if (cancellation.cancelled) throw e
                        "unreadable:$stamp"
                    }
                }
            attributes.isDirectory && depth < workTreeLimits.depth && Files.exists(path.resolve(".git"), LinkOption.NOFOLLOW_LINKS) -> {
                val head = run(path, "rev-parse", "--verify", "-q", "HEAD", cancellation = cancellation)
                val commit = if (head.code == 0) head.stdout.trim() else ""
                "repo:$commit:" + workTree(path, cancellation, depth + 1, entries)
            }
            else -> "other"
        }
    }

    /** The SHA-256 of the content of the file at [path], never following a link, read chunk by chunk until cancelled. */
    private fun contentHash(
        path: Path,
        cancellation: Cancellation,
    ): String {
        val digest = MessageDigest.getInstance(SHA_256)
        Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val buffer = ByteBuffer.allocate(BUFFER_BYTES)
            while (true) {
                cancellation.check()
                buffer.clear()
                if (channel.read(buffer) < 0) break
                buffer.flip()
                digest.update(buffer)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    /** True when [sha] names a commit the repository of [root] holds. */
    fun hasCommit(
        root: Path,
        sha: String,
    ): Boolean {
        val outcome = run(root, "cat-file", "-t", sha)
        return outcome.code == 0 && outcome.stdout.trim() == "commit"
    }

    /** True when [ancestor] is an ancestor of [commit], or the same commit; a git failure is an [IOException]. */
    fun isAncestor(
        root: Path,
        ancestor: String,
        commit: String,
    ): Boolean {
        val outcome = run(root, "merge-base", "--is-ancestor", ancestor, commit)
        return when (outcome.code) {
            0 -> true
            1 -> false
            else -> throw IOException("git merge-base exited with code ${outcome.code}: ${outcome.firstLine()}")
        }
    }

    /** How a [merge] ended: [Merged] at its new head, or a [Conflict] already aborted, the work tree back where it was. */
    sealed interface MergeOutcome {
        data class Merged(
            val head: String,
        ) : MergeOutcome

        data class Conflict(
            val detail: String,
        ) : MergeOutcome
    }

    /**
     * Merges [sha] into the branch checked out in [root] with a merge commit, never a fast forward, authored and
     * committed by Loop with [message]. A merge that stops with conflicted paths, a [MergeOutcome.Conflict], is aborted
     * so the work tree is back at its commit. Any other failure of the merge (a lock file, an untracked file in the
     * way, a bad object) is an [IOException] quoting git, after the work tree is put back the same way; so is any other
     * git failure.
     */
    fun merge(
        root: Path,
        sha: String,
        message: String,
    ): MergeOutcome {
        val before = head(root)
        val outcome = run(root, "merge", "--no-ff", "--no-edit", "--no-verify", "-m", message, sha, extra = LOOP_IDENTITY)
        if (outcome.code == 0) return MergeOutcome.Merged(head(root))
        val conflicted = conflictedPaths(root)
        if (conflicted.isNotEmpty()) {
            abort(root)
            checkHead(root, before)
            return MergeOutcome.Conflict(conflictDetail(conflicted))
        }
        val cleanup = runCatching { if (merging(root)) abort(root) }.exceptionOrNull()
        checkHead(root, before)
        val failed = "git merge exited with code ${outcome.code}: ${outcome.firstLine()}"
        throw IOException(cleanup?.let { "$failed, then ${it.message}" } ?: failed)
    }

    /** How a [mergeTree] ended: [Clean], or a [Conflict] in [Conflict.paths], [Conflict.detail] as a [merge] shows it. */
    sealed interface MergeTreeOutcome {
        data object Clean : MergeTreeOutcome

        data class Conflict(
            val paths: List<String>,
            val detail: String,
        ) : MergeTreeOutcome
    }

    /**
     * Whether merging [base] into [head] conflicts (bl-178), read with `git merge-tree --write-tree` (git 2.38 or later)
     * under the same pins as [merge]. It writes objects only, never the work tree, the index or a ref. Exit 0 is
     * [MergeTreeOutcome.Clean]; exit 1 with a tree id first is a [MergeTreeOutcome.Conflict] naming the conflicted
     * paths. Anything else, a missing object, a git too old for `--write-tree` or a conflict that names no path, is an
     * [IOException].
     */
    fun mergeTree(
        root: Path,
        base: String,
        head: String,
    ): MergeTreeOutcome {
        val outcome = run(root, "merge-tree", "--write-tree", "--name-only", "--no-messages", "-z", base, head)
        if (outcome.code == 0) return MergeTreeOutcome.Clean
        val fields = outcome.stdout.split('\u0000')
        val paths = fields.drop(1).filter { it.isNotEmpty() }
        if (outcome.code == 1 && TREE_ID.matches(fields.first()) && paths.isNotEmpty()) {
            val conflicted = paths.distinct()
            return MergeTreeOutcome.Conflict(conflicted, conflictDetail(conflicted))
        }
        throw IOException("git merge-tree exited with code ${outcome.code}: ${outcome.firstLine()}")
    }

    /** Fails when `HEAD` of [root] is no longer [before] after a merge was undone. */
    private fun checkHead(
        root: Path,
        before: String,
    ) {
        val after = head(root)
        if (after != before) throw IOException("the aborted merge left HEAD at $after, not $before")
    }

    /** True when [root] has a merge in progress, a `MERGE_HEAD`. */
    private fun merging(root: Path): Boolean = run(root, "rev-parse", "--verify", "-q", "MERGE_HEAD").code == 0

    /** The paths `git diff --diff-filter=U` lists as conflicted in [root], empty when it lists none or fails. */
    private fun conflictedPaths(root: Path): List<String> {
        val listed = run(root, "diff", "--name-only", "--diff-filter=U", "-z")
        if (listed.code != 0) return emptyList()
        return listed.stdout.split('\u0000').filter { it.isNotEmpty() }
    }

    /** The conflicted [paths] as one short line. */
    private fun conflictDetail(paths: List<String>): String {
        val shown = paths.take(MAX_PATHS).joinToString(", ") { it.take(MAX_PATH_CHARS) }
        return "conflict in $shown" + if (paths.size > MAX_PATHS) " and ${paths.size - MAX_PATHS} more" else ""
    }

    /**
     * Aborts the merge Loop left in [root] at the commit [head] (m2-26), when a stop came between `git merge` and its
     * end: true when one was in progress there and is now aborted, false when there was none.
     */
    fun abortStrandedMerge(
        root: Path,
        head: String,
    ): Boolean {
        if (!merging(root) || head(root) != head) return false
        abort(root)
        checkHead(root, head)
        return true
    }

    /** The parents of the commit [sha] in [root], in order; a git failure is an [IOException]. */
    fun parents(
        root: Path,
        sha: String,
    ): List<String> {
        val outcome = run(root, "rev-list", "--parents", "-n", "1", sha, "--")
        if (outcome.code != 0) throw IOException("git rev-list exited with code ${outcome.code}: ${outcome.firstLine()}")
        return outcome.stdout
            .trim()
            .split(' ')
            .drop(1)
    }

    /** Aborts a merge in progress in [root], resetting its work tree to `HEAD` when git has no merge to abort. */
    private fun abort(root: Path) {
        val aborted = run(root, "merge", "--abort")
        if (aborted.code == 0) return
        val reset = run(root, "reset", "--hard", "--quiet", "HEAD")
        if (reset.code != 0) throw IOException("cannot abort the merge: ${aborted.firstLine()}, then ${reset.firstLine()}")
    }

    private fun command(
        root: Path,
        args: List<String>,
    ): List<String> = listOf(git) + PINS + listOf("-C", root.toString()) + MORE_PINS + args

    /**
     * Starts git as [builder] says in [root], running [args], and hands it to [body]. Loop-302: through [GitStart], so a
     * root in a workspace under the sandbox in effect starts wrapped in the git profile; [stderrOf] reads the stderr of
     * [body]'s result, null when [body] does not read it, whose stderr is then read here. A wrapper failure fails the
     * call before [body]'s result is handed back.
     */
    private fun <T> start(
        builder: ProcessBuilder,
        extra: Map<String, String>,
        cancellation: Cancellation?,
        pins: Map<String, String>?,
        root: Path,
        args: List<String>,
        stderrOf: ((T) -> String)?,
        body: (Process) -> T,
    ): T {
        cancellation?.check()
        builder.environment().clear()
        builder.environment().putAll(env)
        builder.environment()["GIT_TERMINAL_PROMPT"] = "0"
        builder.environment().putAll(extra)
        // bl-253: after the extras, so no caller moves git off the clone it checked.
        pins?.let { builder.environment().putAll(it) }
        // bl-246: last, so no extra turns it back on. A promisor the agent configures never runs as the operator.
        builder.environment()[NO_LAZY_FETCH] = "1"
        // Loop-302: the environment stays this minimal one with its pins last; the wrap only adds what the sandbox needs.
        val wrap = gitStart.wrap(builder, root)
        if (wrap == null) return started(builder, cancellation, body = body)
        try {
            val drained = if (stderrOf == null) StderrTail() else null
            if (drained != null) builder.redirectError(ProcessBuilder.Redirect.PIPE)
            var code = -1
            val result =
                started(builder, cancellation, drained, onStart = wrap::started) { process ->
                    body(process).also { code = process.waitFor() }
                }
            GitStart.check(code, stderrOf?.invoke(result) ?: drained?.text().orEmpty())
            wrap.ended(GitStart.readsDenials(args, code))
            return result
        } finally {
            wrap.close()
        }
    }

    private fun <T> started(
        builder: ProcessBuilder,
        cancellation: Cancellation?,
        drained: StderrTail? = null,
        onStart: (Process) -> Unit = {},
        body: (Process) -> T,
    ): T {
        val process = startProcess(builder)
        onStart(process)
        drained?.drain(process)
        cancellation?.started(process)
        val timedOut = AtomicBoolean(false)
        val watchdog =
            WATCHDOG.schedule(
                {
                    if (process.isAlive) {
                        timedOut.set(true)
                        stop(process)
                    }
                },
                timeout.inWholeMilliseconds,
                TimeUnit.MILLISECONDS,
            )
        try {
            process.outputStream.close()
            val result = body(process)
            if (timedOut.get()) throw IOException("git did not finish within $timeout")
            cancellation?.check()
            return result
        } catch (e: IOException) {
            if (timedOut.get()) throw IOException("git did not finish within $timeout", e)
            if (cancellation?.cancelled == true) throw IOException(CANCELLED, e)
            throw e
        } finally {
            watchdog.cancel(false)
            if (process.isAlive) stop(process)
        }
    }

    /**
     * The first [STDERR_MAX] bytes of the stderr of a wrapped git whose caller discards it (Loop-302), read on a thread of
     * its own so a full pipe never blocks git: enough to tell a `sandbox-exec:` line from git's own.
     */
    private class StderrTail {
        private val kept = ByteArrayOutputStream()
        private var reader: Thread? = null

        fun drain(process: Process) {
            reader =
                Thread {
                    runCatching {
                        process.errorStream.use { input ->
                            val buffer = ByteArray(STDERR_MAX)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                synchronized(kept) {
                                    val room = STDERR_MAX - kept.size()
                                    if (room > 0) kept.write(buffer, 0, minOf(read, room))
                                }
                            }
                        }
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
        }

        fun text(): String {
            reader?.join(STDERR_WAIT_MS)
            return synchronized(kept) { kept.toString(Charsets.UTF_8) }
        }
    }

    override fun toString(): String = "WorkspaceGit(git=$git, timeout=$timeout)"

    companion object {
        val DEFAULT_TIMEOUT: Duration = 5.minutes

        /** No `core.attributesFile` of any config is read by a diff Loop counts (send back 2 of PR #75). */
        private val NO_ATTRIBUTES = arrayOf("-c", "core.attributesFile=/dev/null")

        /**
         * Patches as text, no rename pairing, no external diff and no text conversion (m2-28); numstat ignores `--text`.
         * Every gitlink change is shown, whatever `diff.ignoreSubmodules` the shared config sets (bl-96).
         */
        private val DIFF_AS_TEXT = arrayOf("--text", "--no-renames", "--no-ext-diff", "--no-textconv", "--ignore-submodules=none")

        /** The tree id `git merge-tree --write-tree` prints first, SHA-1 or SHA-256. */
        private val TREE_ID = Regex("[0-9a-f]{40}|[0-9a-f]{64}")

        /** The characters [diffText] reads at a time. */
        private const val READ_CHARS: Int = 8_192

        /** The most of an unexpected git line an error shows. */
        private const val LINE_MAX: Int = 200

        /** The most files of one diff counted from their patch as text (op-17), each one git; the rest are not counted. */
        const val TEXT_COUNTS_MAX: Int = 200

        /**
         * Loop's settings on the command line of every workspace git command: no hook of any config runs, no
         * fsmonitor program, no signing that could prompt, and no commit graph file, which an agent can edit to change
         * the merge base and ancestor answers Loop relies on (bl-32).
         */
        val PINS: List<String> =
            listOf("core.hooksPath=/dev/null", "core.fsmonitor=false", "commit.gpgsign=false", "core.commitGraph=false").flatMap {
                listOf("-c", it)
            }

        /**
         * More of Loop's settings, after `-C` (m2-26): no signature check on a merge, no gpg, ssh or x509 program of
         * any config, no automatic gc or maintenance started in the background, and replace refs ignored, so a
         * signed base tip or a planted `refs/replace/` changes nothing of what Loop runs or reads.
         */
        val MORE_PINS: List<String> =
            listOf(
                "merge.verifySignatures=false",
                "gpg.program=",
                "gpg.ssh.program=",
                "gpg.x509.program=",
                "gc.auto=0",
                "maintenance.auto=false",
            ).flatMap { listOf("-c", it) } + "--no-replace-objects"

        /**
         * bl-246: the variable that turns lazy fetch off (git 2.45 and later), set to `1` last in every git process Loop
         * starts in a workspace or the project. An agent that sets `extensions.partialClone` to an `ext::` URL in the
         * config and points a ref at a missing object would otherwise have Loop's next `rev-parse` or `status` run its
         * program. `0` turns lazy fetch back on, which is why no caller's variable may follow it.
         */
        const val NO_LAZY_FETCH: String = "GIT_NO_LAZY_FETCH"

        /** bl-253: the repository, the common folder and the work tree of every git Loop runs in a clone workspace. */
        const val GIT_DIR: String = "GIT_DIR"
        const val GIT_COMMON_DIR: String = "GIT_COMMON_DIR"
        const val GIT_WORK_TREE: String = "GIT_WORK_TREE"

        /** The author and committer of a merge commit Loop makes. */
        val LOOP_IDENTITY: Map<String, String> =
            mapOf(
                "GIT_AUTHOR_NAME" to "Loop",
                "GIT_AUTHOR_EMAIL" to "loop@localhost",
                "GIT_COMMITTER_NAME" to "Loop",
                "GIT_COMMITTER_EMAIL" to "loop@localhost",
            )

        /** `PATH`, `HOME` and the locale (`LANG`, `LANGUAGE`, `LC_*`) of [env], nothing else. */
        fun minimal(env: Map<String, String>): Map<String, String> = env.filterKeys { it in KEPT_ENV || it.startsWith("LC_") }

        private val KEPT_ENV = setOf("PATH", "HOME", "LANG", "LANGUAGE")

        private const val SHA_256 = "SHA-256"

        /** The `git status` of [workTree]: no optional lock, NUL separated, every untracked file, no rename pairs. */
        private val STATUS_ARGS =
            listOf("--no-optional-locks", "status", "--porcelain=v1", "-z", "--untracked-files=all", "--no-renames")

        /** The `XY ` status and space before the path of a `git status --porcelain=v1` entry. */
        private const val STATUS_PREFIX = 3

        /** The most of one `git status` entry kept, far above any path a file system allows. */
        private const val ENTRY_BYTES_MAX = 64 * 1024
        private const val BUFFER_BYTES = 64 * 1024

        private const val MAX_PATHS = 5

        /** The folder of the result file, as `git ls-files --directory` prints it when it holds no tracked file. */
        private const val LOOP_FOLDER = ".loop/"
        private const val MAX_PATH_CHARS = 100

        private const val CANCELLED = "the git read was cancelled"

        /** The most of a wrapped git's discarded stderr kept, and the longest wait for its end once git exited (Loop-302). */
        private const val STDERR_MAX = 8 * 1024
        private const val STDERR_WAIT_MS = 5_000L

        /** Stops [process] and what it started. */
        private fun stop(process: Process) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }

        private val WATCHDOG: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "loop-workspace-git").apply { isDaemon = true } }
    }
}

/**
 * The bounds of one [WorkspaceGit.workTree] read (bl-149): at most [entries] `git status` entries in all, nested
 * repositories included, the content of a file hashed only up to [fileBytes] (a larger one reads as its size and
 * modified time), and nested repositories or submodules read down to [depth] levels.
 */
data class WorkTreeLimits(
    val entries: Int = 20_000,
    val fileBytes: Long = 1024L * 1024L,
    val depth: Int = 2,
)

/**
 * One file of a diff (m2-28): its [path] and the lines [added] and [deleted]. [counted] is false when git printed no
 * count for it, `-`, so its lines are unknown and an auto merge cannot hold it under the size limit.
 */
data class DiffEntry(
    val path: String,
    val added: Int,
    val deleted: Int,
    val counted: Boolean = true,
)
