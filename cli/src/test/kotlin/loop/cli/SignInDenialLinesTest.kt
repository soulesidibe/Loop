package loop.cli

import loop.api.IncompleteDenialsException
import loop.api.SandboxDenial
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * m5-19, send back 6 of PR #218: `loop sign-in claude-code` says what the sandbox denied `claude auth login`, and says
 * so when the read of its denials was incomplete or failed, instead of dropping it.
 */
class SignInDenialLinesTest {
    private val tty = SandboxDenial("file-write-data", "/dev/tty")

    @Test
    fun `a complete read gives a line per denial`() {
        assertEquals(
            listOf("loop sign-in claude-code: the sandbox denied file-write-data on /dev/tty."),
            signInDenialLines(Result.success(listOf(tty))),
        )
    }

    @Test
    fun `an incomplete read gives the denials read, then says the list may miss some`() {
        val lines = signInDenialLines(Result.failure(IncompleteDenialsException("the log dropped 3 lines", listOf(tty))))

        assertEquals(
            listOf(
                "loop sign-in claude-code: the sandbox denied file-write-data on /dev/tty.",
                "loop sign-in claude-code: the sandbox's denials could not all be read, so this list may miss some: the log dropped 3 lines.",
            ),
            lines,
        )
    }

    @Test
    fun `a failed read says so`() {
        assertEquals(
            listOf("loop sign-in claude-code: the sandbox's denials could not all be read, so this list may miss some: log show failed."),
            signInDenialLines(Result.failure(IllegalStateException("log show failed"))),
        )
    }
}
