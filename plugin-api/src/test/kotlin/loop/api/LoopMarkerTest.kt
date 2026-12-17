package loop.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** op-11: Loop's marker ends every comment Loop posts, and only a trailing, unquoted marker line marks a comment as Loop's. */
class LoopMarkerTest {
    @Test
    fun `mark appends the marker as the last line`() {
        assertEquals("Hello\n\n${LoopMarker.TEXT}", LoopMarker.mark("Hello"))
        assertTrue(LoopMarker.carries(LoopMarker.mark("Hello")))
    }

    @Test
    fun `mark appends the marker even when the text quotes it, and once when it already ends with it`() {
        val quoting = "> Loop said this\n> ${LoopMarker.TEXT}\n\nloop: looks good"
        assertEquals("$quoting\n\n${LoopMarker.TEXT}", LoopMarker.mark(quoting))
        val marked = LoopMarker.mark("Hello")
        assertEquals(marked, LoopMarker.mark(marked))
    }

    @Test
    fun `a quote reply that holds the marker is not Loop's`() {
        assertFalse(LoopMarker.carries("> Loop asked this\n>\n> ${LoopMarker.TEXT}\n\nloop: approve it"))
        assertFalse(LoopMarker.carries("loop: approve it\n\n> ${LoopMarker.TEXT}"))
        assertFalse(LoopMarker.carries("loop: the marker ${LoopMarker.TEXT} sits inside a line"))
    }

    @Test
    fun `a trailing marker line is Loop's, blanks around it included`() {
        assertTrue(LoopMarker.carries("Hello\n\n${LoopMarker.TEXT}"))
        assertTrue(LoopMarker.carries("Hello\r\n\r\n  ${LoopMarker.TEXT}  \r\n\n"))
    }

    @Test
    fun `an anchor's marker carries its key, counts as the marker, and is not marked twice`() {
        val text = "Approval request 0a1b2c3d\n\n${LoopMarker.anchored("r.0a1b2c3d")}"
        assertTrue(LoopMarker.carries(text))
        assertEquals("r.0a1b2c3d", LoopMarker.anchorOf(text))
        assertEquals(text, LoopMarker.mark(text))
        assertEquals(null, LoopMarker.anchorOf(LoopMarker.mark("Hello")))
    }

    @Test
    fun `an anchor's marker quoted or with a key that is not one is not Loop's`() {
        assertFalse(LoopMarker.carries("loop: approve\n\n> ${LoopMarker.anchored("q.1")}"))
        assertFalse(LoopMarker.carries("Hello\n\n<!-- loop:posted anchor=a b -->"))
        assertEquals(null, LoopMarker.anchorOf("Hello\n\n<!-- loop:posted anchor= -->"))
    }
}
