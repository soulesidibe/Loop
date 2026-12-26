package loop.resource.ios

import kotlin.test.Test
import kotlin.test.assertEquals

class TestRunOutputLimitTest {
    @Test
    fun `a short output is whole and in order`() {
        val output = TestRunOutput(half = 10)
        listOf("one", "two", "three", "", "x").forEach(output::add)
        assertEquals("one\ntwo\nthree\n\nx\n", output.toString())
    }

    @Test
    fun `a long output keeps its first and its last lines, and says how many are gone`() {
        val output = TestRunOutput(half = 12)
        repeat(1_000) { output.add("line$it") }
        assertEquals("line0\nline1\nloop: 997 lines of output were dropped\nline999\n", output.toString())
    }

    @Test
    fun `a line longer than the limit does not take the last ones with it`() {
        val output = TestRunOutput(half = 12)
        output.add("y".repeat(100))
        output.add("end")
        assertEquals("loop: 1 lines of output were dropped\nend\n", output.toString())
    }
}
