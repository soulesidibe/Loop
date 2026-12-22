package loop.core.verify

import loop.core.workflow.DenyGuard
import loop.core.workflow.NamedTestLanguages
import loop.core.workflow.TestLanguage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** The languages a workflow names in `guards.languages`: Java, JavaScript with TypeScript, and Python. No git. */
class NamedTestLanguagesTest {
    /** The guards on one test file at [path], read with the built in languages and [language]. */
    private class Guarded(
        private val language: TestLanguage,
        private val path: String,
    ) {
        fun find(
            old: String?,
            new: String?,
            vararg deny: DenyGuard,
        ): List<String> {
            val file = TestFile(path.takeIf { old != null }, old, path.takeIf { new != null }, new)
            return DenyGuards.find(deny.toList(), TestLanguage.BUILT_IN + language, listOf(file)).map { it.message }
        }

        /** The names of the tests [text] holds, read from the finding of the deleted file. */
        fun tests(text: String): List<String> {
            val finding = find(text, null, DenyGuard.DELETED_TESTS).singleOrNull() ?: return emptyList()
            return finding
                .substringAfter("tests: ", finding.substringAfter("test: "))
                .removeSuffix(")")
                .split(", ")
        }

        fun assertSkips(vararg lines: String) =
            lines.forEach { line ->
                assertEquals(listOf("added a skip to $path: $line"), find("\n", "$line\n", DenyGuard.ADDED_SKIPS).distinct(), line)
            }

        fun assertNoSkips(vararg lines: String) =
            lines.forEach { line -> assertEquals(emptyList(), find("\n", "$line\n", DenyGuard.ADDED_SKIPS), line) }

        fun assertAssertions(vararg lines: String) =
            lines.forEach { line ->
                assertTrue(find("$line\n", "\n", DenyGuard.WEAKER_ASSERTIONS).singleOrNull().orEmpty().endsWith(line), line)
            }

        fun assertNoAssertions(vararg lines: String) =
            lines.forEach { line -> assertEquals(emptyList(), find("$line\n", "\n", DenyGuard.WEAKER_ASSERTIONS), line) }

        fun assertFiles(
            tests: List<String>,
            others: List<String>,
        ) {
            val globs = ProtectedPaths(language.files)
            tests.forEach { assertNotNull(globs.match(it), "$it is a test file") }
            others.forEach { assertNull(globs.match(it), "$it is not a test file") }
        }
    }

    // java

    private val javaPath = "app/src/test/java/calc/CalcTest.java"
    private val java = Guarded(NamedTestLanguages.JAVA, javaPath)

    @Test
    fun `java reads the test files of Gradle, Android and Maven`() {
        java.assertFiles(
            tests = listOf(javaPath, "app/src/androidTest/java/calc/Ui.java", "src/integrationTest/java/A.java", "calc/CalcTests.java"),
            others = listOf("app/src/main/java/calc/Calc.java", "app/src/test/kotlin/CalcTest.kt", "app/src/main/java/Latest.java"),
        )
    }

    @Test
    fun `java finds the tests of JUnit 4, JUnit 5 and TestNG`() {
        val text =
            """
            |import org.junit.jupiter.api.Test;
            |
            |@Tag("fast")
            |public class CalcTest {
            |    @Test
            |    public void adds() throws Exception { assertEquals(4, add(2, 2)); }
            |
            |    @Test void dividesByTwo() {}
            |
            |    @Test(expected = IllegalArgumentException.class, timeout = 10)
            |    public void refuses() {}
            |
            |    @ParameterizedTest(name = "a :) smile")
            |    @CsvSource({"1, 2", "3, 4"})
            |    void rows(int a, int b) {}
            |
            |    @org.junit.jupiter.api.RepeatedTest(3)
            |    @DisplayName("repeats (often)")
            |    protected final void repeats() {}
            |
            |    @TestFactory
            |    Stream<Map<String, DynamicTest>> dynamic() { return null; }
            |
            |    @Test
            |    public <T extends Number> void generic() {}
            |
            |    @Test
            |    default void inherited() {}
            |
            |    @BeforeEach
            |    void setUp() {}
            |
            |    private int helper() { return 1; }
            |}
            """.trimMargin()

        assertEquals(
            listOf("adds", "dividesByTwo", "refuses", "rows", "repeats", "dynamic", "generic", "inherited"),
            java.tests(text),
        )
        // Without its annotation JUnit does not run it, whatever its name.
        assertEquals(emptyList(), java.tests("class CalcTest {\n    public void testAdds() {}\n}\n"))
        assertEquals(
            listOf("removed test dividesByTwo from $javaPath"),
            java.find(text, text.replace("@Test void dividesByTwo", "void dividesByTwo"), DenyGuard.DELETED_TESTS),
        )
    }

