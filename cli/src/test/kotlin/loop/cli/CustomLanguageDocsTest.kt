package loop.cli

import loop.cli.starter.CustomTool
import loop.core.verify.DenyGuards
import loop.core.verify.ProtectedPaths
import loop.core.verify.TestFile
import loop.core.workflow.CheckConfig
import loop.core.workflow.DenyGuard
import loop.core.workflow.TestLanguage
import loop.core.workflow.WorkflowConfig
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** `docs/custom-language.md`: each of its examples loads, and the patterns of Zig, Elixir and Python find what they should. */
internal class CustomLanguageDocsTest : InitCommandFixture() {
    private val docs: Path =
        Path
            .of(System.getProperty("loop.rootWorkflow") ?: fail("system property loop.rootWorkflow is not set"))
            .parent
            .resolve("docs")

    private val page = docs.resolve("custom-language.md").readText()

    /** The YAML examples after [heading], up to the next one of any level. */
    private fun examples(heading: String): List<String> {
        // Two # and a space: a script in an example starts with #!, and a comment with one #.
        val section = page.substringAfter("\n$heading\n", "").split(HEADING).first()
        return YAML
            .findAll(section)
            .map { it.groupValues[1] }
            .toList()
            .ifEmpty { fail("no example under $heading") }
    }

    /** The config of a workflow that has the parts of [example] in place of those `loop init` writes. */
    private fun load(example: String): WorkflowConfig {
        val sandbox = if ("sandbox:" in example) "" else "sandbox:\n  kind: seatbelt\n"
        workflow.writeText(
            "---\ntracker:\n  kind: files\n  provider:\n    dir: issues\n  active_states: [todo]\n  terminal_states: [done]\n" +
                "workspace:\n  root: ../workspaces\n  git: clone\nrunner:\n  kind: claude-code\nrunners:\n  claude-code:\n" +
                "    command: claude\n$sandbox$example---\nWork on {{ issue.identifier }}.\n",
        )
        assertLoads(MAC)
        return host(MAC)
            .workflowLoader()
            .load(workflow)
            .getOrThrow()
            .config
    }

    private fun language(
        heading: String,
        name: String,
    ): TestLanguage {
        val kinds = assertNotNull(load(examples(heading).single()).kinds)
        val policy =
            kinds.code.checks
                .filterIsInstance<CheckConfig.DiffPolicy>()
                .single()
        assertEquals(DenyGuard.entries, policy.deny)
        return policy.languages.single { it.name == name }
    }

    private fun TestLanguage.find(
        old: String,
        new: String?,
        guard: DenyGuard,
    ): List<String> {
        val path = PATHS.getValue(name)
        return DenyGuards
            .find(
                listOf(guard),
                listOf(this),
                listOf(TestFile(path, old, path.takeIf { new != null }, new)),
            ).map { it.message }
    }

    @Test
    fun `every example of the page loads`() {
        gitRepository()
        val all = YAML.findAll(page).map { it.groupValues[1] }.toList()

        assertTrue(all.size >= 7, "${all.size} examples")
        all.forEach(::load)
    }

    @Test
    fun `loop init links the page, and writes the example of the page`() {
        assertTrue(CustomTool.DOCS.endsWith("/docs/custom-language.md"), CustomTool.DOCS)
        assertContains(docs.resolveSibling("README.md").readText(), "(docs/custom-language.md)")
        val example = examples("## 4. The test patterns").single()
        val setting = { line: String -> line.startsWith("#") && !line.startsWith("# ") && "# Java" !in line }
        CustomTool.testsExample().filter(setting).forEach { assertContains(example, "        ${it.removePrefix("#")}\n") }
        CustomTool.guardsExample(null).filter(setting).forEach { assertContains(example, "      ${it.removePrefix("#")}\n") }
    }

    @Test
    fun `the patterns of Zig`() {
        gitRepository()
        val zig = language("### Zig", "zig")
        val text =
            """
            |const std = @import("std");
            |// test "not this one" {
            |test "adds" {
            |    try std.testing.expectEqual(5, add(2, 3));
            |}
            |
            |test add {
            |    try expect(add(1, 1) == 2);
            |}
            |
            """.trimMargin()

        assertEquals(listOf("deleted test file src/calc.zig (2 tests: \"adds\", add)"), zig.find(text, null, DenyGuard.DELETED_TESTS))
        assertEquals(1, zig.find("\n", "    return error.SkipZigTest;\n", DenyGuard.ADDED_SKIPS).size)
        assertEquals(1, zig.find(text, "test \"adds\" {\n}\ntest add {\n}\n", DenyGuard.WEAKER_ASSERTIONS).size)
        assertEquals(emptyList(), zig.find("const expected = 3;\n", "\n", DenyGuard.WEAKER_ASSERTIONS))
    }

    @Test
    fun `the patterns of Elixir`() {
        gitRepository()
        val elixir = language("### Elixir", "elixir")
        val text =
            """
            |defmodule CalcTest do
            |  use ExUnit.Case
            |
            |  # test "not this one" do
            |  test "adds", %{one: one} do
            |    assert Calc.add(one, 2) == 3
            |  end
            |
            |  property "is commutative" do
            |    refute Calc.add(1, 2) == 4
            |  end
            |end
            |
            """.trimMargin()

        assertEquals(
            listOf("deleted test file test/calc_test.exs (2 tests: adds, is commutative)"),
            elixir.find(text, null, DenyGuard.DELETED_TESTS),
        )
        for (skip in listOf("  @tag :skip", "  @tag skip: \"later\"", "  @moduletag :skip", "  @describetag :skip")) {
            assertEquals(1, elixir.find("\n", "$skip\n", DenyGuard.ADDED_SKIPS).size, skip)
        }
        assertEquals(emptyList(), elixir.find("\n", "  @tag :slow\n", DenyGuard.ADDED_SKIPS))
        assertEquals(1, elixir.find("    assert_raise Error, fn -> run() end\n", "\n", DenyGuard.WEAKER_ASSERTIONS).size)
        val files = ProtectedPaths(elixir.files)
        assertNotNull(files.match("test/calc_test.exs"))
        assertNotNull(files.match("apps/web/test/web/page_test.exs"))
        assertNull(files.match("lib/calc.ex"))
        assertNull(files.match("test/test_helper.exs"))
    }

    @Test
    fun `a map replaces the patterns of a language that Loop knows`() {
        gitRepository()
        val python = language("## Change the patterns of a language that Loop knows", "python")

        assertEquals(1, python.find("    check_sum(3)\n", "\n", DenyGuard.WEAKER_ASSERTIONS).size)
        val text = "async def test_adds():\n    pass\n\ndef test_other():\n    pass\n"
        assertEquals(
            listOf("deleted test file tests/test_calc.py (2 tests: test_adds, test_other)"),
            python.find(text, null, DenyGuard.DELETED_TESTS),
        )
        assertEquals(1, python.find("\n", "@pytest.mark.skipif(True)\n", DenyGuard.ADDED_SKIPS).size)
    }

    private companion object {
        val YAML = Regex("""(?m)^```yaml\n([\s\S]*?)^```$""")
        val HEADING = Regex("""\n##+ """)
        val PATHS = mapOf("zig" to "src/calc.zig", "elixir" to "test/calc_test.exs", "python" to "tests/test_calc.py")
    }
}
