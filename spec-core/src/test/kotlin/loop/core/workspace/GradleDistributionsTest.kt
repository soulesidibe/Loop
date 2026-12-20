package loop.core.workspace

import loop.core.sandbox.SandboxConfig
import java.io.IOException
import java.net.URI
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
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

    private fun wrapperZip(value: String = url): Path = GradleDistributions.zipPath(home, value)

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

        assertEquals(home, GradleDistributions.gradleHome(config, workspace))
        assertEquals(workspace.resolve("g"), GradleDistributions.gradleHome(config.copy(env = mapOf("GRADLE_USER_HOME" to "g")), workspace))
        assertNull(GradleDistributions.gradleHome(config.copy(kind = SandboxConfig.NONE), workspace))
        assertNull(GradleDistributions.gradleHome(config.copy(env = emptyMap()), workspace))
        assertNull(GradleDistributions.gradleHome(null, workspace))
    }
}
