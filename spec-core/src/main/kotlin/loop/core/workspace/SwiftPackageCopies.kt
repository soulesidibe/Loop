package loop.core.workspace

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import loop.api.HostGit
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.verify.WorkspaceGit
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.toKotlinDuration

/**
 * Mirrors pinned `https://github.com/<owner>/<repo>` Swift packages declared in `Package.resolved` on the trusted base
 * commit into bare git repositories under [packagesDir] (`~/.loop-tools/packages`), and writes a gitconfig file with
 * `url.<file://...>.insteadOf` rules so sandboxed SwiftPM and Xcode builds resolve packages offline with `github.com`
 * kept closed.
 *
 * Security invariants:
 * - Reads `Package.resolved` only from the project repository's [baseRef] commit via git, never from an agent-writable
 *   workspace working tree.
 * - Accepts only plain-ASCII `https://github.com/<owner>/<repo>` (with optional `.git`), rejecting other hosts,
 *   non-https schemes (`file://`, `http://`, `ssh://`), user info, explicit ports, queries, fragments, percent
 *   encoding, and path traversal.
 * - Never executes package manifests, hooks, or fsmonitor: every copy is a bare git repository.
 * - Refuses symlinks on [packagesDir] and its subdirectories, and replaces the generated `gitconfig` atomically.
 * - Mirrors nothing when `sandbox.writable` covers [packagesDir]: the `config` of a repository an agent can write makes
 *   the host's next fetch run a command of the agent, whatever flags that fetch has.
 * - A failure never throws out of [prepare]; it records [Outcome.FAILED], cleans up any partial repository, and backs
 *   off retries for [retryAfter]. No new fetch starts once one [prepare] took [budget].
 */
