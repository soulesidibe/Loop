package loop.core.workspace

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.TimeSource

/**
 * Loop-551: the host's download of a Gradle distribution, outside any sandbox and with no proxy, over the JDK's client.
 * It follows at most [MAX_REDIRECTS] redirects itself, each to a URL [follows] takes, by default an `https` URL of
 * [GRADLE_HOSTS]. The whole download, redirects and body included, ends within [deadline], and a body above [maxBytes]
 * stops it (review of #559): a server that stalls never holds the attempt nor the lock of its zip.
 */
class HttpDownload(
    private val deadline: Duration = Duration.ofMinutes(DEFAULT_MINUTES),
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val follows: (URI) -> Boolean = ::gradleHost,
) : GradleDistributions.Download {
    private val client: HttpClient =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(CONNECT_SECONDS).coerceAtMost(deadline))
            .build()

    override fun get(
        uri: URI,
        to: Path,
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

    /** One request of [uri], its body written to [to] only on a 200, within [leftMs]. */
    private fun send(
        uri: URI,
        to: Path,
        leftMs: Long,
    ): HttpResponse<*> {
        val request =
            HttpRequest
                .newBuilder(uri)
                .timeout(Duration.ofMillis(leftMs))
                .GET()
                .build()
        val handler =
            HttpResponse.BodyHandler<Path?> { info ->
                if (info.statusCode() == OK) {
                    Limited(HttpResponse.BodySubscribers.ofFile(to), maxBytes)
                } else {
                    HttpResponse.BodySubscribers.replacing(null)
                }
            }
        val future = client.sendAsync(request, handler)
        return try {
            future.get(leftMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw IOException("the download took longer than $deadline", e)
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw IOException("interrupted while downloading $uri", e)
        } catch (e: ExecutionException) {
            throw e.cause as? IOException ?: IOException(e.cause?.message ?: e.toString(), e.cause)
        }
    }

    /** A body subscriber that stops [inner] once more than [limit] bytes came. */
    private class Limited(
        private val inner: HttpResponse.BodySubscriber<Path>,
        private val limit: Long,
    ) : HttpResponse.BodySubscriber<Path?> {
        private val body = CompletableFuture<Path?>()
        private var subscription: Flow.Subscription? = null
        private var count = 0L

        @Volatile private var over = false

        init {
            inner.body.whenComplete { path, error -> if (error != null) body.completeExceptionally(error) else body.complete(path) }
        }

        override fun getBody(): CompletionStage<Path?> = body

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            inner.onSubscribe(subscription)
        }

        override fun onNext(item: List<ByteBuffer>) {
            if (over) return
            count += item.sumOf { it.remaining().toLong() }
            if (count > limit) {
                over = true
                subscription?.cancel()
                val error = IOException("the download is larger than $limit bytes")
                body.completeExceptionally(error)
                inner.onError(error)
                return
            }
            inner.onNext(item)
        }

        override fun onError(throwable: Throwable) {
            if (!over) inner.onError(throwable)
        }

        override fun onComplete() {
            if (!over) inner.onComplete()
        }
    }

    companion object {
        /** The hosts a download of [GradleDistributions.HOST] goes through: its own and GitHub's release hosts. */
        val GRADLE_HOSTS =
            setOf(
                GradleDistributions.HOST,
                "github.com",
                "objects.githubusercontent.com",
                "release-assets.githubusercontent.com",
            )

        /** The deadline of one whole download. [GradleDistributions.STALE_PART] stays above it. */
        const val DEFAULT_MINUTES = 10L

        /** A Gradle distribution is about 130 MB, the `-all` one about 220 MB. */
        const val DEFAULT_MAX_BYTES = 512L * 1024 * 1024

        const val MAX_REDIRECTS = 5

        private const val CONNECT_SECONDS = 30L
        private const val OK = 200
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        /** An `https` URL of [GRADLE_HOSTS] at the default port, with no user info. */
        fun gradleHost(uri: URI): Boolean =
            uri.scheme == "https" && uri.host in GRADLE_HOSTS && uri.port in setOf(-1, 443) && uri.rawUserInfo == null
    }
}
