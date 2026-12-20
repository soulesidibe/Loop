package loop.core.workspace

import loop.core.sandbox.SandboxConfig
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Loop-551: Loop fetches the Gradle distribution a workspace's wrapper names on the host, into the sandbox's own Gradle
 * home, where the wrapper looks for it, so the sandboxed wrapper needs no network for it.
 */
class GradleDistributionsTest {
    private val root: Path = createTempDirectory("loop-gradle-dists").toRealPath()
    private val workspace: Path = root.resolve("workspace").createDirectories()
    private val home: Path = root.resolve("gradle-loop")
    private val url = "https://services.gradle.org/distributions/gradle-9.6.1-bin.zip"
    private val zip = "a distribution".toByteArray()

    /** A download from [files], by URL; every URL asked is in [calls], and [during] runs before the body is written. */
    private inner class FakeDownload(
        private val files: Map<String, ByteArray>,
        private val delayMs: Long = 0,
        private val during: (URI) -> Unit = {},
    ) : GradleDistributions.Download {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun get(
            uri: URI,
            to: OutputStream,
        ) {
            calls += uri.toString()
            Thread.sleep(delayMs)
            during(uri)
            to.write(files[uri.toString()] ?: throw IOException("404 for $uri"))
        }
    }

    /** The files under [folder], links included, not followed. */
    private fun filesUnder(folder: Path): List<Path> =
        if (!folder.exists(LinkOption.NOFOLLOW_LINKS)) {
            emptyList()
        } else {
            Files.walk(folder).use { paths -> paths.filter { !Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.toList() }
        }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun properties(vararg lines: String) {
        workspace
            .resolve("gradle/wrapper")
            .createDirectories()
            .resolve("gradle-wrapper.properties")
            .writeText(lines.joinToString("\n"))
    }

    private fun urlLine(value: String = url) = "distributionUrl=" + value.replace(":", "\\:")

    private fun wrapperZip(value: String = url): Path = assertNotNull(GradleDistributions.zipPath(home, value))

    @Test
    fun `the hash is the wrapper's own, as PathAssembler computes it, for known URLs`() {
        // Folders the wrapper itself made under a Gradle home.
        assertEquals(
            "d4tj7w02tcgubx9zk9hbippn6",
            GradleDistributions.hash("https://services.gradle.org/distributions/gradle-9.7.0-bin.zip"),
        )
        assertEquals(
            "arn2x92ynaizyzdaamcbpbhtj",
            GradleDistributions.hash("https://services.gradle.org/distributions/gradle-9.4.1-bin.zip"),
        )
        assertEquals(
            home.resolve("wrapper/dists/gradle-9.7.0-bin/d4tj7w02tcgubx9zk9hbippn6/gradle-9.7.0-bin.zip"),
            GradleDistributions.zipPath(home, "https://services.gradle.org/distributions/gradle-9.7.0-bin.zip"),
        )
    }

    @Test
    fun `with an empty Gradle home, the zip checked against distributionSha256Sum is put at the wrapper's path`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val download = FakeDownload(mapOf(url to zip))

        val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FETCHED, fetch.outcome, fetch.reason)
        assertEquals(url, fetch.url)
        assertTrue(zip.contentEquals(wrapperZip().readBytes()))
        assertEquals(listOf(wrapperZip()), wrapperZip().parent.listDirectoryEntries(), "no part file is left")
        assertEquals(listOf(url), download.calls)
    }

    @Test
    fun `without distributionSha256Sum, the zip is checked against the sha256 file of services gradle org`() {
        properties(urlLine())
        val download = FakeDownload(mapOf(url to zip, "$url.sha256" to "${sha256(zip)}\n".toByteArray()))

        val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FETCHED, fetch.outcome, fetch.reason)
        assertTrue(wrapperZip().exists())
        assertEquals(setOf(url, "$url.sha256"), download.calls.toSet())
    }

    @Test
    fun `a wrong distributionSha256Sum leaves no zip and nothing Loop wrote, and says why`() {
        properties(urlLine(), "distributionSha256Sum=${sha256("another".toByteArray())}")

        val fetch = assertNotNull(GradleDistributions(FakeDownload(mapOf(url to zip))).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FAILED, fetch.outcome)
        assertContains(assertNotNull(fetch.reason), "SHA-256")
        assertFalse(wrapperZip().exists())
        assertFalse(home.exists(), "the folders Loop made are gone too")
    }

    @Test
    fun `a download error leaves nothing and does not throw`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")

        val fetch = assertNotNull(GradleDistributions(FakeDownload(emptyMap())).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FAILED, fetch.outcome)
        assertContains(assertNotNull(fetch.reason), "404")
        assertFalse(home.exists())
    }

    @Test
    fun `a distributionUrl on another host, or not https, is left to the wrapper`() {
        listOf(
            "https://example.com/distributions/gradle-9.6.1-bin.zip",
            "http://services.gradle.org/distributions/gradle-9.6.1-bin.zip",
            "https://services.gradle.org.example.com/distributions/gradle-9.6.1-bin.zip",
        ).forEach { other ->
            properties(urlLine(other), "distributionSha256Sum=${sha256(zip)}")
            val download = FakeDownload(mapOf(other to zip))

            val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home), other)

            assertEquals(GradleDistributions.Outcome.SKIPPED, fetch.outcome, other)
            assertEquals(emptyList(), download.calls, other)
            assertFalse(home.exists(), other)
        }
    }

    @Test
    fun `a zip already in place, or a distribution the wrapper already unzipped, is not fetched again`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val download = FakeDownload(mapOf(url to zip))
        val distributions = GradleDistributions(download)
        wrapperZip().parent.createDirectories()
        wrapperZip().writeBytes(zip)

        assertNull(distributions.prepare(workspace, home))

        wrapperZip().toFile().delete()
        wrapperZip().resolveSibling("gradle-9.6.1-bin.zip.ok").writeText("")
        assertNull(distributions.prepare(workspace, home))
        assertEquals(emptyList(), download.calls)
    }

    @Test
    fun `concurrent attempts with the same distribution download it once`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val download = FakeDownload(mapOf(url to zip), delayMs = 200)
        val distributions = GradleDistributions(download)
        val pool = Executors.newFixedThreadPool(2)

        val fetches = List(2) { pool.submit(Callable { distributions.prepare(workspace, home) }) }.map { it.get() }
        pool.shutdown()

        assertEquals(listOf(url), download.calls)
        assertEquals(listOf(GradleDistributions.Outcome.FETCHED), fetches.filterNotNull().map { it.outcome })
        assertTrue(wrapperZip().exists())
    }

    @Test
    fun `a workspace without wrapper properties, without distributionUrl, or with another base, gets nothing`() {
        val download = FakeDownload(mapOf(url to zip))
        val distributions = GradleDistributions(download)

        assertNull(distributions.prepare(workspace, home))
        properties("distributionBase=GRADLE_USER_HOME")
        assertNull(distributions.prepare(workspace, home))
        properties(urlLine(), "zipStoreBase=PROJECT")
        assertEquals(GradleDistributions.Outcome.SKIPPED, distributions.prepare(workspace, home)?.outcome)
        assertEquals(emptyList(), download.calls)
    }

    @Test
    fun `the Gradle home is the GRADLE_USER_HOME of sandbox env under a sandbox kind only`() {
        val config = SandboxConfig(kind = "seatbelt", env = mapOf("GRADLE_USER_HOME" to home.toString()))

        assertEquals(home, GradleDistributions.gradleHome(config))
        assertNull(GradleDistributions.gradleHome(config.copy(kind = SandboxConfig.NONE)))
        assertNull(GradleDistributions.gradleHome(config.copy(env = emptyMap())))
        assertNull(GradleDistributions.gradleHome(null))
    }

    @Test
    fun `a relative Gradle home, which would put the home in the workspace, is refused`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val download = FakeDownload(mapOf(url to zip))

        val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, Path.of("g")))

        assertEquals(GradleDistributions.Outcome.SKIPPED, fetch.outcome)
        assertContains(assertNotNull(fetch.reason), "absolute")
        assertEquals(emptyList(), download.calls)
    }

    @Test
    fun `a store path that is absolute or leaves the Gradle home is refused, and nothing is written there`() {
        val outside = root.resolve("outside")
        listOf(
            "zipStorePath=${outside.toString().replace(":", "\\:")}",
            "zipStorePath=../outside",
            "zipStorePath=wrapper/../../outside",
            "distributionPath=/etc",
            "distributionPath=../../outside",
        ).forEach { line ->
            properties(urlLine(), "distributionSha256Sum=${sha256(zip)}", line)
            val download = FakeDownload(mapOf(url to zip))

            val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home), line)

            assertEquals(GradleDistributions.Outcome.SKIPPED, fetch.outcome, line)
            assertContains(assertNotNull(fetch.reason), "store path", message = line)
            assertEquals(emptyList(), download.calls, line)
            assertFalse(outside.exists(), line)
            assertFalse(home.exists(), line)
        }
        assertNull(GradleDistributions.zipPath(home, url, "/tmp"))
        assertNull(GradleDistributions.zipPath(home, url, "../x"))
        assertNotNull(GradleDistributions.zipPath(home, url, "wrapper/./dists"))
    }

    @Test
    fun `a URL with a query, a fragment, a port, user info or no plain zip name is not fetched`() {
        listOf(
            "$url#/evil.plist",
            "$url?a=/..",
            "https://services.gradle.org/distributions/gradle-9.6.1-bin.zip?x=1",
            "https://services.gradle.org:8443/distributions/gradle-9.6.1-bin.zip",
            "https://services.gradle.org:443/distributions/gradle-9.6.1-bin.zip",
            "https://user:secret@services.gradle.org/distributions/gradle-9.6.1-bin.zip",
            "https://services.gradle.org/distributions/..zip",
            "https://services.gradle.org/distributions/.zip",
        ).forEach { other ->
            properties(urlLine(other), "distributionSha256Sum=${sha256(zip)}")
            val download = FakeDownload(mapOf(other to zip))

            val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home), other)

            assertEquals(GradleDistributions.Outcome.SKIPPED, fetch.outcome, other)
            assertEquals(emptyList(), download.calls, other)
            assertFalse(home.exists(), other)
        }
        assertNull(GradleDistributions.zipPath(home, "$url#/evil.plist"))
        assertNull(GradleDistributions.zipPath(home, "$url?a=/.."))
        assertNull(GradleDistributions.zipPath(home, "https://services.gradle.org/distributions/..zip"))
    }

    @Test
    fun `the published sum is read from the sha256 URL built from the URL's path`() {
        properties(urlLine())
        val download = FakeDownload(mapOf(url to zip, "$url.sha256" to sha256(zip).toByteArray()))

        GradleDistributions(download).prepare(workspace, home)

        assertEquals(listOf("$url.sha256", url), download.calls)
    }

    @Test
    fun `a link in place of a folder of the zip's path is refused, and nothing is written through it`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val target = root.resolve("elsewhere").createDirectories()
        listOf(
            "wrapper/dists",
            "wrapper/dists/gradle-9.6.1-bin",
            "wrapper/dists/gradle-9.6.1-bin/${GradleDistributions.hash(url)}",
        ).forEach { linked ->
            home.toFile().deleteRecursively()
            val link = home.resolve(linked)
            link.parent.createDirectories()
            Files.createSymbolicLink(link, target)
            if (linked == "wrapper/dists") target.resolve("gradle-9.6.1-bin/${GradleDistributions.hash(url)}").createDirectories()
            val download = FakeDownload(mapOf(url to zip))

            val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home), linked)

            assertEquals(GradleDistributions.Outcome.FAILED, fetch.outcome, linked)
            assertContains(assertNotNull(fetch.reason), "link", message = linked)
            assertEquals(emptyList(), download.calls, linked)
            val written = target.toFile().walk().filter { it.isFile }
            assertEquals(emptyList(), written.toList(), linked)
        }
    }

    @Test
    fun `a host off sandbox network allow is not fetched from`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val download = FakeDownload(mapOf(url to zip))

        val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home) { _, _ -> false })

        assertEquals(GradleDistributions.Outcome.SKIPPED, fetch.outcome)
        assertContains(assertNotNull(fetch.reason), "sandbox.network.allow")
        assertEquals(emptyList(), download.calls)
    }

    @Test
    fun `a stale part file of a killed fetch is swept, a fresh one of another fetch is kept`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val folder = wrapperZip().parent.createDirectories()
        val stale = folder.resolve("gradle-9.6.1-bin.zip.loop-old.part").also { it.writeText("half") }
        stale.setLastModifiedTime(FileTime.from(Instant.now().minus(GradleDistributions.STALE_PART).minusSeconds(60)))
        val fresh = folder.resolve("gradle-9.6.1-bin.zip.loop-new.part").also { it.writeText("half") }

        val fetch = assertNotNull(GradleDistributions(FakeDownload(mapOf(url to zip))).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FETCHED, fetch.outcome, fetch.reason)
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun `a zip whose SHA-256 did not match is not downloaded again by the same run`() {
        properties(urlLine(), "distributionSha256Sum=${sha256("another".toByteArray())}")
        val download = FakeDownload(mapOf(url to zip))
        val distributions = GradleDistributions(download)

        assertEquals(GradleDistributions.Outcome.FAILED, distributions.prepare(workspace, home)?.outcome)
        val again = assertNotNull(distributions.prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.SKIPPED, again.outcome)
        assertEquals(listOf(url), download.calls)
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        assertEquals(GradleDistributions.Outcome.FETCHED, distributions.prepare(workspace, home)?.outcome, "a new sum is tried")
    }

    @Test
    fun `the URL and the reason have no control character`() {
        val raw = "https://example.com/gradle-9.6.1-bin.zip\u001b[31m"
        workspace
            .resolve("gradle/wrapper")
            .createDirectories()
            .resolve("gradle-wrapper.properties")
            .writeText("distributionUrl=" + raw.replace(":", "\\:").replace("\u001b", "\\u001b") + "\\u0007\\n")

        val fetch = assertNotNull(GradleDistributions(FakeDownload(emptyMap())).prepare(workspace, home))

        assertFalse(fetch.url.any { it.isISOControl() }, fetch.url)
        assertFalse(assertNotNull(fetch.reason).any { it.isISOControl() })
        assertEquals("a b", GradleDistributions.printable("a\nb"))
    }

    @Test
    fun `the sum and the zip are downloaded outside the Gradle home, nothing is in it until the checked zip is moved there`() {
        properties(urlLine())
        val seen = mutableListOf<Path>()
        val download =
            FakeDownload(mapOf(url to zip, "$url.sha256" to sha256(zip).toByteArray()), during = { seen += filesUnder(home) })

        val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FETCHED, fetch.outcome, fetch.reason)
        assertEquals(2, download.calls.size)
        assertEquals(emptyList(), seen)
    }

    @Test
    fun `the staging folder of the download is deleted after the fetch, whatever its outcome`() {
        val staging = root.resolve("staging")
        listOf(sha256(zip), sha256("another".toByteArray())).forEach { sum ->
            properties(urlLine(), "distributionSha256Sum=$sum")

            GradleDistributions(FakeDownload(mapOf(url to zip)), staging = { staging.createDirectories() }).prepare(workspace, home)

            assertFalse(staging.exists(), sum)
        }
    }

    /** Refuses every atomic move into the Gradle home, as when the staging folder is on another file system. */
    private val acrossFileSystems = {
        from: Path,
        to: Path,
        ->
        throw AtomicMoveNotSupportedException(from.toString(), to.toString(), "test")
    }

    @Test
    fun `across file systems, the zip is copied to a part file beside it, then renamed`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")

        val fetch =
            assertNotNull(GradleDistributions(FakeDownload(mapOf(url to zip)), atomicMove = acrossFileSystems).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FETCHED, fetch.outcome, fetch.reason)
        assertTrue(zip.contentEquals(wrapperZip().readBytes()))
        assertEquals(listOf(wrapperZip()), wrapperZip().parent.listDirectoryEntries(), "no part file is left")
    }

    @Test
    fun `a link planted at the part name is not written through, and the owner's file is untouched`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val owner = root.resolve("owner.txt").also { it.writeText("owner") }
        val folder = wrapperZip().parent.createDirectories()
        val link = folder.resolve("gradle-9.6.1-bin.zip.loop-known.part")
        Files.createSymbolicLink(link, owner)
        val download = FakeDownload(mapOf(url to zip))

        val fetch =
            assertNotNull(
                GradleDistributions(download, partId = { "known" }, atomicMove = acrossFileSystems).prepare(workspace, home),
            )

        assertEquals(GradleDistributions.Outcome.FAILED, fetch.outcome)
        assertEquals("owner", owner.readText())
        assertTrue(Files.isSymbolicLink(link), "the planted link is left as it is")
        assertFalse(wrapperZip().exists(LinkOption.NOFOLLOW_LINKS))
        val moved = assertNotNull(GradleDistributions(download, partId = { "known" }).prepare(workspace, home))
        assertEquals(GradleDistributions.Outcome.FETCHED, moved.outcome, "a rename never uses the part name")
        assertEquals("owner", owner.readText())
    }

    @Test
    fun `a link planted at the zip name is replaced, not written through`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val owner = root.resolve("owner.txt").also { it.writeText("owner") }
        wrapperZip().parent.createDirectories()
        Files.createSymbolicLink(wrapperZip(), owner)

        val fetch = assertNotNull(GradleDistributions(FakeDownload(mapOf(url to zip))).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FETCHED, fetch.outcome, fetch.reason)
        assertEquals("owner", owner.readText())
        assertFalse(Files.isSymbolicLink(wrapperZip()))
        assertTrue(zip.contentEquals(wrapperZip().readBytes()))
    }

    @Test
    fun `a hash folder swapped for a link during the download gets no byte through the link`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val target = root.resolve("elsewhere").createDirectories()
        val folder = wrapperZip().parent
        val download =
            FakeDownload(mapOf(url to zip), during = {
                Files.move(folder, folder.resolveSibling("moved"))
                Files.createSymbolicLink(folder, target)
            })

        val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FAILED, fetch.outcome)
        assertContains(assertNotNull(fetch.reason), "link")
        assertEquals(emptyList(), filesUnder(target))
        assertEquals(emptyList(), filesUnder(folder.resolveSibling("moved")))
    }

    @Test
    fun `a Gradle home that is a link is refused, and nothing is written through it`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val target = root.resolve("elsewhere").createDirectories()
        Files.createSymbolicLink(home, target)
        val download = FakeDownload(mapOf(url to zip))

        val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FAILED, fetch.outcome)
        assertContains(assertNotNull(fetch.reason), "link")
        assertEquals(emptyList(), download.calls)
        assertEquals(emptyList(), filesUnder(target))
    }

    @Test
    fun `wrapper properties behind a link, or above the size limit, are not read`() {
        val elsewhere = root.resolve("elsewhere").createDirectories()
        elsewhere.resolve("gradle-wrapper.properties").writeText(urlLine() + "\ndistributionSha256Sum=${sha256(zip)}\n")
        val download = FakeDownload(mapOf(url to zip))
        val distributions = GradleDistributions(download)

        workspace.resolve("gradle").createDirectories()
        Files.createSymbolicLink(workspace.resolve("gradle/wrapper"), elsewhere)
        assertNull(distributions.prepare(workspace, home), "a linked wrapper folder")

        Files.delete(workspace.resolve("gradle/wrapper"))
        workspace.resolve("gradle/wrapper").createDirectories()
        Files.createSymbolicLink(
            workspace.resolve("gradle/wrapper/gradle-wrapper.properties"),
            elsewhere.resolve("gradle-wrapper.properties"),
        )
        assertNull(distributions.prepare(workspace, home), "a linked properties file")

        Files.delete(workspace.resolve("gradle/wrapper/gradle-wrapper.properties"))
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}", "#" + "x".repeat(GradleDistributions.MAX_PROPERTIES_BYTES))
        assertNull(distributions.prepare(workspace, home), "a properties file above the limit")
        assertEquals(emptyList(), download.calls)
    }

    @Test
    fun `a failed fetch is not tried again soon by the same run`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val download = FakeDownload(emptyMap())
        val distributions = GradleDistributions(download)

        assertEquals(GradleDistributions.Outcome.FAILED, distributions.prepare(workspace, home)?.outcome)
        val again = assertNotNull(distributions.prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.SKIPPED, again.outcome)
        assertContains(assertNotNull(again.reason), "earlier fetch")
        assertEquals(listOf(url), download.calls)
        val retrying = GradleDistributions(download, retryAfter = Duration.ZERO)
        retrying.prepare(workspace, home)
        retrying.prepare(workspace, home)
        assertEquals(listOf(url, url, url), download.calls, "once the delay is over, the fetch is tried again")
    }

    @Test
    fun `a URL that is not plain ASCII is left to the wrapper, so Loop's hash is always the wrapper's`() {
        val other = "https://services.gradle.org/distributions-é/gradle-9.6.1-bin.zip"
        properties(urlLine(other), "distributionSha256Sum=${sha256(zip)}")
        val download = FakeDownload(mapOf(other to zip))

        val fetch = assertNotNull(GradleDistributions(download).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.SKIPPED, fetch.outcome)
        assertEquals(emptyList(), download.calls)
    }

    @Test
    fun `an attempt waiting for another's fetch of the same zip stops when interrupted`() {
        properties(urlLine(), "distributionSha256Sum=${sha256(zip)}")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val distributions =
            GradleDistributions(
                FakeDownload(mapOf(url to zip), during = {
                    started.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }),
            )
        val pool = Executors.newFixedThreadPool(2)
        val first = pool.submit(Callable { distributions.prepare(workspace, home) })
        assertTrue(started.await(10, TimeUnit.SECONDS))
        var failure: Throwable? = null
        val second = Thread { failure = runCatching { distributions.prepare(workspace, home) }.exceptionOrNull() }
        second.start()
        Thread.sleep(200)

        second.interrupt()
        second.join(5000)

        assertFalse(second.isAlive, "the waiting attempt ended at once, not after the fetch")
        assertTrue(failure is InterruptedException, "$failure")
        release.countDown()
        assertEquals(GradleDistributions.Outcome.FETCHED, first.get(10, TimeUnit.SECONDS)?.outcome)
        pool.shutdown()
    }
}
