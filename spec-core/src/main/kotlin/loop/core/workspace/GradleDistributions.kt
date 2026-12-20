package loop.core.workspace

import loop.core.sandbox.SandboxConfig
import java.io.IOException
import java.math.BigInteger
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.inputStream
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.time.TimeSource

/**
 * Loop-551: the Gradle distribution a workspace's wrapper names, fetched on the host into the sandbox's own Gradle home
 * before any sandboxed process needs it. Under the sandbox the wrapper cannot download it: `services.gradle.org`
 * redirects to GitHub hosts the allow list leaves out on purpose. Loop puts the zip where the wrapper looks for it,
 * `<home>/wrapper/dists/<name>/<hash>/<name>.zip`, and the wrapper then checks and unzips it itself, with no network.
 *
 * Only an `https` URL of [HOST] is fetched, with no port but 443, no user info, query or fragment, its redirects followed
 * on the host. The zip is checked against `distributionSha256Sum`, else against `<url>.sha256` of [HOST]. A failure
 * deletes what Loop wrote and never throws: the wrapper then tries itself. One fetch serves every attempt: a lock per zip
 * in this process, and a part file moved into place atomically across processes.
 *
 * The workspace and the Gradle home are both writable by the sandbox, so what they hold is the agent's: the store paths
 * of the properties must stay inside the Gradle home, and no folder between the home and the zip may be a link
 * (review of #559). A zip whose SHA-256 did not match is not fetched again by the same instance, one per run of Loop.
 */
