package loop.core.channel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** op-04: the exact replies that decide a mid run approval request, and everything else, which decides nothing. */
class RequestReplyTest {
    @Test
    fun `the whole comment loop approve id approves, in any case and with blanks around`() {
        assertEquals(RequestReply.Approve("3f9a1c2e"), RequestReply.parse("loop: approve 3f9a1c2e"))
        assertEquals(RequestReply.Approve("3F9A1C2E"), RequestReply.parse("  LOOP:   Approve   3F9A1C2E \n"))
        assertEquals(RequestReply.Approve("3f9a1c2e"), RequestReply.parse("Loop:\napprove 3f9a1c2e"))
    }

    @Test
    fun `op-11 loop colon must end its word, so loop colon glued to a word is no reply`() {
        assertNull(RequestReply.parse("Loop:approve 3f9a1c2e"))
        assertNull(RequestReply.parse("loop:42 looks good"))
        assertNull(CommentAnswers.addressed("loop:foo"))
        assertEquals("", CommentAnswers.addressed("loop:"))
        assertEquals("looks good", CommentAnswers.addressed("  LOOP:\tlooks good"))
    }

    @Test
    fun `op-11 a no break space, as a phone pastes it, reads as a blank`() {
        assertEquals(RequestReply.Approve("3f9a1c2e"), RequestReply.parse("loop: approve 3f9a1c2e"))
        assertEquals(
            RequestReply.Deny("3f9a1c2e", "use the mirror"),
            RequestReply.parse("loop: deny 3f9a1c2e use the mirror"),
        )
    }

    @Test
    fun `loop approve id followed by more text is a remark`() {
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: approve 3f9a1c2e please"))
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: approve 3f9a1c2e."))
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: approve 3f9a1c2e\nbut not the next one"))
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: approve"))
    }

    @Test
    fun `loop deny id denies, with the reason after the id or none`() {
        assertEquals(RequestReply.Deny("3f9a1c2e", null), RequestReply.parse("loop: deny 3f9a1c2e"))
        assertEquals(RequestReply.Deny("3f9a1c2e", "not from an agent"), RequestReply.parse("Loop: DENY 3f9a1c2e not from an agent"))
        assertEquals(RequestReply.Deny("3f9a1c2e", "use the mirror"), RequestReply.parse("loop: deny 3f9a1c2e\n\n  use the mirror "))
    }

    @Test
    fun `the id of a denial is a whole word`() {
        assertEquals(RequestReply.Deny("3f9a1c2e2", null), RequestReply.parse("loop: deny 3f9a1c2e2"))
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: deny"))
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: denying 3f9a1c2e"))
    }

    @Test
    fun `the id of a denial ends at a blank or the end of the text, so a word glued to it makes a remark`() {
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: deny 3f9a1c2e-foo"))
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: deny 3f9a1c2e.foo"))
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: deny 3f9a1c2e, use the mirror"))
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: deny 3f9a1c2e: no"))
    }

    @Test
    fun `free text addressed to Loop is a remark, and a comment without the prefix is no reply`() {
        assertEquals(RequestReply.Remark, RequestReply.parse("loop: sure, go ahead"))
        assertNull(RequestReply.parse("approve 3f9a1c2e"))
        assertNull(RequestReply.parse("looks good, loop: approve 3f9a1c2e"))
        assertNull(RequestReply.parse("> loop: approve 3f9a1c2e"))
    }
}
