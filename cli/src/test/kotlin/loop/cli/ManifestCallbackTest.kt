package loop.cli

import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * op-07: the page on this machine that runs GitHub's App manifest flow, over a real socket: the form once at its random
 * path, the callback taken only with the right state and host, and nothing past the timeout.
 */
class ManifestCallbackTest {
    private val page = ManifestCallback.open()
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
    private val form = ManifestCallback.formPage("https://github.com/settings/apps/new?state=s", """{"name":"loop-<x>"}""")

    @AfterTest
    fun close() = page.close()

    private fun get(url: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI(url)).GET().build(), HttpResponse.BodyHandlers.ofString())

    /** Runs [requests] against the page while it waits, and the answer it gave. */
    private fun waiting(
        requests: () -> Unit,
        onCode: (String) -> ManifestCallback.Answer = { ManifestCallback.Answer.Redirect("https://github.com/apps/x/installations/new") },
    ): ManifestCallback.Answer? {
        var answer: ManifestCallback.Answer? = null
        val server = thread { answer = page.await(10.seconds, form, onCode) }
        requests()
        server.join(15_000)
        return answer
    }

    @Test
    fun `op-07 the form is served once at its path, the manifest escaped, and the callback redirects to the install page`() {
        val codes = mutableListOf<String>()
        val callback = "${page.callbackUrl}?code=a1b2c3&state=${page.state}"
        lateinit var first: HttpResponse<String>
        lateinit var second: HttpResponse<String>
        lateinit var back: HttpResponse<String>

        val answer =
            waiting({
                first = get(page.link)
                second = get(page.link)
                back = get(callback)
            }) { code ->
                codes += code
                ManifestCallback.Answer.Redirect("https://github.com/apps/x/installations/new")
            }

        assertEquals(200, first.statusCode())
        assertTrue("value=\"{&quot;name&quot;:&quot;loop-&lt;x&gt;&quot;}\"" in first.body(), first.body())
        assertTrue("action=\"https://github.com/settings/apps/new?state=s\"" in first.body(), first.body())
        assertEquals("no-store", first.headers().firstValue("Cache-Control").orElse(null))
        assertEquals("no-referrer", first.headers().firstValue("Referrer-Policy").orElse(null))
        assertEquals(410, second.statusCode())
        assertEquals(302, back.statusCode())
        assertEquals("https://github.com/apps/x/installations/new", back.headers().firstValue("Location").orElse(null))
        assertEquals(listOf("a1b2c3"), codes)
        assertEquals(ManifestCallback.Answer.Redirect("https://github.com/apps/x/installations/new"), answer)
    }

    @Test
    fun `op-07 connections that send nothing, like a browser's preconnects, hold the form only a moment`() {
        lateinit var formStatus: HttpResponse<String>
        val silent = mutableListOf<Socket>()
        val elapsed =
            kotlin.time.measureTime {
                waiting({
                    repeat(2) { silent += Socket(ManifestCallback.HOST, page.port) }
                    formStatus = get(page.link)
                    get("${page.callbackUrl}?code=a1b2c3&state=${page.state}")
                })
            }
        silent.forEach { it.close() }

        assertEquals(200, formStatus.statusCode())
        assertTrue(elapsed < 8.seconds, "two silent connections held the page $elapsed")
    }

    @Test
    fun `op-07 a wrong state, a callback before the form and another host are refused, and the page goes on waiting`() {
        val statuses = mutableListOf<Int>()

        val answer =
            waiting({
                statuses += get("${page.callbackUrl}?code=a1b2c3&state=${page.state}").statusCode()
                get(page.link)
                statuses += get("${page.callbackUrl}?code=a1b2c3&state=wrong").statusCode()
                statuses += rawGet("/callback?code=a1b2c3&state=${page.state}", host = "evil.example.com:${page.port}")
                statuses += get("${page.origin}/other").statusCode()
                statuses += get("${page.callbackUrl}?code=a1b2c3&state=${page.state}").statusCode()
            })

        assertEquals(listOf(400, 400, 421, 404, 302), statuses)
        assertTrue(answer is ManifestCallback.Answer.Redirect)
    }

    @Test
    fun `op-07 a failed exchange shows its sentence in the browser, with no redirect`() {
        lateinit var back: HttpResponse<String>

        val answer =
            waiting({
                get(page.link)
                back = get("${page.callbackUrl}?code=a1b2c3&state=${page.state}")
            }) { ManifestCallback.Answer.Failed("Loop did not keep the App: <b>x</b>.") }

        assertEquals(200, back.statusCode())
        assertTrue("Loop did not keep the App: &lt;b&gt;x&lt;/b&gt;." in back.body(), back.body())
        assertEquals(ManifestCallback.Answer.Failed("Loop did not keep the App: <b>x</b>."), answer)
    }

    @Test
    fun `op-07 with no answer the page stops at its timeout`() {
        assertNull(page.await(200.milliseconds, form) { error("no code comes") })
    }

    /** A GET of [target] with the Host header [host], which HttpClient never lets a test set: the status. */
    private fun rawGet(
        target: String,
        host: String,
    ): Int =
        Socket(ManifestCallback.HOST, page.port).use { socket ->
            socket.getOutputStream().write("GET $target HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray())
            socket
                .getInputStream()
                .bufferedReader()
                .readLine()
                .split(" ")[1]
                .toInt()
        }
}