    @Test
    fun `java finds skips and assertions`() {
        java.assertSkips(
            "@Disabled(\"flaky\")",
            "@DisabledOnOs(OS.MAC)",
            "@Ignore",
            "@org.junit.Ignore(\"later\")",
            "@Test(enabled = false)",
            "@Test(groups = \"slow\", enabled=false)",
            "@Test(description = \"adds :)\", groups = names(\"a\"), enabled = false)",
            "throw new SkipException(\"later\");",
        )
        java.assertNoSkips(
            "import org.junit.jupiter.api.Disabled;",
            "@Test(enabled = true)",
            "@Test() void adds() { config.enabled = false; }",
            "@Test(description = \"enabled = false\")",
            "boolean ignored = true;",
        )
        java.assertAssertions(
            "assertEquals(4, add(2, 2));",
            "Assertions.assertThrows(Error.class, () -> run());",
            "assertThat(sum).isEqualTo(4);",
            "assert sum == 4 : \"sum\";",
            "fail(\"not reached\");",
            "verify(mock, times(2)).call();",
            "verifyNoMoreInteractions(mock);",
            "mvc.perform(get(\"/\")).andExpect(status().isOk());",
            "client.get().exchange().expectStatus().isOk();",
        )
        java.assertNoAssertions(
            "import static org.junit.Assert.assertEquals;",
            "import org.assertj.core.api.Assertions;",
            "int asserted = 1;",
        )
    }

    // javascript

    private val tsPath = "src/calc.test.ts"
    private val js = Guarded(NamedTestLanguages.JAVASCRIPT, tsPath)

    @Test
    fun `javascript reads JavaScript and TypeScript test files`() {
        js.assertFiles(
            tests =
                listOf(
                    tsPath,
                    "calc.spec.js",
                    "web/src/App.test.tsx",
                    "src/calc.test.mts",
                    "src/calc.spec.cjs",
                    "src/__tests__/calc.jsx",
                    "test/calc.js",
                    "packages/a/tests/deep/calc.ts",
                    "e2e/login.cy.ts",
                    "src/calc-test.mjs",
                    "src/calc_test.ts",
                    "test.js",
                ),
            others = listOf("src/calc.ts", "src/latest.js", "src/contest.ts", "jest.config.js", "test/data.json", "src/testing/tool.ts"),
        )
    }

