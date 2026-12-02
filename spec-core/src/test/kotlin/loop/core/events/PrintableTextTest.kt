package loop.core.events

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-30 and Loop-179: text an agent supplied, made one printable line before a human reads it, and cut without
 * splitting a character.
 */
class PrintableTextTest {
    @Test
    fun `blank looking letters and symbols become a space, so a padded reason cannot look like a second line`() {
        val blanks = listOf('⠀', 'ㅤ', 'ᅟ', 'ᅠ', 'ﾠ')

        blanks.forEach { blank ->
            assertEquals("a b", PrintableText.oneLine("a$blank$blank${blank}b"), "U+%04X".format(blank.code))
            assertFalse(PrintableText.isPrintable("a${blank}b"), "U+%04X".format(blank.code))
        }
        assertTrue(PrintableText.isPrintable("make deploy-staging"))
    }

    @Test
    fun `a cut never ends inside a surrogate pair`() {
        val face = "😀"

        assertEquals("a", PrintableText.cut("a$face", 2))
        assertEquals("a$face", PrintableText.cut("a${face}b", 3))
        assertEquals("ab", PrintableText.cut("ab", 5))
        assertEquals("", PrintableText.cut(face, 1))
    }
}
