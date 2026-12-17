package loop.tracker.github

import loop.api.ThreadComment
import java.net.URI

/**
 * op-16: the pages of the comment threads [GitHubComments.read] last read, with each page's `ETag`, by the URL of the
 * first page, `since` included, so the next poll of a thread asks GitHub whether each page changed. It keeps the
 * [max] threads read last, the one read longest ago forgotten first.
 */
internal class CommentCache(
    private val max: Int = MAX_THREADS,
) {
    init {
        require(max > 0) { "max must be positive, got $max" }
    }

    /** One page as last read: its [url], GitHub's [etag] if it gave one, its [comments] and the [next] page, if any. */
    class Page(
        val url: String,
        val etag: String?,
        val comments: List<ThreadComment>,
        val next: URI?,
    )

    private val threads =
        object : LinkedHashMap<String, List<Page>>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Page>>?): Boolean = size > max
        }

    /** The pages of the thread whose first page is [first], empty when none is kept. */
    @Synchronized
    fun pages(first: String): List<Page> = threads[first].orEmpty()

    /** Keeps [pages] as the thread whose first page is [first]. */
    @Synchronized
    fun keep(
        first: String,
        pages: List<Page>,
    ) {
        threads[first] = pages
    }

    /** Forgets every read of the thread at [thread], whatever its query, such as after Loop posted on it. */
    @Synchronized
    fun forget(thread: String) {
        threads.keys.removeAll { it == thread || it.startsWith("$thread?") }
    }

    /** The number of threads kept. */
    @get:Synchronized
    val size: Int get() = threads.size

    companion object {
        /** The most threads kept, each the comments of one wait's window at most, mostly a page. */
        const val MAX_THREADS: Int = 1_000

        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
    }
}
