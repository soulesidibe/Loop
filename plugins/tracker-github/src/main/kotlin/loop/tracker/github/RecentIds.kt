package loop.tracker.github

/**
 * op-16: the last [max] ids added, the oldest forgotten first, so a set fed for the life of a process never outgrows
 * [max]. Safe to share between threads.
 */
internal class RecentIds(
    private val max: Int,
) {
    init {
        require(max > 0) { "max must be positive, got $max" }
    }

    private val ids =
        object : LinkedHashMap<String, Unit>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean = size > max
        }

    @Synchronized
    operator fun plusAssign(id: String) {
        ids[id] = Unit
    }

    @Synchronized
    operator fun contains(id: String): Boolean = id in ids

    /** The number of ids kept, [max] at most. */
    @get:Synchronized
    val size: Int get() = ids.size
}