class SwiftPackageCopies(
    private val packagesDir: Path,
    private val fetch: GitFetch = GitHubPackageFetch(),
    private val retryAfter: Duration = Duration.ofMinutes(RETRY_MINUTES),
    /** A new folder no sandboxed process writes: every profile denies the entries of this prefix in the temporary folder. */
    private val staging: () -> Path = { createTempDirectory("${Profiles.LOOP_ENTRY_PREFIX}-swift-package") },
    private val git: WorkspaceGit = WorkspaceGit(),
    private val localGit: String = HostGit.command(),
    private val budget: Duration = Duration.ofMinutes(BUDGET_MINUTES),
) {
    /** Fetches [pin] into the bare repository [bareRepo]; throws an [IOException] when it cannot. */
    fun interface GitFetch {
        fun fetch(
            pin: Pin,
            bareRepo: Path,
        )
    }

    /** A validated GitHub pin from `Package.resolved`. */
    data class Pin(
        val owner: String,
        val repo: String,
        val revision: String,
        val version: String? = null,
        val branch: String? = null,
        val location: String = "https://github.com/$owner/$repo.git",
    ) {
        /** Canonical URL preserving the pin's owner/repo casing without trailing `.git`. */
        val canonicalUrl: String get() = "https://$HOST/$owner/$repo"

        /** The URL as pinned, which SwiftPM gives git: with `.git` or without. */
        val pinnedUrl: String get() = if (location.endsWith(GIT_SUFFIX)) "$canonicalUrl$GIT_SUFFIX" else canonicalUrl

        /** Lowercased owner segment for the local bare repository path. */
        val normalizedOwner: String get() = owner.lowercase()

        /** Lowercased repo segment for the local bare repository path. */
        val normalizedRepo: String get() = repo.lowercase()
    }

    /** A raw entry parsed from `Package.resolved`, before URL and revision validation. */
    data class RawPin(
        val location: String,
        val revision: String,
        val version: String? = null,
        val branch: String? = null,
    )

    /** How one pin preparation ended. */
    enum class Outcome(
        val value: String,
    ) {
        /** The pinned commit was fetched into the bare copy. */
        FETCHED("fetched"),

        /** Refused by policy or backed off from an earlier failure. */
        SKIPPED("skipped"),

        /** Fetch attempted and failed; nothing broken was left behind. */
        FAILED("failed"),
    }

    /** Outcome for one pin processed by [prepare]. */
    data class Copy(
        val url: String,
        val revision: String,
        val outcome: Outcome,
        val reason: String?,
        val durationMs: Long,
    )

    /** Result of [prepare]: the processed [copies] (excluding already-cached pins) and the written [gitConfig], if any. */
    data class Prepared(
        val copies: List<Copy>,
        val gitConfig: Path?,
    )

    /** The [pins] of the base commit, and the [problems] that kept Loop from reading more of them. */
    private data class Resolved(
        val pins: List<RawPin>,
        val problems: List<String>,
    )

    private data class FailureKey(
        val bareRepo: Path,
        val revision: String,
    )

    private val failures = ConcurrentHashMap<FailureKey, TimeMark>()

    /**
     * Whether [sandbox] lets a process read the copies, through `sandbox.read_home`. With no reader there is nothing to
     * mirror: the attempt would wait for copies that no build uses.
     */
    fun readableIn(sandbox: SandboxConfig): Boolean = sandbox.readHome.any { real(packagesDir).startsWith(real(it)) }

    /**
     * Reads every `Package.resolved` blob in [baseRef] of [project], mirrors missing GitHub pins into [packagesDir],
     * and updates `<packagesDir>/gitconfig`. [writable] is the workflow's `sandbox.writable`.
     *
     * Returns null when [baseRef] holds no `Package.resolved` file with remote source-control pins.
     * Throws only [InterruptedException] when interrupted while waiting on a lock or running git.
     */
    fun prepare(
        project: Path,
        baseRef: String,
        projectGit: WorkspaceGit = git,
        writable: List<Path> = emptyList(),
    ): Prepared? {
        val begun = TimeSource.Monotonic.markNow()
        val resolved = readResolvedPins(project, baseRef, projectGit)
        val problems = resolved.problems.map { Copy("", "", Outcome.FAILED, shown(it), 0) }
        if (resolved.pins.isEmpty()) return problems.takeIf { it.isNotEmpty() }?.let { Prepared(it, null) }

        fun refused(reason: String) = Prepared(problems + Copy("", "", Outcome.SKIPPED, shown(reason), 0), null)

        if (!packagesDir.isAbsolute) return refused("packages directory $packagesDir is not an absolute path")
        val base = packagesDir.normalize()
        if (base.parent == null) return refused("packages directory cannot be the root folder")
        writable.firstOrNull { overlaps(it, base) }?.let {
            return refused("sandbox.writable lists $it, so an agent could change the copies in $base that git reads on the host")
        }

        val copies = problems.toMutableList()
        var anyReady = false
        for (raw in resolved.pins) {
            val started = TimeSource.Monotonic.markNow()
            val parsed = parsePin(raw.location, raw.revision, raw.version, raw.branch)
            val pin =
                parsed.getOrElse { error ->
                    copies +=
                        Copy(
                            shown(raw.location),
                            shown(raw.revision),
                            Outcome.SKIPPED,
                            shown(error.message ?: "invalid pin"),
                            started.elapsedNow().inWholeMilliseconds,
                        )
                    continue
                }
            val result = preparePin(base, pin, started, begun)
            if (result == null || result.outcome == Outcome.FETCHED) {
                anyReady = true
            }
            if (result != null) {
                copies += result
            }
        }

        val writtenConfig =
            if (anyReady) {
                caught { writeGitConfig(base) }.getOrElse { error ->
                    copies += Copy("", "", Outcome.FAILED, shown("cannot write gitconfig: ${error.message ?: error}"), 0)
                    null
                }
            } else {
                null
            }

        return Prepared(copies, writtenConfig)
    }

    /**
     * Prepares one validated [pin] under [base]. Returns null when [pin.revision] is already present locally (no
     * network fetch needed), or a [Copy] when fetched, skipped, or failed. [begun] is when the whole [prepare] began.
     */
    private fun preparePin(
        base: Path,
        pin: Pin,
        started: TimeMark,
        begun: TimeMark,
    ): Copy? {
        fun end(
            outcome: Outcome,
            reason: String? = null,
        ) = Copy(shown(pin.canonicalUrl), pin.revision, outcome, reason?.let(::shown), started.elapsedNow().inWholeMilliseconds)

        val bareRepo = bareRepoPath(base, pin) ?: return end(Outcome.SKIPPED, "package path escapes $base")
        val failureKey = FailureKey(bareRepo, pin.revision)
        val lock = REPO_LOCKS.computeIfAbsent(bareRepo) { ReentrantLock() }
        lock.lockInterruptibly()
        try {
            if (Files.isSymbolicLink(bareRepo)) {
                return end(Outcome.FAILED, "$bareRepo is a link, Loop reads or writes nothing through it")
            }
            val exists = isValidBareRepo(base, bareRepo)
            if (exists && isComplete(bareRepo, pin.revision)) {
                record(bareRepo, pin)
                return null
            }
            // Read under the lock, so an attempt that waited for a fetch that failed does not start it again at once.
            failures[failureKey]?.let { failedAt ->
                if (failedAt.elapsedNow() < retryAfter.toKotlinDuration()) {
                    return end(Outcome.SKIPPED, "it failed at an earlier fetch of this run, less than $retryAfter ago")
                }
            }
            if (begun.elapsedNow() >= budget.toKotlinDuration()) {
                return end(Outcome.SKIPPED, "the packages before it took more than $budget, the next attempt fetches it")
            }
            if (exists) fetchInto(bareRepo, pin) else fetchNew(base, bareRepo, pin)
            failures.remove(failureKey)
            return end(Outcome.FETCHED)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            if (!Thread.currentThread().isInterrupted) failures[failureKey] = TimeSource.Monotonic.markNow()
            return end(Outcome.FAILED, e.message ?: e.toString())
        } finally {
            lock.unlock()
        }
    }

    /** Fetches [pin] into the bare [repo], checks that its commit is there, and records its refs and URL. */
    private fun fetchInto(
        repo: Path,
        pin: Pin,
    ) {
        fetch.fetch(pin, repo)
        if (!hasCommit(repo, pin.revision)) throw IOException("fetched repository does not contain pinned commit ${pin.revision}")
        record(repo, pin)
    }

    /** Without the ref a clone of [repo] leaves the commit out, and without the URL no rule of `gitconfig` names it. */
    private fun record(
        repo: Path,
        pin: Pin,
    ) {
        updatePinRefs(repo, pin)
        recordUrl(repo, pin)
    }

    /** Fetches [pin] into a new repository in a staging folder, then moves it to [bareRepo]; a failure leaves nothing. */
    private fun fetchNew(
        base: Path,
        bareRepo: Path,
        pin: Pin,
    ) {
        val made = mutableListOf<Path>()
        val stageRoot = caught { staging() }.getOrElse { throw IOException("no temporary folder: ${it.message}", it) }
        try {
            makeFolders(base, bareRepo.parent, made)
            val stagedRepo = stageRoot.resolve(bareRepo.fileName.toString())
            // No template: a sample hook or an owner's template has no place in a mirror.
            val init = runLocalGit(stageRoot, listOf("init", "--bare", "--template=", "-q", stagedRepo.toString()))
            if (init.code != 0) throw IOException("git init --bare failed: ${init.firstLine()}")
            fetchInto(stagedRepo, pin)
            // Another `loop run` placed its own copy meanwhile, maybe at another commit: that one gets the pin too.
            if (!placeRepo(base, stagedRepo, bareRepo)) {
                if (isComplete(bareRepo, pin.revision)) record(bareRepo, pin) else fetchInto(bareRepo, pin)
            }
        } catch (e: Exception) {
            made.asReversed().forEach { runCatching { if (it.listDirectoryEntries().isEmpty()) Files.delete(it) } }
            throw e
        } finally {
            runCatching { deleteFolder(stageRoot) }
        }
    }

    /**
     * Moves [stagedRepo] into [bareRepo] under [base], falling back to copy + rename across filesystems. False when
     * another process placed a repository there first, which stays.
     */
    @OptIn(ExperimentalPathApi::class)
    private fun placeRepo(
        base: Path,
        stagedRepo: Path,
        bareRepo: Path,
    ): Boolean {
        checkNoLink(base, bareRepo.parent)
        if (Files.exists(bareRepo, LinkOption.NOFOLLOW_LINKS)) {
            if (isValidBareRepo(base, bareRepo)) return false
            throw IOException("$bareRepo already exists and is not a bare git repository")
        }
        try {
            try {
                Files.move(stagedRepo, bareRepo, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                val part = bareRepo.resolveSibling("${bareRepo.fileName}.loop-${UUID.randomUUID()}.part")
                try {
                    stagedRepo.copyToRecursively(part, followLinks = false, overwrite = false)
                    checkNoLink(base, bareRepo.parent)
                    Files.move(part, bareRepo, StandardCopyOption.ATOMIC_MOVE)
                } catch (e: Exception) {
                    runCatching { deleteFolder(part) }
                    throw e
                }
            }
        } catch (e: IOException) {
            // A rename onto a folder that is not empty fails: the other process won between the check and the move.
            if (isValidBareRepo(base, bareRepo)) return false
            throw e
        }
        checkNoLink(base, bareRepo)
        return true
    }

    /** Updates local refs inside [bareRepo] so SwiftPM can resolve by revision, version tag, or branch without network. */
    private fun updatePinRefs(
        bareRepo: Path,
        pin: Pin,
    ) {
        val pinBranch = "refs/heads/loop-pin-${pin.revision.take(12)}"
        updateRef(bareRepo, pinBranch, pin.revision)
        pin.version?.takeIf(::isSafeRefComponent)?.let { version ->
            updateRef(bareRepo, "refs/tags/$version", pin.revision)
            if (!version.startsWith("v")) {
                updateRef(bareRepo, "refs/tags/v$version", pin.revision)
            }
        }
        val headTarget =
            pin.branch
                ?.takeIf(::isSafeBranchRef)
                ?.let { branch ->
                    val ref = "refs/heads/$branch"
                    updateRef(bareRepo, ref, pin.revision)
                    ref
                } ?: pinBranch
        val head = runLocalGit(bareRepo, listOf("--git-dir", bareRepo.toString(), "symbolic-ref", "HEAD", headTarget))
        if (head.code != 0) throw IOException("git symbolic-ref HEAD failed: ${head.firstLine()}")
    }

    private fun updateRef(
        bareRepo: Path,
        ref: String,
        revision: String,
    ) {
        val result = runLocalGit(bareRepo, listOf("--git-dir", bareRepo.toString(), "update-ref", ref, revision))
        if (result.code != 0) throw IOException("git update-ref $ref failed: ${result.firstLine()}")
    }

    private fun hasCommit(
        bareRepo: Path,
        revision: String,
    ): Boolean = runLocalGit(bareRepo, listOf("--git-dir", bareRepo.toString(), "cat-file", "-e", "$revision^{commit}")).code == 0

    /**
     * Whether a ref of [bareRepo] reaches [revision]. Loop writes a ref only after a fetch that succeeded, so the commit has
     * its files; [hasCommit] alone also takes the commit a killed fetch left without them.
     */
    private fun isComplete(
        bareRepo: Path,
        revision: String,
    ): Boolean {
        val args = listOf("--git-dir", bareRepo.toString(), "for-each-ref", "--count=1", "--format=%(refname)", "--contains", revision)
        return runLocalGit(bareRepo, args).let { it.code == 0 && it.stdout.isNotBlank() }
    }

    /** Persists the pin's URL as pinned inside [bareRepo], its case and `.git` kept: `insteadOf` compares both exactly. */
    private fun recordUrl(
        bareRepo: Path,
        pin: Pin,
    ) {
        val file = bareRepo.resolve(URLS_FILE)
        val existing =
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                runCatching { Files.readAllLines(file, Charsets.UTF_8) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        val urls =
            (existing + pin.pinnedUrl)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
        if (urls == existing) return
        val content = urls.joinToString("\n", postfix = "\n")
        val tmp = bareRepo.resolve("$URLS_FILE.${UUID.randomUUID()}.tmp")
        try {
            writeNewFile(tmp, content)
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw e
        }
    }

    /**
     * Atomically writes `<base>/gitconfig` covering every mirrored bare repository under `<base>/github.com/`.
     * Keeping the union across all mirrored repositories lets multiple projects share [packagesDir] safely. A file lock
     * keeps two `loop run` processes apart, else the slower one could write a list without the repository of the other.
     */
    private fun writeGitConfig(base: Path): Path? {
        val lock = GITCONFIG_LOCKS.computeIfAbsent(base) { ReentrantLock() }
        lock.lockInterruptibly()
        try {
            checkNoLink(base, base)
            return FileChannel.open(base.resolve(LOCK_FILE), *LOCK_OPTIONS).use { channel ->
                channel.lock().use { writeGitConfigLocked(base) }
            }
        } finally {
            lock.unlock()
        }
    }

    private fun writeGitConfigLocked(base: Path): Path? {
        val hostDir = base.resolve(HOST)
        if (!Files.exists(hostDir, LinkOption.NOFOLLOW_LINKS)) return null
        checkNoLink(base, hostDir)
        val gitConfig = gitConfig(base)
        if (Files.isSymbolicLink(gitConfig)) {
            throw IOException("$gitConfig is a link, Loop reads or writes nothing through it")
        }

        val entries = mutableListOf<Pair<Path, List<String>>>()
        val owners =
            hostDir
                .listDirectoryEntries()
                .filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(it) }
                .sortedBy { it.name }
        for (ownerDir in owners) {
            val repos =
                ownerDir
                    .listDirectoryEntries()
                    .filter {
                        it.name.endsWith(GIT_SUFFIX) &&
                            Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) &&
                            !Files.isSymbolicLink(it) &&
                            Files.isRegularFile(it.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS)
                    }.sortedBy { it.name }
            for (repoDir in repos) {
                val repoName = repoDir.name.removeSuffix(GIT_SUFFIX)
                val fallbackUrl = "https://$HOST/${ownerDir.name}/$repoName$GIT_SUFFIX"
                val urlsFile = repoDir.resolve(URLS_FILE)
                val recorded =
                    if (Files.isRegularFile(urlsFile, LinkOption.NOFOLLOW_LINKS)) {
                        caught { Files.readAllLines(urlsFile, Charsets.UTF_8) }
                            .getOrDefault(emptyList())
                            .map { it.trim() }
                            .filter { parseGitHubUrl(it).isSuccess }
                    } else {
                        emptyList()
                    }
                val allUrls = (recorded + fallbackUrl).distinct().sorted()
                entries += repoDir.toRealPath() to allUrls
            }
        }
        if (entries.isEmpty()) return null

        val body =
            buildString {
                for ((realRepo, urls) in entries) {
                    append("[url \"file://")
                    append(escapeGitConfigSubsection(realRepo.toString()))
                    append("\"]\n")
                    for (url in urls) append("\tinsteadOf = $url\n")
                }
                // `insteadOf` matches a prefix, so the rule of `.../swift-nio` would also send `.../swift-nio-ssl` to
                // the copy of swift-nio. The longest match wins: one rule per next character keeps each longer name.
                for (url in entries.flatMap { it.second }.filterNot { it.endsWith(GIT_SUFFIX) }.distinct()) {
                    for (next in NAME_CHARS) append("[url \"$url$next\"]\n\tinsteadOf = $url$next\n")
                }
            }

        val tmp = base.resolve(".gitconfig.loop-${UUID.randomUUID()}.tmp")
        try {
            writeNewFile(tmp, body)
            Files.move(tmp, gitConfig, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw e
        }
        return gitConfig
    }

    private fun readResolvedPins(
        project: Path,
        baseRef: String,
        projectGit: WorkspaceGit,
    ): Resolved {
        val tree = caught { projectGit.run(project, "ls-tree", "-r", "-z", "--full-tree", baseRef) }
        val listed = tree.getOrNull()?.takeIf { it.code == 0 }
        if (listed == null) {
            val why = tree.fold({ it.firstLine() }, { it.message ?: it.toString() })
            return Resolved(emptyList(), listOf("cannot list the files of the base commit: $why"))
        }
        val blobs =
            listed.stdout
                .split('\u0000')
                .filter { it.isNotEmpty() }
                .mapNotNull { entry ->
                    val tab = entry.indexOf('\t')
                    if (tab <= 0) return@mapNotNull null
                    val meta = entry.substring(0, tab).split(' ')
                    if (meta.size != 3) return@mapNotNull null
                    val (mode, type, oid) = meta
                    val path = entry.substring(tab + 1)
                    val isRegularFile = mode == "100644" || mode == "100755"
                    val isResolved = path == RESOLVED_NAME || path.endsWith("/$RESOLVED_NAME")
                    if (isRegularFile && type == "blob" && isResolved && HEX_REVISION.matches(oid)) path to oid else null
                }.sortedBy { it.first }

        val pins = linkedSetOf<RawPin>()
        val problems = mutableListOf<String>()
        if (blobs.size > MAX_RESOLVED_FILES) {
            problems += "the base commit has ${blobs.size} $RESOLVED_NAME files, Loop reads the first $MAX_RESOLVED_FILES"
        }
        for ((path, oid) in blobs.take(MAX_RESOLVED_FILES)) {
            caught { readBlobBounded(project, oid, projectGit) }
                .mapCatching { parseResolvedJson(it) ?: throw IOException("it is not a $RESOLVED_NAME of version 1, 2 or 3") }
                .onSuccess { pins += it }
                .onFailure { problems += "cannot read $path: ${it.message ?: it}" }
        }
        return Resolved(pins.toList(), problems)
    }

    private fun readBlobBounded(
        project: Path,
        oid: String,
        projectGit: WorkspaceGit,
    ): String {
        var bytes = ByteArray(0)
        val code =
            projectGit.stream(project, listOf("cat-file", "blob", oid)) { input ->
                bytes = input.readNBytes(MAX_RESOLVED_BYTES + 1)
            }
        if (bytes.size > MAX_RESOLVED_BYTES) throw IOException("it is larger than $MAX_RESOLVED_BYTES bytes")
        if (code != 0) throw IOException("git cat-file exited with $code")
        return bytes.toString(Charsets.UTF_8)
    }

    private fun isValidBareRepo(
        base: Path,
        bareRepo: Path,
    ): Boolean =
        runCatching {
            checkNoLink(base, bareRepo)
            Files.isRegularFile(bareRepo.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS)
        }.getOrDefault(false)

    private fun runLocalGit(
        workingDir: Path,
        args: List<String>,
    ): GitHubPackageFetch.Result =
        GitHubPackageFetch.runBounded(
            listOf(localGit) + GitHubPackageFetch.LOCAL_GIT_FLAGS + args,
            workingDir,
            GitHubPackageFetch.minimalEnv(System.getenv()),
            LOCAL_GIT_TIMEOUT,
        )

    @OptIn(ExperimentalPathApi::class)
    private fun deleteFolder(folder: Path) {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return
        folder.deleteRecursively()
    }

    companion object {
        const val HOST = "github.com"
        const val TOOLS_DIR = ".loop-tools"
        const val PACKAGES_DIR = "packages"
        const val GITCONFIG_FILE = "gitconfig"
        const val RESOLVED_NAME = "Package.resolved"
        const val MAX_RESOLVED_BYTES = 1 * 1024 * 1024
        const val MAX_RESOLVED_FILES = 32
        const val RETRY_MINUTES = 15L

        /** After how long one [prepare] starts no new fetch, by default. */
        const val BUDGET_MINUTES = 10L

        private const val GIT_SUFFIX = ".git"
        private const val URLS_FILE = "loop-urls"
        private const val LOCK_FILE = ".gitconfig.lock"
        private const val MAX_SHOWN = 300
        private val LOCAL_GIT_TIMEOUT = Duration.ofSeconds(30)
        private val LOCK_OPTIONS = arrayOf<OpenOption>(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)

        /** The characters of a GitHub repository name. */
        private val NAME_CHARS = ('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('-', '_', '.')
        private val USER_INFO = Regex("://[^/\\s]*@")
        private val HEX_REVISION = Regex("^[0-9a-fA-F]{40}$|^[0-9a-fA-F]{64}$")
        private val GITHUB_SEGMENT = Regex("^[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?$")
        private val SAFE_VERSION = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$")
        private val REPO_LOCKS = ConcurrentHashMap<Path, ReentrantLock>()
        private val GITCONFIG_LOCKS = ConcurrentHashMap<Path, ReentrantLock>()
        private val NEW_FILE = arrayOf<OpenOption>(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)

        /** Default Loop-managed packages directory under the owner's [home]: `~/.loop-tools/packages`. */
        fun packagesDir(home: Path): Path = home.resolve(TOOLS_DIR).resolve(PACKAGES_DIR)

        /** Whether one of [a] and [b] is the other or holds it, links resolved. */
        private fun overlaps(
            a: Path,
            b: Path,
        ): Boolean = real(a).let { x -> real(b).let { y -> x.startsWith(y) || y.startsWith(x) } }

        /** [path] with the links of its longest existing part resolved. */
        private fun real(path: Path): Path {
            val full = path.toAbsolutePath().normalize()
            val existing = generateSequence(full) { it.parent }.firstOrNull { Files.exists(it) } ?: return full
            return runCatching { existing.toRealPath() }.getOrDefault(existing).resolve(existing.relativize(full)).normalize()
        }

        /** As [runCatching], but an interrupt goes through, so a cancelled attempt stops here and not after its last pin. */
        private inline fun <T> caught(block: () -> T): Result<T> = runCatching(block).onFailure { if (it is InterruptedException) throw it }

        /** Generated gitconfig file inside [packagesDir]: `<packagesDir>/gitconfig`. */
        fun gitConfig(packagesDir: Path): Path = packagesDir.resolve(GITCONFIG_FILE)

        /** Bare repository path for [pin] under [packagesDir], or null if it escapes [packagesDir]. */
        fun bareRepoPath(
            packagesDir: Path,
            pin: Pin,
        ): Path? {
            val base = packagesDir.normalize()
            val path =
                base
                    .resolve(HOST)
                    .resolve(pin.normalizedOwner)
                    .resolve("${pin.normalizedRepo}$GIT_SUFFIX")
                    .normalize()
            return path.takeIf { it.startsWith(base.resolve(HOST)) && it.parent != base.resolve(HOST) }
        }

        /** Replaces control characters with spaces for safe logging and events. */
        fun printable(text: String): String = text.map { if (it.isISOControl()) ' ' else it }.joinToString("")

        /** [text] for an event or a log line: no control character, no user info of a URL, which may be a token, and not long. */
        private fun shown(text: String): String = printable(text).replace(USER_INFO, "://***@").take(MAX_SHOWN)

        /** Parses a `Package.resolved` JSON payload (versions 1, 2, and 3) into [RawPin] entries, null when it is none. */
        fun parseResolvedJson(text: String): List<RawPin>? {
            val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            val v2Pins = root["pins"] as? JsonArray
            val v1Pins = (root["object"] as? JsonObject)?.get("pins") as? JsonArray
            val array = v2Pins ?: v1Pins ?: return null
            return array.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val kind = obj.string("kind")
                if (kind != null && kind != "remoteSourceControl") return@mapNotNull null
                val location = obj.string("location") ?: obj.string("repositoryURL") ?: return@mapNotNull null
                val state = obj["state"] as? JsonObject ?: return@mapNotNull null
                val revision = state.string("revision") ?: return@mapNotNull null
                RawPin(
                    location = location,
                    revision = revision,
                    version = state.string("version"),
                    branch = state.string("branch"),
                )
            }
        }

        /**
         * Validates [location] and [revision] strictly for mirroring from `https://github.com/<owner>/<repo>`.
         * Refuses non-https schemes, other hosts, user info, explicit ports, queries, fragments, non-ASCII,
         * percent-encoding, and path traversal.
         */
        fun parsePin(
            location: String,
            revision: String,
            version: String? = null,
            branch: String? = null,
        ): Result<Pin> {
            val trimmedRev = revision.trim()
            if (!HEX_REVISION.matches(trimmedRev)) {
                return Result.failure(IllegalArgumentException("revision \"$revision\" is not a 40- or 64-character hex SHA"))
            }
            return parseGitHubUrl(location).map { (owner, repo) ->
                Pin(
                    owner = owner,
                    repo = repo,
                    revision = trimmedRev.lowercase(),
                    version = version?.trim()?.takeIf { it.isNotEmpty() },
                    branch = branch?.trim()?.takeIf { it.isNotEmpty() },
                    location = location.trim(),
                )
            }
        }

        internal fun parseGitHubUrl(location: String): Result<Pair<String, String>> {
            val trimmed = location.trim()
            if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it.code > 0x7e }) {
                return Result.failure(IllegalArgumentException("Loop mirrors only plain ASCII https://$HOST URLs"))
            }
            val uri =
                runCatching { URI(trimmed) }.getOrNull()
                    ?: return Result.failure(IllegalArgumentException("invalid URL: $trimmed"))
            if (uri.toASCIIString() != trimmed) {
                return Result.failure(IllegalArgumentException("Loop mirrors only plain ASCII https://$HOST URLs"))
            }
            if (uri.scheme != "https") {
                return Result.failure(IllegalArgumentException("Loop mirrors only https URLs of $HOST, not ${uri.scheme ?: "schemeless"}"))
            }
            if (uri.host != HOST) {
                return Result.failure(IllegalArgumentException("Loop mirrors only $HOST URLs, not ${uri.host ?: "unknown host"}"))
            }
            if (uri.rawUserInfo != null) {
                return Result.failure(IllegalArgumentException("Loop refuses URLs with user info"))
            }
            if (uri.port != -1) {
                return Result.failure(IllegalArgumentException("Loop refuses URLs with an explicit port"))
            }
            if (uri.rawQuery != null || uri.rawFragment != null) {
                return Result.failure(IllegalArgumentException("Loop refuses URLs with a query or fragment"))
            }
            val rawPath = uri.rawPath.orEmpty()
            if ('%' in rawPath || !rawPath.startsWith("/")) {
                return Result.failure(IllegalArgumentException("Loop refuses encoded or malformed path in $trimmed"))
            }
            val segments = rawPath.removePrefix("/").split("/")
            if (segments.size != 2) {
                return Result.failure(IllegalArgumentException("Loop expects https://$HOST/<owner>/<repo>, got $trimmed"))
            }
            val owner = segments[0]
            val repo = segments[1].removeSuffix(GIT_SUFFIX)
            if (!isSafeSegment(owner) || !isSafeSegment(repo) || repo.endsWith(GIT_SUFFIX)) {
                return Result.failure(IllegalArgumentException("Loop refuses owner or repository name in $trimmed"))
            }
            return Result.success(owner to repo)
        }

        private fun isSafeSegment(segment: String): Boolean =
            segment.isNotEmpty() &&
                segment != "." &&
                segment != ".." &&
                ".." !in segment &&
                !segment.endsWith(".") &&
                GITHUB_SEGMENT.matches(segment)

        private fun isSafeRefComponent(value: String): Boolean =
            SAFE_VERSION.matches(value) && ".." !in value && !value.endsWith(".") && !value.endsWith(".lock")

        private fun isSafeBranchRef(value: String): Boolean {
            if (value.isEmpty() || value.startsWith("-") || value.startsWith("/") || value.endsWith("/")) return false
            if ("//" in value || ".." in value || "@{" in value || value.endsWith(".") || value.endsWith(".lock")) return false
            return value.all { ch ->
                ch.code in 0x21..0x7e && ch !in "~^:?*[\\"
            } &&
                value.split('/').all { part -> part.isNotEmpty() && !part.startsWith(".") && !part.endsWith(".lock") }
        }

        private fun escapeGitConfigSubsection(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

        private fun writeNewFile(
            file: Path,
            text: String,
        ) {
            Files.newByteChannel(file, *NEW_FILE).use { channel ->
                val bytes = ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8))
                while (bytes.hasRemaining()) channel.write(bytes)
            }
        }

        private fun checkNoLink(
            base: Path,
            folder: Path,
        ) {
            var current = base
            val parts =
                if (base == folder) {
                    listOf(Path.of(""))
                } else {
                    listOf(Path.of("")) + base.relativize(folder).toList()
                }
            for (name in parts) {
                current = current.resolve(name)
                val found =
                    try {
                        Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    } catch (e: NoSuchFileException) {
                        throw IOException("$current is missing", e)
                    }
                if (found.isSymbolicLink) throw IOException("$current is a link, Loop reads or writes nothing through it")
                if (!found.isDirectory) throw IOException("$current is not a folder")
            }
        }

        private fun makeFolders(
            base: Path,
            folder: Path,
            made: MutableList<Path>,
        ) {
            base.parent?.let { Files.createDirectories(it) }
            var current: Path = base.parent ?: throw IOException("packages directory is the root folder")
            val parts =
                if (base == folder) {
                    listOf(base.fileName)
                } else {
                    listOf(base.fileName) + base.relativize(folder).toList()
                }
            for (name in parts) {
                current = current.resolve(name)
                if (Files.isSymbolicLink(current)) throw IOException("$current is a link, Loop reads or writes nothing through it")
                if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.createDirectory(current)
                        made.add(current)
                    } catch (_: FileAlreadyExistsException) {
                        // Created concurrently by another attempt; verified below.
                    }
                }
            }
            checkNoLink(base, folder)
        }
    }
}
