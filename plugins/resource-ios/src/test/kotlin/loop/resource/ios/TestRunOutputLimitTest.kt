package loop.resource.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TestRunOutputLimitTest {
    @Test
    fun `a short output is whole and in order`() {
        val output = TestRunOutput(half = 200)
        listOf("one", "", "y".repeat(150), "x").forEach(output::add)
        assertEquals("one\n\n${"y".repeat(150)}\nx\n", output.toString())
    }

    @Test
    fun `a long output keeps its first and its last lines, and says how many are gone`() {
        val output = TestRunOutput(half = 110)
        repeat(1_000) { output.add("line$it") }
        val lines = output.toString().trimEnd().lines()
        assertEquals("line0", lines.first())
        assertEquals(listOf("line998", "line999"), lines.takeLast(2))
        val kept = lines.size - 1
        assertEquals("loop: ${1_000 - kept} lines of output were dropped", lines[kept - 2])
    }

    @Test
    fun `a line longer than the limit does not take the last ones with it`() {
        val output = TestRunOutput(half = 60)
        output.add("y".repeat(100))
        output.add("end")
        assertEquals("loop: 1 lines of output were dropped\nend\n", output.toString())
    }

    @Test
    fun `many short lines are dropped as soon as long ones`() {
        val output = TestRunOutput(half = 48_000)
        repeat(1_000_000) { output.add("") }
        assertTrue(output.toString().length < 60_000)
    }
}
