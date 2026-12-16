package loop.core.channel

import loop.core.waiting.Asks
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** op-07: the line that mentions `channel.approvers` in a comment that waits for them. */
class ApproverMentionsTest {
    @Test
    fun `op-07 each approver is mentioned once, in the order written`() {
        assertEquals("For the approvers: @alice, @Bob-2.", ApproverMentions.line(listOf(" alice ", "Bob-2")))
    }

    @Test
    fun `op-07 no approvers written, the token's owner, mention no one`() {
        assertNull(ApproverMentions.line(null))
        assertNull(ApproverMentions.line(emptyList()))
        assertEquals("text", ApproverMentions.appended("text", null))
    }

    @Test
    fun `op-07 a question anchor ends with how to answer, then the mention`() {
        assertEquals("Which one?\n\n${Asks.HOW_TO_ANSWER}\n\nFor the approvers: @alice.", Asks.anchorText("Which one?", listOf("alice")))
        assertEquals("Which one?\n\n${Asks.HOW_TO_ANSWER}", Asks.anchorText("Which one?"))
    }
}
