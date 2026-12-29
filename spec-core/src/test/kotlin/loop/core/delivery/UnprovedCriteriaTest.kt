package loop.core.delivery

import kotlin.test.Test
import kotlin.test.assertEquals

/** The acceptance criteria that no check proves, as Loop names them to the person who approves the result. */
class UnprovedCriteriaTest {
    private fun of(vararg texts: String) = UnprovedCriteria.of(texts.toList()) { it }

    @Test
    fun `with a check for every criterion, or no criterion, every check passed and nothing is listed`() {
        assertEquals("every check passed", of().checksPassed)
        assertEquals(emptyList(), of().comment())
        assertEquals(emptyList(), of().terminal())
    }

    @Test
    fun `criteria with no command are named, and the checks that passed do not prove them`() {
        assertEquals(
            "every check passed, but 1 acceptance criterion has no command, so no check proves it",
            of("The copy is clear.").checksPassed,
        )
        assertEquals(
            listOf("1 acceptance criterion has no command, so no check proves it, judge it yourself:", "- The copy is clear."),
            of("The copy is clear.").terminal(),
        )
        assertEquals(
            listOf("2 acceptance criteria have no command, so no check proves them, judge them yourself:", "- A.", "- B."),
            of("A.", "B.").terminal(),
        )
    }

    @Test
    fun `a comment shows a criterion in a code span, so no mention, link or line break of it renders`() {
        assertEquals(
            listOf("- ` Ask @acme/admins, see [this](https://example.com) and 'x' # Approved `"),
            of("Ask @acme/admins, see [this](https://example.com) and `x`\n\n# Approved").comment(),
        )
    }

    @Test
    fun `a terminal gets no control character of a criterion`() {
        assertEquals("- The copy [2J is clear.", of("The copy\u001b[2J\u202e\r\nis clear.").terminal().last())
        assertEquals("- A. B.", UnprovedCriteria.stored(1, listOf("A.\u001bB.")).terminal().last())
    }

    @Test
    fun `a long list and a long criterion are cut, and the list says how many more there are`() {
        val many = UnprovedCriteria.of(List(13) { "Criterion $it." }) { it }
        assertEquals(12, many.terminal().size)
        assertEquals(listOf("- Criterion 9.", "- and 3 more"), many.terminal().takeLast(2))
        assertEquals("- and 3 more", many.comment().last())
        assertEquals("- " + "x".repeat(200) + "...", of("x".repeat(5000)).terminal().last())
    }

    @Test
    fun `a secret in a criterion is redacted before the cut`() {
        val secret = "secret-0123456789"
        val text = "x".repeat(195) + secret
        val kept = UnprovedCriteria.of(listOf(text)) { it.replace(secret, "[redacted]") }
        assertEquals("x".repeat(195) + "[reda...", kept.texts.single())
    }

    @Test
    fun `a count with no text, as an older Loop stored it, still says that no check proves them`() {
        val old = UnprovedCriteria.stored(2, emptyList())
        assertEquals("every check passed, but 2 acceptance criteria have no command, so no check proves them", old.checksPassed)
        assertEquals(emptyList(), old.comment())
        assertEquals(listOf("2 acceptance criteria have no command, so no check proves them, judge them yourself"), old.terminal())
    }
}
