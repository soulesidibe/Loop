package loop.core.workspace

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Loop-551, review of #559: the host's download of a distribution follows only the redirects it may, ends within its
 * deadline even when a server stalls the body, and stops a body above its limit. A loopback server stands for the hosts.
 */
class HttpDownloadTest {
    private val folder: Path = createTempDirectory("loop-http-download").toRealPath()
    private val to: Path = folder.resolve("zip.part")
    private val release = CountDownLatch(1)
    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            start()
        }
    private val base = "http://${server.address.address.hostAddress}:${server.address.port}"
    private val loopback = { uri: URI -> uri.host == server.address.address.hostAddress }

    @AfterTest
    fun stop() {
        release.countDown()
        server.stop(0)
    }

    private fun route(
        path: String,
        handle: (HttpExchange) -> Unit,
    ) {
        server.createContext(path) { exchange -> exchange.use(handle) }
    }

    private fun answer(
        exchange: HttpExchange,
        status: Int,
        body: ByteArray = ByteArray(0),
    ) {
        exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) exchange.responseBody.write(body)
    }

    @Test
    fun `a 200 writes the body, after a redirect to a URL it may follow`() {
        route("/dist.zip") { answer(it, 200, "zip".toByteArray()) }
        route("/start") {
            it.responseHeaders.add("Location", "$base/dist.zip")
            answer(it, 307)
        }

        HttpDownload(follows = loopback).get(URI("$base/start"), to)

        assertContains(to.readBytes().decodeToString(), "zip")
    }

    @Test
    fun `an answer other than 200 fails and writes nothing`() {
        route("/missing") { answer(it, 404, "not found".toByteArray()) }

        val error = assertFailsWith<IOException> { HttpDownload(follows = loopback).get(URI("$base/missing"), to) }

        assertContains(error.message.orEmpty(), "404")
        assertFalse(to.toFile().exists())
    }

    @Test
    fun `a redirect to a host it may not follow fails before any request there`() {
        route("/start") {
            it.responseHeaders.add("Location", "https://evil.example.com/dist.zip")
            answer(it, 302)
        }

        val error = assertFailsWith<IOException> { HttpDownload(follows = loopback).get(URI("$base/start"), to) }

        assertContains(error.message.orEmpty(), "evil.example.com")
    }

    @Test
    fun `too many redirects fail`() {
        route("/loop") {
            it.responseHeaders.add("Location", "$base/loop")
            answer(it, 301)
        }

        val error = assertFailsWith<IOException> { HttpDownload(follows = loopback).get(URI("$base/loop"), to) }

        assertContains(error.message.orEmpty(), "redirects")
    }

    @Test
    fun `a body that stalls after the headers ends at the deadline`() {
        route("/stall") {
            it.sendResponseHeaders(200, 1000)
            it.responseBody.write(ByteArray(10))
            it.responseBody.flush()
            release.await(30, TimeUnit.SECONDS)
        }
        val started = TimeSource.Monotonic.markNow()

        val error =
            assertFailsWith<IOException> {
                HttpDownload(deadline = Duration.ofSeconds(1), follows = loopback).get(URI("$base/stall"), to)
            }

        assertContains(error.message.orEmpty(), "longer than")
        assertTrue(started.elapsedNow().inWholeSeconds < 10, "it ended at the deadline, not when the server let go")
    }

    @Test
    fun `a body above the size limit fails`() {
        route("/big") { answer(it, 200, ByteArray(64 * 1024)) }

        val error =
            assertFailsWith<IOException> {
                HttpDownload(maxBytes = 1024, follows = loopback).get(URI("$base/big"), to)
            }

        assertContains(error.message.orEmpty(), "larger than")
    }

    @Test
    fun `by default only https URLs of the Gradle hosts are followed`() {
        assertTrue(HttpDownload.gradleHost(URI("https://services.gradle.org/distributions/gradle-9.6.1-bin.zip")))
        assertTrue(HttpDownload.gradleHost(URI("https://github.com/gradle/gradle-distributions/releases/download/v9.6.1/x.zip")))
        assertTrue(HttpDownload.gradleHost(URI("https://release-assets.githubusercontent.com/x")))
        assertFalse(HttpDownload.gradleHost(URI("http://services.gradle.org/x.zip")))
        assertFalse(HttpDownload.gradleHost(URI("https://example.com/x.zip")))
        assertFalse(HttpDownload.gradleHost(URI("https://github.com.example.com/x.zip")))
        assertFalse(HttpDownload.gradleHost(URI("https://u:p@github.com/x.zip")))
        assertFalse(HttpDownload.gradleHost(URI("https://github.com:8443/x.zip")))
        assertFailsWith<IOException> { HttpDownload().get(URI("$base/start"), to) }
    }
}