    @Test
    fun `javascript finds the tests of Jest, Vitest, Mocha, node test, Playwright, Deno and QUnit`() {
        val text =
            """
            |import { test, expect } from 'vitest';
            |describe('calc', () => {
            |  it('adds', () => { expect(add(2, 2)).toBe(4); });
            |  test("divides by two", async () => {});
            |  it(
            |    `takes ${'$'}{n}`,
            |    () => {},
            |  );
            |  it.each([[1, 2], [f(3), g(h(4))]])('row %i', (a, b) => {});
            |  test.each`
            |    a | b
            |    ${'$'}{1} | ${'$'}{2}
            |  `('table ${'$'}a', () => {});
            |  test.concurrent('at once', async () => {});
            |  it.concurrent.each([1])('many %i', () => {});
            |  test.skipIf(isMac())('on Linux', () => {});
            |  it('it\'s quoted', () => {});
            |  it(title, () => {});
            |  specify('mocha', () => {});
            |  await t.test('a subtest', () => {});
            |  st.test('a tape subtest', () => {});
            |});
            |Deno.test('deno', () => {});
            |QUnit.test('qunit', () => {});
            |QUnit.only('qunit only', () => {});
            |Deno.test({ name: 'deno object', ignore: true, fn() {} });
            |Deno.test({
            |  permissions: { read: true },
            |  name: "deno lines",
            |  fn() {},
            |});
            |Deno.test(async function denoFunction() {});
            |it.each<Row>(rows)('typed %s', (row) => {});
            |it.each<{
            |  a: number;
            |  run: (a: number) => Array<string>;
            |}>([{ a: 1, run }])('typed lines %s', () => {});
            |test<Context>('typed context', ({ db }) => {});
            |it(title.long, { timeout: 5 }, () => {});
            |test.skip(isFlaky, 'reason');
            |test.fixme(true, "reason");
            |test.describe('a group', () => {});
            |test.beforeEach(async () => {});
            |/ab/.test('abc');
            |pattern.test("abc");
            |submit('form');
            """.trimMargin()

        assertEquals(
            listOf(
                "adds",
                "divides by two",
                "takes ${'$'}{n}",
                "row %i",
                "table ${'$'}a",
                "at once",
                "many %i",
                "on Linux",
                "it\\'s quoted",
                "title",
                "mocha",
                "a subtest",
                "a tape subtest",
                "deno",
                "qunit",
                "qunit only",
                "deno object",
                "deno lines",
                "denoFunction",
                "typed %s",
                "typed lines %s",
                "typed context",
                "title.long",
            ),
            js.tests(text),
        )
    }

    @Test
    fun `in javascript a test that only changes its quotes stays, and one that is skipped is a skip, not a deletion`() {
        val old = "it('adds', () => {});\n"
        assertEquals(emptyList(), js.find(old, "it(\"adds\", () => {});\n", *DenyGuard.entries.toTypedArray()))
        listOf("it.skip('adds', () => {});", "xit('adds', () => {});", "it.only('adds', () => {});").forEach { line ->
            assertEquals(
                listOf("added a skip to $tsPath: $line"),
                js.find(old, "$line\n", *DenyGuard.entries.toTypedArray()),
            )
        }
        assertEquals(
            listOf("removed test adds from $tsPath"),
            js.find(old, "// it('adds', () => {});\n", DenyGuard.DELETED_TESTS),
        )
    }

    @Test
    fun `in javascript a Playwright skip that is removed deletes no test`() {
        listOf("test.skip(isFlaky, 'reason');", "test.fixme(true, 'reason');", "test.skip(isMac, `on ${'$'}{os}`);").forEach { line ->
            val old = "test('adds', async () => {\n  $line\n  expect(1).toBe(1);\n});\n"
            assertEquals(emptyList(), js.find(old, old.replace("  $line\n", ""), *DenyGuard.entries.toTypedArray()), line)
        }
    }

