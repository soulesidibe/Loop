package loop.cli

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * op-07: the page on this machine that runs GitHub's App manifest flow for `loop github-app create`. It listens on
 * `127.0.0.1` only, with a plain socket, so Loop's bundled runtime needs no HTTP server module. It answers two paths:
 * the form, at a random path and once, which posts the manifest to GitHub, and `/callback`, where GitHub sends the
 * browser back with the code and the state. A request for another host than `127.0.0.1:<port>` is refused, so a web
 * page that points its own name at this address reads nothing. Only a callback with the right state, compared in
 * constant time, is handed to the command, once; any other is refused and the page goes on waiting.
 */
internal class ManifestCallback private constructor(
    private val server: ServerSocket,
) : Closeable {
    /** The port the page listens on. */
    val port: Int get() = server.localPort

    /** `http://127.0.0.1:<port>`. */
    val origin: String get() = "http://$HOST:$port"

    /** Where GitHub sends the browser back, the manifest's `redirect_url`. */
    val callbackUrl: String get() = "$origin$CALLBACK"

    /** The random path of the form. */
    private val formPath = "/" + random(FORM_PATH_BYTES)

    /** The state Loop sends with the form and GitHub sends back with the code. */
    val state: String = random(STATE_BYTES)

    /** The link to open in the browser, the form. */
    val link: String get() = "$origin$formPath"

    private var served = false

    /** What the command did with the code: send the browser to [location], or show [message] as the end of the flow. */
    sealed interface Answer {
        data class Redirect(
            val location: String,
        ) : Answer

        data class Failed(
            val message: String,
        ) : Answer
    }

    /**
     * Serves the page until a callback with the right state came and [onCode] answered it, or [timeout] passed: the
     * answer given, or null on timeout. [form] is the HTML of the form page, served once.
     */
    fun await(
        timeout: Duration,
        form: String,
        onCode: (String) -> Answer,
    ): Answer? {
        val started = TimeSource.Monotonic.markNow()
        while (true) {
            val left = timeout - started.elapsedNow()
            if (!left.isPositive()) return null
            server.soTimeout = left.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            val socket =
                try {
                    server.accept()
                } catch (e: SocketTimeoutException) {
                    return null
                }
            socket.use { handle(it, form, onCode)?.let { answer -> return answer } }
        }
    }

    private fun handle(
        socket: Socket,
        form: String,
        onCode: (String) -> Answer,
    ): Answer? {
        socket.soTimeout = READ_TIMEOUT.inWholeMilliseconds.toInt()
        val request =
            try {
                read(socket.getInputStream())
            } catch (e: IOException) {
                null
            } ?: return null.also { respond(socket, 400, page("Loop could not read this request.")) }
        if (request.host != "$HOST:$port") {
            respond(socket, MISDIRECTED, page("This page answers on $HOST:$port only."))
            return null
        }
        if (request.method != "GET") {
            respond(socket, NOT_ALLOWED, page("This page takes GET requests only."))
            return null
        }
        return when (request.path) {
            formPath -> {
                if (served) {
                    respond(socket, GONE, page("This form was served once already. Run loop github-app create again."))
                } else {
                    served = true
                    respond(socket, OK, form)
                }
                null
            }
            CALLBACK -> callback(socket, request.query, onCode)
            else -> null.also { respond(socket, NOT_FOUND, page("Nothing is here.")) }
        }
    }

    private fun callback(
        socket: Socket,
        query: Map<String, String>,
        onCode: (String) -> Answer,
    ): Answer? {
        val code = query["code"]
        val given = query["state"]
        if (!served || code == null || given == null || !sameState(given)) {
            respond(socket, BAD_REQUEST, page("This answer is not the one Loop waits for, so Loop did nothing with it."))
            return null
        }
        val answer = onCode(code)
        when (answer) {
            is Answer.Redirect -> respond(socket, FOUND, page("Go on to install the App."), location = answer.location)
            is Answer.Failed -> respond(socket, OK, page(answer.message))
        }
        return answer
    }

    private fun sameState(given: String): Boolean = MessageDigest.isEqual(given.toByteArray(), state.toByteArray())

    override fun close() = server.close()

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val host: String?,
    )

    companion object {
        const val HOST: String = "127.0.0.1"
        const val CALLBACK: String = "/callback"

        private const val STATE_BYTES = 32
        private const val FORM_PATH_BYTES = 16
        private const val MAX_REQUEST_BYTES = 16_384

        /**
         * How long one connection may take to send its request. Requests are served one at a time, so a connection that
         * sends nothing, a browser's preconnect, holds the next one this long: short, a browser sends its request at once.
         */
        private val READ_TIMEOUT = 2.seconds

        /** The connections that may wait while one is served, a browser opens a few at once. */
        private const val BACKLOG = 16

        private const val OK = 200
        private const val FOUND = 302
        private const val BAD_REQUEST = 400
        private const val NOT_FOUND = 404
        private const val NOT_ALLOWED = 405
        private const val GONE = 410
        private const val MISDIRECTED = 421

        /** Opens the page on [port] of `127.0.0.1`, any free port when 0. Fails with [java.net.BindException] when taken. */
        fun open(port: Int = 0): ManifestCallback = ManifestCallback(ServerSocket(port, BACKLOG, InetAddress.getByName(HOST)))

        /** The form page: it posts [manifest] to [action] by itself, with a button for a browser that runs no script. */
        fun formPage(
            action: String,
            manifest: String,
        ): String =
            """
            |<!DOCTYPE html>
            |<html><head><meta charset="utf-8"><title>Loop makes your GitHub App</title></head>
            |<body>
            |<p>Loop sends you to GitHub to make the App it posts as.</p>
            |<form method="post" action="${escape(action)}">
            |<input type="hidden" name="manifest" value="${escape(manifest)}">
            |<button type="submit">Go to GitHub</button>
            |</form>
            |<script>document.forms[0].submit()</script>
            |</body></html>
            """.trimMargin()

        private fun page(message: String): String =
            "<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\"><title>Loop</title></head><body><p>${escape(message)}</p></body></html>"

        private fun escape(text: String): String =
            text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;")

        private fun random(bytes: Int): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also { SecureRandom().nextBytes(it) })

        /** The request line and headers, up to the blank line; null when the request is not one Loop reads. */
        private fun read(input: InputStream): Request? {
            val bytes = java.io.ByteArrayOutputStream()
            var last4 = 0
            while (true) {
                val b = input.read()
                if (b < 0) return null
                bytes.write(b)
                last4 = (last4 shl 8) or b
                if (last4 == CRLF_CRLF) break
                if (bytes.size() > MAX_REQUEST_BYTES) return null
            }
            val lines = bytes.toString(Charsets.ISO_8859_1).split("\r\n")
            val parts = lines.first().split(" ")
            if (parts.size != 3) return null
            val target = parts[1]
            val path = target.substringBefore('?')
            val query =
                target
                    .substringAfter('?', "")
                    .split('&')
                    .filter { '=' in it }
                    .associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=')) }
            val host =
                lines
                    .drop(1)
                    .firstOrNull { it.substringBefore(':').trim().equals("host", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()
            return Request(parts[0], path, query, host)
        }

        private fun decode(text: String): String = runCatching { URLDecoder.decode(text, Charsets.UTF_8) }.getOrDefault("")

        private const val CRLF_CRLF = 0x0d0a0d0a

        private fun respond(
            socket: Socket,
            status: Int,
            html: String,
            location: String? = null,
        ) {
            val body = html.toByteArray(Charsets.UTF_8)
            val headers =
                buildString {
                    append("HTTP/1.1 $status ${reason(status)}\r\n")
                    append("Content-Type: text/html; charset=utf-8\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Referrer-Policy: no-referrer\r\n")
                    append("X-Content-Type-Options: nosniff\r\n")
                    append("Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'\r\n")
                    location?.let { append("Location: $it\r\n") }
                    append("Connection: close\r\n\r\n")
                }
            try {
                socket.getOutputStream().apply {
                    write(headers.toByteArray(Charsets.ISO_8859_1))
                    write(body)
                    flush()
                }
            } catch (e: IOException) {
                // The browser went away; the page goes on waiting.
            }
        }

        private fun reason(status: Int): String =
            when (status) {
                OK -> "OK"
                FOUND -> "Found"
                BAD_REQUEST -> "Bad Request"
                NOT_FOUND -> "Not Found"
                NOT_ALLOWED -> "Method Not Allowed"
                GONE -> "Gone"
                MISDIRECTED -> "Misdirected Request"
                else -> "Status"
            }
    }
}
