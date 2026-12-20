package loop.core.workspace

import loop.core.sandbox.SandboxConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.net.URI
import java.nio.ByteBuffer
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
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.toKotlinDuration

/**
 * Loop-551: the Gradle distribution a workspace's wrapper names, fetched on the host into the sandbox's own Gradle home
 * before any sandboxed process needs it. Under the sandbox the wrapper cannot download it: `services.gradle.org`
 * redirects to GitHub hosts the allow list leaves out on purpose. Loop puts the zip where the wrapper looks for it,
 * `<home>/wrapper/dists/<name>/<hash>/<name>.zip`, and the wrapper then checks and unzips it itself, with no network.
 *
 * Only an `https` URL of [HOST] is fetched, in plain ASCII, with no port but 443, no user info, query or fragment, its
 * redirects followed on the host. The zip is checked against `distributionSha256Sum`, else against `<url>.sha256` of
 * [HOST], read in memory. A failure deletes what Loop wrote and never throws: the wrapper then tries itself. One fetch
 * serves every attempt: a lock per zip in this process, and the zip moved into place atomically across processes.
 *
 * The workspace and the Gradle home are both writable by the sandbox, so what they hold is the agent's (reviews of
 * #559). The store paths of the properties must stay inside the Gradle home, and no name between the home and the zip,
 * the home included, may be a link. Loop downloads and checks the zip in a new temporary folder of its own, which no
 * sandboxed process writes ([staging]), so nothing of the fetch is in the Gradle home until the checked zip is moved
 * there with one `rename`, which replaces a link at the zip's name and does not follow it. Only when the two folders are
 * on different file systems does Loop copy the zip to a part file beside it, made with `CREATE_NEW` and no link
 * followed, then rename it. After the move Loop checks that the zip at the wrapper's path is the file it moved: a folder
 * swapped for a link at that instant fails the fetch. A fetch that failed is not tried again for [retryAfter], and one
 * whose SHA-256 did not match not again with the same sum, by the same instance, one per run of Loop.
 */
