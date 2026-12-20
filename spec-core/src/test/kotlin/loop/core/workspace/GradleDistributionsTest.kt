package loop.core.workspace

import loop.core.sandbox.SandboxConfig
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Instant
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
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

    /** A download from [files], by URL; every URL asked is in [calls]. */
    private inner class FakeDownload(
        private val files: Map<String, ByteArray>,
        private val delayMs: Long = 0,
    ) : GradleDistributions.Download {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun get(
            uri: URI,
            to: Path,
        ) {
            calls += uri.toString()
            Thread.sleep(delayMs)
            to.writeBytes(files[uri.toString()] ?: throw IOException("404 for $uri"))
        }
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
        listOf("wrapper/dists", "wrapper/dists/gradle-9.6.1-bin/${GradleDistributions.hash(url)}").forEach { linked ->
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
            assertEquals(
                emptyList(),
                target.toFile().walk().filter { it.isFile }.toList(),
                linked,
            )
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
}