class GradleDistributions(
    private val download: Download = HttpDownload(),
) {
    /** Downloads [uri] into [to], following redirects; throws an [IOException] that says why when it cannot. */
    fun interface Download {
        fun get(
            uri: URI,
            to: Path,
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

    /** The zips whose SHA-256 did not match, with the sum the properties gave (empty for the published one). */
    private val mismatched = ConcurrentHashMap<Path, String>()

    /**
     * Puts the distribution of [workspace]'s wrapper in [gradleHome] when it is not there yet. Null when there is
     * nothing to do: no wrapper properties, no `distributionUrl`, or the distribution already in place. [allowed] says
     * whether `sandbox.network.allow` covers a host at a port: Loop fetches only from a host the owner allowed.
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
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || !fetchable(uri)) {
            return end(Outcome.SKIPPED, "Loop fetches only an https URL of $HOST, with no port, user info, query or fragment")
        }
        if (!allowed(HOST, HTTPS_PORT)) return end(Outcome.SKIPPED, "$HOST is not on sandbox.network.allow")
        val zip = zipPath(gradleHome, url, properties.getProperty(ZIP_STORE_PATH)?.trim() ?: DISTS)
        val dist = zipPath(gradleHome, url, properties.getProperty(DISTRIBUTION_PATH)?.trim() ?: DISTS)
        if (zip == null || dist == null) return end(Outcome.SKIPPED, "a store path of the wrapper properties leaves the Gradle home")
        if (present(zip, dist)) return null
        val configured =
            properties
                .getProperty(SHA256)
                ?.trim()
                ?.lowercase()
                ?.takeIf { it.isNotEmpty() }
        if (mismatched[zip] == configured.orEmpty()) {
            return end(Outcome.SKIPPED, "its SHA-256 did not match at an earlier fetch of this run")
        }
        return synchronized(LOCKS.computeIfAbsent(zip) { Any() }) {
            if (present(zip, dist)) return@synchronized null
            val made = missingFolders(zip.parent)
            val part = zip.resolveSibling("${zip.fileName}$PART_INFIX${UUID.randomUUID()}$PART_SUFFIX")
            try {
                makeFolders(gradleHome, zip.parent)
                sweep(zip)
                val expected = configured ?: published(uri, part)
                confine(gradleHome, zip.parent)
                download.get(uri, part)
                val actual = sha256(part)
                if (actual != expected) {
                    mismatched[zip] = configured.orEmpty()
                    throw IOException("its SHA-256 is $actual, not $expected")
                }
                confine(gradleHome, zip.parent)
                Files.move(part, zip, StandardCopyOption.ATOMIC_MOVE)
                end(Outcome.FETCHED)
            } catch (e: Exception) {
                part.deleteIfExists()
                made.forEach { folder ->
                    runCatching {
                        if (folder.isDirectory(LinkOption.NOFOLLOW_LINKS) && folder.listDirectoryEntries().isEmpty()) Files.delete(folder)
                    }
                }
                end(Outcome.FAILED, e.message ?: e.toString())
            }
        }
    }

    /** The SHA-256 [HOST] publishes beside [uri], read through [scratch], which it deletes. */
    private fun published(
        uri: URI,
        scratch: Path,
    ): String {
        val sums = URI(uri.scheme, uri.authority, "${uri.path}.sha256", null, null)
        return try {
            download.get(sums, scratch)
            scratch
                .readText()
                .trim()
                .substringBefore(' ')
                .lowercase()
                .takeIf { it.matches(HEX_64) } ?: throw IOException("$sums holds no SHA-256")
        } finally {
            scratch.deleteIfExists()
        }
    }

    companion object {
        /** The one host Loop fetches a distribution from. */
        const val HOST = "services.gradle.org"

        /** The variable of `sandbox.env` that gives the sandbox a Gradle home of its own. */
        const val GRADLE_USER_HOME_VARIABLE = "GRADLE_USER_HOME"

        /** How old a part file of another fetch must be to count as left by a killed one: above [HttpDownload]'s deadline. */
        val STALE_PART: Duration = Duration.ofMinutes(30)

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
        private val HEX_64 = Regex("^[0-9a-f]{64}$")

        /** A zip name the wrapper and Loop agree on: no folder, no dot name, no character a path would read. */
        private val ZIP_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*\\.zip$")

        /** A lock per zip path, so attempts of this process fetch a distribution once. */
        private val LOCKS = ConcurrentHashMap<Path, Any>()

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

        /** The wrapper's hash of [url], as Gradle's `PathAssembler`: the MD5 of the string, a positive number in base 36. */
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
            return path.takeIf { it.startsWith(base) && it != base }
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
            zip: Path,
            dist: Path,
        ): Boolean =
            zip.isRegularFile(LinkOption.NOFOLLOW_LINKS) ||
                dist.resolveSibling("${dist.fileName}.ok").exists(LinkOption.NOFOLLOW_LINKS)

        private fun readProperties(workspace: Path): Properties? {
            val file = workspace.resolve(PROPERTIES).takeIf { it.isRegularFile() } ?: return null
            return runCatching { file.inputStream().use { input -> Properties().apply { load(input) } } }.getOrNull()
        }

        /** [folder] and its parents that do not exist yet, the deepest first. */
        private fun missingFolders(folder: Path): List<Path> =
            generateSequence(folder) { it.parent }.takeWhile { !it.exists(LinkOption.NOFOLLOW_LINKS) }.toList()

        /**
         * Makes [folder] under [home] one folder at a time, refusing a link or a file on the way, so no folder is made
         * through a link the sandbox planted; then [confine]s it.
         */
        private fun makeFolders(
            home: Path,
            folder: Path,
        ) {
            Files.createDirectories(home)
            var current = home
            for (segment in home.relativize(folder)) {
                current = current.resolve(segment)
                when {
                    Files.isSymbolicLink(current) -> throw IOException("$current is a link, Loop writes no zip through it")
                    !current.exists(LinkOption.NOFOLLOW_LINKS) -> Files.createDirectory(current)
                    !current.isDirectory(LinkOption.NOFOLLOW_LINKS) -> throw IOException("$current is not a folder")
                }
            }
            confine(home, folder)
        }

        /** Throws unless the real path of [folder] is inside the real path of [home]: no link leads it elsewhere. */
        private fun confine(
            home: Path,
            folder: Path,
        ) {
            val real = folder.toRealPath()
            if (!real.startsWith(home.toRealPath())) throw IOException("$folder leads to $real, outside the Gradle home")
        }

        /** Deletes the part files beside [zip] that a killed fetch left: older than [STALE_PART]. */
        private fun sweep(zip: Path) {
            val prefix = "${zip.fileName}$PART_INFIX"
            val before = Instant.now().minus(STALE_PART)
            runCatching { zip.parent.listDirectoryEntries() }.getOrDefault(emptyList()).forEach { file ->
                runCatching {
                    if (file.name.startsWith(prefix) &&
                        file.name.endsWith(PART_SUFFIX) &&
                        file.isRegularFile(LinkOption.NOFOLLOW_LINKS) &&
                        file.getLastModifiedTime(LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(before)
                    ) {
                        file.deleteIfExists()
                    }
                }
            }
        }

        private fun sha256(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream(LinkOption.NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private const val BUFFER = 64 * 1024
    }
}
