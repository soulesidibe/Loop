package loop.cli.starter

import kotlin.test.Test
import kotlin.test.assertEquals

/** What a [ProjectType] reads of a TOML file. */
internal class TomlTest {
    private val quotes = "\"\"\""

    @Test
    fun `a string of several lines opens no table and no array`() {
        val toml =
            Toml(
                """
                |[tool.a]
                |text = $quotes [ not an array "quoted"
                |[tool.fake]
                |x = 1 # no comment
                |$quotes
                |literal = '''
                |[tool.other]
                |'''
                |[tool.b]
                |list = ["one", $quotes two$quotes] # a 'comment
                |last = 'yes'
                """.trimMargin(),
            )

        assertEquals(setOf("", "tool.a", "tool.b"), toml.tables)
        assertEquals(setOf("text", "literal"), toml.keys("tool.a"))
        assertEquals(listOf("one", " two"), toml.strings("tool.b", "list"))
        assertEquals(listOf("yes"), toml.strings("tool.b", "last"))
    }

    @Test
    fun `the strings of an array leave out those of an inline table`() {
        val toml = Toml("[dependency-groups]\ndev = [\n  {include-group = \"pytest-env\"}, # {\n  \"mypy\",\n  \"a; b == \\\"c\\\"\",\n]\n")

        assertEquals(listOf("mypy", "a; b == \"c\""), toml.strings("dependency-groups", "dev"))
    }

    @Test
    fun `a dotted key is a key of a table below, a quoted one is not`() {
        val toml = Toml("a.b.c = 1\n[project]\noptional.test = [\n  \"x\",\n]\n\"d.e\" = \"y\"\n[ \"tool\" . poetry ]\nz = 1\n")

        assertEquals(setOf("c"), toml.keys("a.b"))
        assertEquals(listOf("x"), toml.strings("project.optional", "test"))
        assertEquals(setOf("d.e"), toml.keys("project"))
        assertEquals(setOf("z"), toml.keys("tool.poetry"))
    }

    @Test
    fun `a broken file is read as far as it goes`() {
        assertEquals(setOf("", "a"), Toml("[a]\nb = [\n[c]\n").tables)
        assertEquals(emptySet(), Toml("b = $quotes\n= x\n").keys("b"))
    }
}