    @Test
    fun `javascript finds skips, a focused test too since it stops the others`() {
        js.assertSkips(
            "it.skip('adds', () => {});",
            "test.skip(browserName === 'firefox', 'later');",
            "describe.skip('calc', () => {",
            "describe.only('calc', () => {",
            "test.concurrent.skip('adds', () => {});",
            "it.skip.each([1])('adds %i', () => {});",
            "test.describe.skip('calc', () => {",
            "it.todo('adds');",
            "test.skipIf(isMac())('adds', () => {});",
            "describe.runIf(isMac())('calc', () => {",
            "test.fixme('adds', async () => {});",
            "test.failing('adds', () => {});",
            "xit('adds', () => {});",
            "xdescribe('calc', () => {",
            "fit('adds', () => {});",
            "fdescribe('calc', () => {",
            "this.skip();",
            "t.skip('later');",
            "test('adds', { skip: true }, () => {});",
            "test('adds', { concurrency: 1, todo: 'later' }, () => {});",
            "test('adds', { only: true }, () => {});",
            "test('adds', { skip: false, only: true }, () => {});",
            "test({ skip: true }, () => {});",
            "describe('calc', { skip: 'later' }, () => {",
            "Deno.test({ name: 'adds', ignore: true, fn() {} });",
            "Deno.test.ignore('adds', () => {});",
            "QUnit.skip('adds', () => {});",
            "QUnit.only('adds', () => {});",
            "QUnit.todo('adds', () => {});",
            "QUnit.module.skip('calc', () => {",
        )
        js.assertNoSkips(
            "it('skips the header', () => {});",
            "const rows = await db.user.findMany({ skip: 10, take: 5 });",
            "stream.skip(2);",
            "test('adds', { skip: false }, () => {});",
            "const item = { todo: 'buy milk' };",
            "login({ only: 'admin' });",
            "expect(parse('--skip')).toEqual({ skip: true });",
            "  skip: true,",
            "test('reads options', () => { run({ skip: true }); });",
            "test('takes { skip: true }', () => {});",
            "const model = fit(data);",
            "expect(list.only).toBe(1);",
        )
    }

    @Test
    fun `javascript finds the assertions of its frameworks`() {
        js.assertAssertions(
            "expect(add(2, 2)).toBe(4);",
            "await expect(page).toHaveTitle('Calc');",
            "expect.soft(value).toBe(1);",
            "expect.assertions(2);",
            "expectTypeOf(value).toBeString();",
            "expect<number>(value).toBe(1);",
            "assert(value);",
            "assert.strictEqual(value, 1);",
            "assert.strict.equal(value, 1);",
            "assertEquals(value, 1);",
            "strictEqual(value, 1);",
            "deepStrictEqual(value, [1]);",
            "value.should.equal(1);",
            "cy.get('button').should('be.visible');",
            "await request(app).get('/').expect(200);",
            "t.is(value, 1);",
            "t.deepEqual(value, [1]);",
            "st.equal(value, 1);",
            "util.assertEqual<Value, Array<string>>(true);",
        )
        js.assertNoAssertions(
            "import assert from 'node:assert/strict';",
            "import { expect } from 'vitest';",
            "const expected = 4;",
            "unexpected(1);",
        )
    }

    // python

    private val pyPath = "tests/test_calc.py"
    private val python = Guarded(NamedTestLanguages.PYTHON, pyPath)

    @Test
    fun `python reads the test files of pytest, unittest and Django`() {
        python.assertFiles(
            tests = listOf(pyPath, "test_calc.py", "pkg/calc_test.py", "pkg/tests/unit/helpers.py", "tests/conftest.py", "shop/tests.py"),
            others = listOf("pkg/calc.py", "pkg/latest.py", "pkg/contest.py", "pkg/testing.py", "tests/data.json"),
        )
    }

    @Test
    fun `python finds the tests of pytest and unittest`() {
        val text =
            """
            |import pytest
            |
            |def test_adds():
            |    assert add(2, 2) == 4
            |
            |@pytest.mark.parametrize("a", [1, 2])
            |async def test_rows(a):
            |    pass
            |
            |class TestCalc(unittest.TestCase):
            |    def setUp(self): pass
            |
            |    def testDivides(self):
            |        self.assertEqual(divide(4, 2), 2)
            |
            |    def test_multiplies(self) -> None: ...
            |
            |def helper(): return test_adds()
            """.trimMargin()

        assertEquals(listOf("test_adds", "test_rows", "testDivides", "test_multiplies"), python.tests(text))
        listOf("def _test_adds():", "# def test_adds():", "def adds():").forEach { line ->
            assertEquals(
                listOf("removed test test_adds from $pyPath"),
                python.find(text, text.replace("def test_adds():", line), DenyGuard.DELETED_TESTS),
                line,
            )
        }
    }

