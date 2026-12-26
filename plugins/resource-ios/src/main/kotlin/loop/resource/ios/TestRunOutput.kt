package loop.resource.ios

/**
 * The lines of a test run, which the app and the tests can print without end: the first [half] characters and the last ones,
 * where `xcodebuild` sums up the tests. A kept line counts for [LINE_COST] more, about what it takes beside its text, so
 * many short ones do not fill the memory. Safe to read while the run still writes.
 */
internal class TestRunOutput(
    private val half: Int = 4 * 1024 * 1024,
) {
    private val head = StringBuilder()
    private val tail = ArrayDeque<String>()
    private var tailLength = 0
    private var dropped = 0L

    @Synchronized
    fun add(line: String) {
        if (tail.isEmpty() && dropped == 0L && head.length + line.length < half) {
            head.append(line).append('\n')
            return
        }
        tail += line
        tailLength += line.length + LINE_COST
        while (tailLength > half && tail.isNotEmpty()) {
            tailLength -= tail.removeFirst().length + LINE_COST
            dropped++
        }
    }

    @Synchronized
    override fun toString(): String =
        buildString {
            append(head)
            if (dropped > 0) append("loop: ").append(dropped).append(" lines of output were dropped\n")
            tail.forEach { append(it).append('\n') }
        }

    private companion object {
        const val LINE_COST = 48
    }
}