class GradleDistributions(
    private val download: Download = HttpDownload(),
    private val retryAfter: Duration = Duration.ofMinutes(RETRY_MINUTES),
    /** The random part of a part file's name; tests fix it to plant a link there. */
    private val partId: () -> String = { UUID.randomUUID().toString() },
    /** A new folder no sandboxed process writes, for the download; Loop deletes it after the fetch. */
    private val staging: () -> Path = { createTempDirectory("loop-gradle-distribution") },
    /** Renames a file atomically; tests make it refuse, as across file systems. */
    private val atomicMove: (from: Path, to: Path) -> Unit = { from, to -> Files.move(from, to, StandardCopyOption.ATOMIC_MOVE) },
) {
    /** Downloads [uri] into [to], following redirects; throws an [IOException] that says why when it cannot. */
    fun interface Download {
        fun get(
            uri: URI,
            to: OutputStream,
        )
    }

    /** How a fetch ended. */
    enum class Outcome(
        val value: String,
    ) {
        /** The zip is at the wrapper's path. */
        FETCHED("fetched"),

        /** Not fetched, left to the wrapper. */
        SKIPPED("skipped"),

        /** Tried and failed, nothing left: the wrapper tries itself. */
        FAILED("failed"),
    }

    /** One fetch of [url], with no control character: its [outcome], why when not fetched, and how long it took. */
    data class Fetch(
        val url: String,
        val outcome: Outcome,
        val reason: String?,
        val durationMs: Long,
    )

    /** A fetch that failed: the sum the properties gave (empty for the published one), whether the sum did not match, when. */
    private data class Failure(
        val sum: String,
        val mismatch: Boolean,
        val at: TimeMark,
    )

    /** The zips whose last fetch failed. */
    private val failures = ConcurrentHashMap<Path, Failure>()

    /**
     * Puts the distribution of [workspace]'s wrapper in [gradleHome] when it is not there yet. Null when there is
     * nothing to do: no wrapper properties, no `distributionUrl`, or the distribution already in place. [allowed] says
     * whether `sandbox.network.allow` covers a host at a port: Loop fetches only from a host the owner allowed. Throws
     * only an [InterruptedException], when interrupted while another attempt fetches the same zip.
     */
    fun prepare(
        workspace: Path,
        gradleHome: Path,
        allowed: (host: String, port: Int) -> Boolean = { _, _ -> true },
    ): Fetch? {
        val started = TimeSource.Monotonic.markNow()
        val properties = readProperties(workspace) ?: return null
        val url = properties.getProperty(DISTRIBUTION_URL)?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        fun end(
            outcome: Outcome,
            reason: String? = null,
        ) = Fetch(printable(url), outcome, reason?.let(::printable), started.elapsedNow().inWholeMilliseconds)

        val bases = listOf(ZIP_STORE_BASE, DISTRIBUTION_BASE).map { properties.getProperty(it)?.trim() ?: GRADLE_USER_HOME }
        if (bases.any { it != GRADLE_USER_HOME }) return end(Outcome.SKIPPED, "the wrapper keeps it outside its Gradle home")
        if (!gradleHome.isAbsolute) return end(Outcome.SKIPPED, "the Gradle home $gradleHome of sandbox.env is not an absolute path")
        val home = gradleHome.normalize()
        if (home.parent == null) return end(Outcome.SKIPPED, "the Gradle home of sandbox.env is the root folder")
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || !fetchable(uri)) {
            return end(Outcome.SKIPPED, "Loop fetches only an https URL of $HOST, with no port, user info, query or fragment")
        }
        // The wrapper hashes the URL's ASCII form: for a URL in plain ASCII, it is the string as written too.
        if (uri.toASCIIString() != url) return end(Outcome.SKIPPED, "Loop fetches only a URL written in plain ASCII")
        if (!allowed(HOST, HTTPS_PORT)) return end(Outcome.SKIPPED, "$HOST is not on sandbox.network.allow")
        val zip = zipPath(home, url, properties.getProperty(ZIP_STORE_PATH)?.trim() ?: DISTS)
        val dist = zipPath(home, url, properties.getProperty(DISTRIBUTION_PATH)?.trim() ?: DISTS)
        if (zip == null || dist == null) return end(Outcome.SKIPPED, "a store path of the wrapper properties leaves the Gradle home")
        if (present(home, zip, dist)) return null
        val configured =
            properties
                .getProperty(SHA256)
                ?.trim()
                ?.lowercase()
                ?.takeIf { it.isNotEmpty() }
        failures[zip]?.let { failure ->
            if (failure.mismatch && failure.sum == configured.orEmpty()) {
                return end(Outcome.SKIPPED, "its SHA-256 did not match at an earlier fetch of this run")
            }
            if (!failure.mismatch && failure.at.elapsedNow() < retryAfter.toKotlinDuration()) {
                return end(Outcome.SKIPPED, "it failed at an earlier fetch of this run, less than $retryAfter ago")
            }
        }
        val lock = LOCKS.computeIfAbsent(zip) { ReentrantLock() }
        lock.lockInterruptibly()
        try {
            if (present(home, zip, dist)) return null
            val made = mutableListOf<Path>()
            val folder = runCatching { staging() }.getOrElse { return end(Outcome.FAILED, "no temporary folder: ${it.message}") }
            try {
                // Checked before the download too, so a link planted in the way costs no download.
                makeFolders(home, zip.parent, made)
                val staged = fetch(uri, folder, zip.fileName.toString(), configured, zip)
                place(home, staged, zip, made)
                failures.remove(zip)
                return end(Outcome.FETCHED)
            } catch (e: Exception) {
                made.asReversed().forEach { runCatching { if (it.listDirectoryEntries().isEmpty()) Files.delete(it) } }
                if (!Thread.currentThread().isInterrupted) {
                    failures[zip] = Failure(configured.orEmpty(), e is Mismatch, TimeSource.Monotonic.markNow())
                }
                return end(Outcome.FAILED, e.message ?: e.toString())
            } finally {
                runCatching { deleteFolder(folder) }
            }
        } finally {
            lock.unlock()
        }
    }

    /** Downloads [uri] into [folder] as [name], checks its SHA-256, and gives the file. */
    private fun fetch(
        uri: URI,
        folder: Path,
        name: String,
        configured: String?,
        zip: Path,
    ): Path {
        val expected = configured ?: published(uri)
        val staged = folder.resolve(name)
        val digest = MessageDigest.getInstance("SHA-256")
        val options = arrayOf<OpenOption>(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        DigestOutputStream(Files.newOutputStream(staged, *options), digest).use { out -> download.get(uri, out) }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != expected) throw Mismatch("the SHA-256 of ${zip.fileName} is $actual, not $expected")
        return staged
    }

    /**
     * Moves the checked [staged] zip to [zip] under [home]: makes the folders, none a link ([made] lists the new ones),
     * sweeps the part files of killed fetches, renames, and checks that the zip at the wrapper's path is the file moved.
     */
    private fun place(
        home: Path,
        staged: Path,
        zip: Path,
        made: MutableList<Path>,
    ) {
        makeFolders(home, zip.parent, made)
        sweep(zip)
        val key =
            try {
                fileKey(staged).also { atomicMove(staged, zip) }
            } catch (_: AtomicMoveNotSupportedException) {
                // Another file system: a copy beside the zip, made new so no link at its name is followed, then a rename.
                val part = zip.resolveSibling("${zip.fileName}$PART_INFIX${partId()}$PART_SUFFIX")
                try {
                    Files.copy(staged, part)
                    fileKey(part).also {
                        checkNoLink(home, zip.parent)
                        Files.move(part, zip, StandardCopyOption.ATOMIC_MOVE)
                    }
                } catch (e: Exception) {
                    // A name that already existed is not Loop's: it may be a link the sandbox planted, left as it is.
                    if (e !is FileAlreadyExistsException) runCatching { Files.deleteIfExists(part) }
                    throw e
                }
            }
        val placed = entry(home, zip)
        if (placed?.isRegularFile != true || key != null && placed.fileKey() != key) {
            throw IOException("${zip.fileName} is not at the wrapper's path after the move: a folder of it moved meanwhile")
        }
    }

    private fun fileKey(file: Path): Any? = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()

    /** Deletes the staging [folder] and what it holds, links not followed; nothing to do when it is not there. */
    @OptIn(ExperimentalPathApi::class)
    private fun deleteFolder(folder: Path) {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return
        folder.deleteRecursively()
    }

    /** The SHA-256 [HOST] publishes beside [uri], read in memory. */
    private fun published(uri: URI): String {
        val sums = URI(uri.scheme, uri.authority, "${uri.path}.sha256", null, null)
        val out = Capped(MAX_SUM_BYTES)
        download.get(sums, out)
        return out
            .toString(Charsets.UTF_8)
            .trim()
            .substringBefore(' ')
            .lowercase()
            .takeIf { it.matches(HEX_64) } ?: throw IOException("$sums holds no SHA-256")
    }

    /** A sum that did not match. */
    private class Mismatch(
        message: String,
    ) : IOException(message)

    /** A buffer that refuses more than [limit] bytes. */
    private class Capped(
        private val limit: Int,
    ) : ByteArrayOutputStream() {
        override fun write(b: Int) {
            if (size() + 1 > limit) throw IOException("the published sum is larger than $limit bytes")
            super.write(b)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            if (size() + len > limit) throw IOException("the published sum is larger than $limit bytes")
            super.write(b, off, len)
        }
    }

    companion object {
        /** The one host Loop fetches a distribution from. */
        const val HOST = "services.gradle.org"

        /** The variable of `sandbox.env` that gives the sandbox a Gradle home of its own. */
        const val GRADLE_USER_HOME_VARIABLE = "GRADLE_USER_HOME"

        /** How old a part file of another fetch must be to count as left by a killed one: above [HttpDownload]'s deadline. */
        val STALE_PART: Duration = Duration.ofMinutes(30)

        /** The largest `gradle-wrapper.properties` Loop reads. */
        const val MAX_PROPERTIES_BYTES = 64 * 1024

        /** How long a failed fetch is not tried again, by default. */
        const val RETRY_MINUTES = 15L

        private const val PROPERTIES = "gradle/wrapper/gradle-wrapper.properties"
        private const val DISTRIBUTION_URL = "distributionUrl"
        private const val SHA256 = "distributionSha256Sum"
        private const val ZIP_STORE_BASE = "zipStoreBase"
        private const val ZIP_STORE_PATH = "zipStorePath"
        private const val DISTRIBUTION_BASE = "distributionBase"
        private const val DISTRIBUTION_PATH = "distributionPath"
        private const val GRADLE_USER_HOME = "GRADLE_USER_HOME"
        private const val DISTS = "wrapper/dists"
        private const val ZIP = ".zip"
        private const val PART_INFIX = ".loop-"
        private const val PART_SUFFIX = ".part"
        private const val HTTPS_PORT = 443
        private const val BASE_36 = 36
        private const val MAX_SUM_BYTES = 4 * 1024
        private val HEX_64 = Regex("^[0-9a-f]{64}$")

        /** A zip name the wrapper and Loop agree on: no folder, no dot name, no character a path would read. */
        private val ZIP_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*\\.zip$")

        /** A lock per zip path, so attempts of this process fetch a distribution once; a waiting attempt can be interrupted. */
        private val LOCKS = ConcurrentHashMap<Path, ReentrantLock>()

        /**
         * The Gradle home of the sandbox's own, the `GRADLE_USER_HOME` of `sandbox.env` under a sandbox kind, as written
         * (`~/` already resolved). Null otherwise: Loop never writes the owner's `~/.gradle`. [prepare] refuses a relative
         * one, which would put the home in the workspace.
         */
        fun gradleHome(sandbox: SandboxConfig?): Path? {
            if (sandbox == null || sandbox.none) return null
            val value = sandbox.env[GRADLE_USER_HOME_VARIABLE]?.takeIf { it.isNotBlank() } ?: return null
            return runCatching { Path.of(value) }.getOrNull()
        }

        /**
         * The wrapper's hash of [url], as Gradle's `PathAssembler`: the MD5 of the string, a positive number in base 36.
         * The wrapper hashes the ASCII form of the URL with no user info; [prepare] fetches only a URL equal to that form.
         */
        fun hash(url: String): String = BigInteger(1, MessageDigest.getInstance("MD5").digest(url.toByteArray())).toString(BASE_36)

        /**
         * Where the wrapper looks for the zip of [url] under [home]: `<home>/<dists>/<name>/<hash>/<name>.zip`, the name
         * the last segment of the URL's path, as `PathAssembler` takes it. Null when [url] has a query or a fragment or no
         * plain zip name, or when [dists] is absolute or leaves [home].
         */
        fun zipPath(
            home: Path,
            url: String,
            dists: String = DISTS,
        ): Path? {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            if (uri.rawQuery != null || uri.rawFragment != null) return null
            val zip = uri.path?.substringAfterLast('/')?.takeIf { it.matches(ZIP_NAME) } ?: return null
            val base = home.normalize()
            val store = runCatching { Path.of(dists) }.getOrNull()?.takeIf { !it.isAbsolute } ?: return null
            val path =
                base
                    .resolve(store)
                    .resolve(zip.removeSuffix(ZIP))
                    .resolve(hash(uri.toASCIIString()))
                    .resolve(zip)
                    .normalize()
            return path.takeIf { it.startsWith(base) && it.parent != base }
        }

        /** [text] with each control character, a line break included, replaced by a space, for an event or a log line. */
        fun printable(text: String): String = text.map { if (it.isISOControl()) ' ' else it }.joinToString("")

        private fun fetchable(uri: URI): Boolean =
            uri.scheme == "https" &&
                uri.host == HOST &&
                uri.rawUserInfo == null &&
                uri.port == -1 &&
                uri.rawQuery == null &&
                uri.rawFragment == null &&
                uri.path.orEmpty().endsWith(ZIP)

        /** True when the wrapper finds the distribution: its zip, or the `.ok` marker of the unzipped one. */
        private fun present(
            home: Path,
            zip: Path,
            dist: Path,
        ): Boolean =
            entry(home, zip)?.isRegularFile == true ||
                entry(home, dist.resolveSibling("${dist.fileName}.ok")) != null

        /** The attributes of [file] under [base], none of the names from [base] on a link; null otherwise or when missing. */
        private fun entry(
            base: Path,
            file: Path,
        ): BasicFileAttributes? =
            runCatching {
                checkNoLink(base, file.parent)
                Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull()

        /** Throws unless [base] and each folder from it down to [folder] is a folder, not a link. */
        private fun checkNoLink(
            base: Path,
            folder: Path,
        ) {
            var current = base
            for (name in listOf(Path.of("")) + base.relativize(folder).toList()) {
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

        /** The wrapper properties of [workspace], with no link from the workspace on and at most [MAX_PROPERTIES_BYTES]. */
        private fun readProperties(workspace: Path): Properties? =
            runCatching {
                val file = workspace.resolve(PROPERTIES)
                val found = entry(workspace, file)
                if (found == null || !found.isRegularFile || found.size() > MAX_PROPERTIES_BYTES) return null
                val bytes =
                    Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                        val buffer = ByteBuffer.allocate(MAX_PROPERTIES_BYTES + 1)
                        var read = 0
                        while (buffer.hasRemaining() && read >= 0) read = channel.read(buffer)
                        if (!buffer.hasRemaining()) return null
                        buffer.array().copyOf(buffer.position())
                    }
                Properties().apply { load(ByteArrayInputStream(bytes)) }
            }.getOrNull()

        /**
         * Makes [folder] under [home] one folder at a time, the home first, refusing a link or a file on the way, so no
         * folder is made through a link the sandbox planted. [made] gets the folders made, the outermost first.
         */
        private fun makeFolders(
            home: Path,
            folder: Path,
            made: MutableList<Path>,
        ) {
            home.parent?.let { Files.createDirectories(it) }
            var current: Path = home.parent ?: throw IOException("the Gradle home is the root folder")
            for (name in listOf(home.fileName) + home.relativize(folder).toList()) {
                current = current.resolve(name)
                if (Files.isSymbolicLink(current)) throw IOException("$current is a link, Loop reads or writes nothing through it")
                if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.createDirectory(current)
                        made.add(current)
                    } catch (_: FileAlreadyExistsException) {
                        // Made meanwhile by another process; checked below.
                    }
                }
            }
            checkNoLink(home, folder)
        }

        /** Deletes the part files beside [zip] that a killed fetch left: older than [STALE_PART]. */
        private fun sweep(zip: Path) {
            val prefix = "${zip.fileName}$PART_INFIX"
            val before = Instant.now().minus(STALE_PART)
            runCatching { zip.parent.listDirectoryEntries() }.getOrDefault(emptyList()).forEach { file ->
                runCatching {
                    val found = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (file.name.startsWith(prefix) &&
                        file.name.endsWith(PART_SUFFIX) &&
                        found.isRegularFile &&
                        found.lastModifiedTime().toInstant().isBefore(before)
                    ) {
                        Files.deleteIfExists(file)
                    }
                }
            }
        }
    }
}
