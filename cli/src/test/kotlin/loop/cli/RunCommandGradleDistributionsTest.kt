package loop.cli

import loop.core.workspace.GradleDistributions
import loop.core.workspace.HttpDownload
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Loop-551, review of #559: the Gradle distribution fetch `loop run` gives the orchestrator downloads with its host's
 * download, by default the JDK's client bounded to Gradle's hosts.
 */
class RunCommandGradleDistributionsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a host downloads a distribution with the JDK's client by default`() {
        val host = Host(env = mapOf("HOME" to root.toString()), null, "/unused")

        assertIs<HttpDownload>(host.gradleDownload)
    }

    @Test
    fun `the fetch of loop run puts the zip at the wrapper's path with the host's download`() {
        val url = "https://services.gradle.org/distributions/gradle-9.6.1-bin.zip"
        val zip = "a distribution".toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(zip).joinToString("") { "%02x".format(it) }
        val workspace = root.resolve("workspace")
        workspace
            .resolve("gradle/wrapper")
            .createDirectories()
            .resolve("gradle-wrapper.properties")
            .writeText("distributionUrl=${url.replace(":", "\\:")}\ndistributionSha256Sum=$sha\n")
        val calls = mutableListOf<String>()
        val host =
            Host(
                env = mapOf("HOME" to root.toString()),
                launcherProperty = null,
                userHome = "/unused",
                gradleDownload = { uri: URI, to: Path ->
                    calls += uri.toString()
                    to.writeBytes(zip)
                },
            )
        val home = root.resolve("gradle-loop")

        val fetch = assertNotNull(gradleDistributionsOf(host).prepare(workspace, home))

        assertEquals(GradleDistributions.Outcome.FETCHED, fetch.outcome, fetch.reason)
        assertEquals(listOf(url), calls)
        assertTrue(zip.contentEquals(assertNotNull(GradleDistributions.zipPath(home, url)).readBytes()))
    }
}
