package loop.resource.ios

/**
 * The lines of a test run, which the app and the tests can print without end: the first [half] characters and the last ones,
 * where `xcodebuild` sums up the tests. Safe to read while the run still writes.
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
        tailLength += line.length + 1
        while (tailLength > half && tail.isNotEmpty()) {
            tailLength -= tail.removeFirst().length + 1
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
}
