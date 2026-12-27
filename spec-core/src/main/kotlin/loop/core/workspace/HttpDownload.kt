package loop.core.workspace

import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import kotlin.time.TimeSource

/**
 * Loop-551: the host's download of a Gradle distribution, outside any sandbox and with no proxy, over the JDK's client.
 * It follows at most [MAX_REDIRECTS] redirects itself, each to a URL [follows] takes, by default an `https` URL of
 * [GRADLE_HOSTS]. The whole download, redirects and body included, ends within [deadline], a server that sends no byte
 * for [idle] (before the headers or in the body) ends it sooner, and a body above [maxBytes] stops it (reviews of #559):
 * a server that stalls never holds the attempt nor the lock of its zip for long. An interrupt ends it at once.
 */
class HttpDownload(
    private val deadline: Duration = Duration.ofMinutes(DEFAULT_MINUTES),
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val follows: (URI) -> Boolean = ::gradleHost,
    private val idle: Duration = Duration.ofSeconds(DEFAULT_IDLE_SECONDS),
    /** The TLS context of the client; tests trust their own server with it. */
    sslContext: SSLContext? = null,
) : GradleDistributions.Download {
    private val client: HttpClient =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(CONNECT_SECONDS).coerceAtMost(deadline))
            .apply { sslContext?.let { sslContext(it) } }
            .build()

    override fun get(
        uri: URI,
        to: OutputStream,
    ) {
        val started = TimeSource.Monotonic.markNow()
        var current = uri
        repeat(MAX_REDIRECTS + 1) {
            if (!follows(current)) throw IOException("Loop does not download from ${GradleDistributions.printable(current.toString())}")
            val left = deadline.toMillis() - started.elapsedNow().inWholeMilliseconds
            if (left <= 0) throw IOException("the download took longer than $deadline")
            val response = send(current, to, left)
            val status = response.statusCode()
            when (status) {
                OK -> return
                in REDIRECTS -> {
                    val location =
                        response.headers().firstValue("location").orElseThrow {
                            IOException("$current answered $status with no location")
                        }
                    current = runCatching { current.resolve(location) }.getOrElse { throw IOException("$current redirects to a bad URL") }
                }
                else -> throw IOException("$current answered $status")
            }
        }
        throw IOException("$uri redirects more than $MAX_REDIRECTS times")
    }

    /** One request of [uri], its body written to [to] only on a 200, within [leftMs] and with no pause above [idle]. */
    private fun send(
        uri: URI,
        to: OutputStream,
        leftMs: Long,
    ): HttpResponse<*> {
        val started = TimeSource.Monotonic.markNow()
        val lastByte = AtomicLong(System.nanoTime())
        val request =
            HttpRequest
                .newBuilder(uri)
                .timeout(Duration.ofMillis(minOf(leftMs, idle.toMillis())))
                .GET()
                .build()
        val handler =
            HttpResponse.BodyHandler<Unit?> { info ->
                lastByte.set(System.nanoTime())
                if (info.statusCode() == OK) {
                    Limited(to, maxBytes, lastByte)
                } else {
                    HttpResponse.BodySubscribers.replacing(null)
                }
            }
        val future = client.sendAsync(request, handler)
        while (true) {
            val left = leftMs - started.elapsedNow().inWholeMilliseconds
            try {
                return future.get(minOf(left, POLL_MS).coerceAtLeast(1), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                val quiet = Duration.ofNanos(System.nanoTime() - lastByte.get())
                when {
                    started.elapsedNow().inWholeMilliseconds >= leftMs -> {
                        future.cancel(true)
                        throw IOException("the download took longer than $deadline")
                    }
                    quiet > idle -> {
                        future.cancel(true)
                        throw IOException("$uri sent no byte for $idle")
                    }
                }
            } catch (e: InterruptedException) {
                future.cancel(true)
                Thread.currentThread().interrupt()
                throw IOException("interrupted while downloading $uri", e)
            } catch (e: ExecutionException) {
                throw e.cause as? IOException ?: IOException(e.cause?.message ?: e.toString(), e.cause)
            }
        }
    }

    /** A body subscriber that writes to [to], notes each byte's time in [lastByte], and stops once more than [limit] came. */
    private class Limited(
        private val to: OutputStream,
        private val limit: Long,
        private val lastByte: AtomicLong,
    ) : HttpResponse.BodySubscriber<Unit?> {
        private val body = CompletableFuture<Unit?>()
        private var subscription: Flow.Subscription? = null
        private var count = 0L

        @Volatile private var done = false

        override fun getBody(): CompletionStage<Unit?> = body

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(item: List<ByteBuffer>) {
            if (done) return
            lastByte.set(System.nanoTime())
            count += item.sumOf { it.remaining().toLong() }
            if (count > limit) return fail(IOException("the download is larger than $limit bytes"))
            try {
                item.forEach { buffer ->
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    to.write(bytes)
                }
            } catch (e: IOException) {
                fail(e)
            }
        }

        private fun fail(error: Throwable) {
            done = true
            subscription?.cancel()
            body.completeExceptionally(error)
        }

        override fun onError(throwable: Throwable) {
            if (!done) fail(throwable)
        }

        override fun onComplete() {
            if (done) return
            done = true
            body.complete(null)
        }
    }

    companion object {
        /**
         * The hosts a download of [GradleDistributions.HOST] goes through: its own, `downloads.gradle.org`, where it
         * redirects the `.sha256` file, and GitHub's release hosts, where it redirects the zip.
         */
        val GRADLE_HOSTS =
            setOf(
                GradleDistributions.HOST,
                "downloads.gradle.org",
                "github.com",
                "objects.githubusercontent.com",
                "release-assets.githubusercontent.com",
            )

        /** The deadline of one whole download. [GradleDistributions.STALE_PART] stays above it. */
        const val DEFAULT_MINUTES = 10L

        /** How long a server may send no byte, before the headers or in the body, before the download ends. */
        const val DEFAULT_IDLE_SECONDS = 60L

        /** A Gradle distribution is about 130 MB, the `-all` one about 220 MB. */
        const val DEFAULT_MAX_BYTES = 512L * 1024 * 1024

        const val MAX_REDIRECTS = 5

        private const val CONNECT_SECONDS = 30L
        private const val POLL_MS = 250L
        private const val OK = 200
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        /** An `https` URL of [GRADLE_HOSTS] at the default port, with no user info. */
        fun gradleHost(uri: URI): Boolean =
            uri.scheme == "https" && uri.host in GRADLE_HOSTS && uri.port in setOf(-1, 443) && uri.rawUserInfo == null
    }
}