    @Test
    fun `python finds skips and assertions`() {
        python.assertSkips(
            "@pytest.mark.skip",
            "@pytest.mark.skipif(sys.platform == \"win32\", reason=\"later\")",
            "@pytest.mark.xfail",
            "@mark.skip",
            "pytestmark = pytest.mark.skip(\"later\")",
            "pytest.param(1, marks=pytest.mark.xfail),",
            "pytest.skip(\"later\")",
            "np = pytest.importorskip(\"numpy\")",
            "@unittest.skip(\"later\")",
            "@unittest.skipUnless(HAS_DB, \"later\")",
            "@unittest.expectedFailure",
            "@skipIf(True, \"later\")",
            "self.skipTest(\"later\")",
            "raise unittest.SkipTest(\"later\")",
            "raise SkipTest",
            "__test__ = False",
        )
        python.assertNoSkips(
            "def test_skips_the_header():",
            "from unittest import skip, SkipTest",
            "rows = query.skip(10)",
            "@pytest.mark.slow",
        )
        python.assertAssertions(
            "assert add(2, 2) == 4",
            "if ready: assert value",
            "self.assertEqual(value, 4)",
            "self.fail(\"not reached\")",
            "mock.assert_called_once_with(1)",
            "np.testing.assert_allclose(a, b)",
            "with pytest.raises(ValueError):",
            "pytest.fail(\"not reached\")",
        )
        python.assertNoAssertions("from numpy.testing import assert_allclose", "# assert value", "asserted = 1", "value = add(2, 2)")
    }

    // bounded work

    @Test
    fun `the named languages read long and hostile input with no stack overflow, quickly`() {
        val inputs =
            listOf(
                "@Test(" + "x".repeat(16_000) + ")\nvoid a() {}",
                "@Test @CsvSource(" + "(a)".repeat(4_000) + ") void a() {}",
                "@Test @CsvSource({" + "\"a)\", ".repeat(4_000) + "}) void a() {}",
                "@Test\n" + "@Tag(\"x\")\n".repeat(4_000) + "void a() {}",
                "@Test " + "a".repeat(16_000),
                "@Test Map<" + "<a>".repeat(4_000),
                "it" + ".skip".repeat(4_000) + "('a')",
                "it" + ".a".repeat(4_000) + ".skip",
                "it.each(" + "(".repeat(8_000),
                "it.each([" + "[1, (2)], ".repeat(4_000) + "])('a')",
                "it.each`" + "a | b\n".repeat(4_000) + "`('a')",
                "it('" + "\\'".repeat(8_000) + "')",
                "it(" + "\"a".repeat(8_000),
                "it( ".repeat(4_000),
                "it.each" + "<a".repeat(8_000),
                "it.each<" + "{ a: () => <b> }, ".repeat(1_000) + ">([])('a')",
                "Deno.test({ ".repeat(1_500),
                "Deno.test({" + "a: {}, ".repeat(4_000) + "name: 'a'",
                "test('a', " + "{ a: 1 }, ".repeat(400),
                "test({ ".repeat(500),
                "@Test(" + "a(b), ".repeat(600) + "enabled = false)",
                "@Test(".repeat(600),
                "assert" + ".a".repeat(8_000),
                "expect<" + "expect<".repeat(4_000),
                "@" + "a.".repeat(8_000) + "skip",
                "def ".repeat(4_000) + "test",
                "assert".repeat(4_000),
                " ".repeat(16_000) + "def test_a",
            )
        val took =
            measureTime {
                NamedTestLanguages.ALL.forEach { language ->
                    listOfNotNull(language.test, language.skip, language.assertion).forEach { pattern ->
                        val regex = Regex(pattern, RegexOption.MULTILINE)
                        inputs.forEach { input -> regex.findAll(input).count() }
                    }
                }
            }
        assertTrue(took < 5.seconds, "took $took")
    }
}
