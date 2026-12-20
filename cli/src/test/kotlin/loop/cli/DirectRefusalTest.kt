package loop.cli

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Loop-568: the JVM probe's direct connect counts as refused by the sandbox from its own output, with no denial line. */
class DirectRefusalTest {
    @Test
    fun `a direct connect that fails with Operation not permitted is the sandbox's refusal`() {
        assertNull(directRefusalProblem(1, "direct failed: java.net.SocketException: Operation not permitted\n"))
    }

    @Test
    fun `a direct connect that succeeds is not refused`() {
        assertContains(assertNotNull(directRefusalProblem(0, "direct connected\n")), "exited 0")
        assertContains(assertNotNull(directRefusalProblem(1, "direct connected\n")), "direct connected")
    }

    @Test
    fun `an exit 0 with the sandbox's error is not refused`() {
        assertNotNull(directRefusalProblem(0, "direct failed: java.net.SocketException: Operation not permitted\n"))
    }

    @Test
    fun `a direct connect that fails for another reason is not the sandbox's refusal`() {
        val problem = directRefusalProblem(1, "direct failed: java.net.SocketTimeoutException: Connect timed out\n")
        assertContains(assertNotNull(problem), "Operation not permitted")
    }
}
