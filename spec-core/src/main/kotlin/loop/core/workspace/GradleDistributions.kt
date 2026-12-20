package loop.core.workspace

import loop.core.sandbox.SandboxConfig
import java.io.IOException
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.time.TimeSource

/**
 * Loop-551: the Gradle distribution a workspace's wrapper names, fetched on the host into the sandbox's own Gradle home
 * before any sandboxed process needs it. Under the sandbox the wrapper cannot download it: `services.gradle.org`
 * redirects to GitHub hosts the allow list leaves out on purpose. Loop puts the zip where the wrapper looks for it,
 * `<home>/wrapper/dists/<name>/<hash>/<name>.zip`, and the wrapper then checks and unzips it itself, with no network.
 *
 * Only an `https` URL of [HOST] is fetched, its redirects followed on the host. The zip is checked against
 * `distributionSha256Sum`, else against `<url>.sha256` of [HOST]. A failure deletes what Loop wrote and never throws: the
 * wrapper then tries itself. One fetch serves every attempt: a lock per zip in this process, and a part file moved into
 * place atomically across processes.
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

    /** One fetch of [url]: its [outcome], why when not fetched, and how long it took. */
    data class Fetch(
        val url: String,
        val outcome: Outcome,
        val reason: String?,
        val durationMs: Long,
    )

    /**
     * Puts the distribution of [workspace]'s wrapper in [gradleHome] when it is not there yet. Null when there is
     * nothing to do: no wrapper properties, no `distributionUrl`, or the distribution already in place.
     */
    fun prepare(
        workspace: Path,
        gradleHome: Path,
    ): Fetch? {
        val started = TimeSource.Monotonic.markNow()
        val properties = readProperties(workspace) ?: return null
        val url = properties.getProperty(DISTRIBUTION_URL)?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        fun end(
            outcome: Outcome,
            reason: String? = null,
        ) = Fetch(url, outcome, reason, started.elapsedNow().inWholeMilliseconds)

        val bases = listOf(ZIP_STORE_BASE, DISTRIBUTION_BASE).map { properties.getProperty(it)?.trim() ?: GRADLE_USER_HOME }
        if (bases.any { it != GRADLE_USER_HOME }) return end(Outcome.SKIPPED, "the wrapper keeps it outside its Gradle home")
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || !fetchable(uri)) return end(Outcome.SKIPPED, "Loop fetches only an https URL of $HOST")
        val zip = zipPath(gradleHome, url, properties.getProperty(ZIP_STORE_PATH)?.trim() ?: DISTS)
        val dist = zipPath(gradleHome, url, properties.getProperty(DISTRIBUTION_PATH)?.trim() ?: DISTS)
        if (present(zip, dist)) return null
        return synchronized(LOCKS.computeIfAbsent(zip.toAbsolutePath().normalize()) { Any() }) {
            if (present(zip, dist)) return@synchronized null
            val made = missingFolders(zip.parent)
            val part = zip.resolveSibling("${zip.fileName}.loop-${UUID.randomUUID()}.part")
            try {
                zip.parent.createDirectories()
                val expected =
                    properties
                        .getProperty(SHA256)
                        ?.trim()
                        ?.lowercase()
                        ?.takeIf { it.isNotEmpty() } ?: published(uri, part)
                download.get(uri, part)
                val actual = sha256(part)
                if (actual != expected) throw IOException("its SHA-256 is $actual, not $expected")
                Files.move(part, zip, StandardCopyOption.ATOMIC_MOVE)
                end(Outcome.FETCHED)
            } catch (e: Exception) {
                part.deleteIfExists()
                made.forEach { folder ->
                    runCatching {
                        if (folder.isDirectory() &&
                            folder.listDirectoryEntries().isEmpty()
                        ) {
                            Files.delete(folder)
                        }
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
    ): String =
        try {
            download.get(URI("$uri.sha256"), scratch)
            scratch
                .readText()
                .trim()
                .substringBefore(' ')
                .lowercase()
                .takeIf { it.matches(HEX_64) } ?: throw IOException("$uri.sha256 holds no SHA-256")
        } finally {
            scratch.deleteIfExists()
        }

    companion object {
        /** The one host Loop fetches a distribution from. */
        const val HOST = "services.gradle.org"

        /** The variable of `sandbox.env` that gives the sandbox a Gradle home of its own. */
        const val GRADLE_USER_HOME_VARIABLE = "GRADLE_USER_HOME"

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
        private const val BASE_36 = 36
        private val HEX_64 = Regex("^[0-9a-f]{64}$")

        /** A lock per zip path, so attempts of this process fetch a distribution once. */
        private val LOCKS = ConcurrentHashMap<Path, Any>()

        /**
         * The Gradle home of the sandbox's own, the `GRADLE_USER_HOME` of `sandbox.env` under a sandbox kind; a relative
         * one resolved against [workspace], as the sandboxed processes resolve it. Null otherwise: Loop never writes the
         * owner's `~/.gradle`.
         */
        fun gradleHome(
            sandbox: SandboxConfig?,
            workspace: Path,
        ): Path? {
            if (sandbox == null || sandbox.none) return null
            val value = sandbox.env[GRADLE_USER_HOME_VARIABLE]?.takeIf { it.isNotBlank() } ?: return null
            return workspace.resolve(value)
        }

        /** The wrapper's hash of [url], as Gradle's `PathAssembler`: the MD5 of the string, a positive number in base 36. */
        fun hash(url: String): String = BigInteger(1, MessageDigest.getInstance("MD5").digest(url.toByteArray())).toString(BASE_36)

        /** Where the wrapper looks for the zip of [url] under [home]: `<home>/<dists>/<name>/<hash>/<name>.zip`. */
        fun zipPath(
            home: Path,
            url: String,
            dists: String = DISTS,
        ): Path {
            val zip = url.substringAfterLast('/')
            return home
                .resolve(dists)
                .resolve(zip.removeSuffix(ZIP))
                .resolve(hash(url))
                .resolve(zip)
        }

        private fun fetchable(uri: URI): Boolean =
            uri.scheme == "https" && uri.host == HOST && uri.userInfo == null && uri.port in setOf(-1, 443) && uri.path.endsWith(ZIP)

        /** True when the wrapper finds the distribution: its zip, or the `.ok` marker of the unzipped one. */
        private fun present(
            zip: Path,
            dist: Path,
        ): Boolean = zip.isRegularFile() || dist.resolveSibling("${dist.fileName}.ok").exists()

        private fun readProperties(workspace: Path): Properties? {
            val file = workspace.resolve(PROPERTIES).takeIf { it.isRegularFile() } ?: return null
            return runCatching { file.inputStream().use { input -> Properties().apply { load(input) } } }.getOrNull()
        }

        /** [folder] and its parents that do not exist yet, the deepest first. */
        private fun missingFolders(folder: Path): List<Path> = generateSequence(folder) { it.parent }.takeWhile { !it.exists() }.toList()

        private fun sha256(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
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

/**
 * The host's download of a distribution, outside any sandbox and with no proxy: the JDK's client, which follows the
 * redirects of [GradleDistributions.HOST] (never from `https` to `http`), each request bounded by [timeout].
 */
class HttpDownload(
    private val timeout: Duration = Duration.ofMinutes(DEFAULT_MINUTES),
) : GradleDistributions.Download {
    private val client: HttpClient =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(CONNECT_SECONDS))
            .build()

    override fun get(
        uri: URI,
        to: Path,
    ) {
        val request =
            HttpRequest
                .newBuilder(uri)
                .timeout(timeout)
                .GET()
                .build()
        val response =
            try {
                client.send(request, HttpResponse.BodyHandlers.ofFile(to))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("interrupted while downloading $uri", e)
            }
        if (response.statusCode() != OK) throw IOException("$uri answered ${response.statusCode()}")
    }

    private companion object {
        const val DEFAULT_MINUTES = 5L
        const val CONNECT_SECONDS = 30L
        const val OK = 200
    }
}
