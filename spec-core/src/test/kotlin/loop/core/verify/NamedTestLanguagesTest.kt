package loop.core.verify

import loop.core.workflow.DenyGuard
import loop.core.workflow.TestLanguage
import loop.core.workflow.TestLanguages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** The languages a workflow names in `guards.languages`: Java, JavaScript with TypeScript, and Python. No git. */
class NamedTestLanguagesTest {
    private fun find(
        language: TestLanguage,
        path: String,
        old: String?,
        new: String?,
        vararg deny: DenyGuard,
    ): List<String> {
        val file = TestFile(path.takeIf { old != null }, old, path.takeIf { new != null }, new)
        return DenyGuards.find(deny.toList(), TestLanguage.BUILT_IN + language, listOf(file)).map { it.message }
    }

    /** The names of the tests [text] holds, read from the finding of the deleted file. */
    private fun tests(
        language: TestLanguage,
        path: String,
        text: String,
    ): List<String> {
        val finding = find(language, path, text, null, DenyGuard.DELETED_TESTS).singleOrNull() ?: return emptyList()
        return finding
            .substringAfter("tests: ", finding.substringAfter("test: "))
            .removeSuffix(")")
            .split(", ")
    }

    private fun assertSkips(
        language: TestLanguage,
        path: String,
        lines: List<String>,
    ) = lines.forEach { line ->
        assertEquals(listOf("added a skip to $path: $line"), find(language, path, "\n", "$line\n", DenyGuard.ADDED_SKIPS).distinct(), line)
    }

    private fun assertNoSkips(
        language: TestLanguage,
        path: String,
        lines: List<String>,
    ) = lines.forEach { line -> assertEquals(emptyList(), find(language, path, "\n", "$line\n", DenyGuard.ADDED_SKIPS), line) }

    private fun assertAssertions(
        language: TestLanguage,
        path: String,
        lines: List<String>,
    ) = lines.forEach { line ->
        assertTrue(find(language, path, "$line\n", "\n", DenyGuard.WEAKER_ASSERTIONS).singleOrNull().orEmpty().endsWith(line), line)
    }

    private fun assertNoAssertions(
        language: TestLanguage,
        path: String,
        lines: List<String>,
    ) = lines.forEach { line -> assertEquals(emptyList(), find(language, path, "$line\n", "\n", DenyGuard.WEAKER_ASSERTIONS), line) }

    private fun assertFiles(
        language: TestLanguage,
        tests: List<String>,
        others: List<String>,
    ) {
        val globs = ProtectedPaths(language.files)
        tests.forEach { assertNotNull(globs.match(it), "$it is a test file") }
        others.forEach { assertNull(globs.match(it), "$it is not a test file") }
    }

    // java

    private val java = TestLanguages.JAVA
    private val javaPath = "app/src/test/java/calc/CalcTest.java"

    @Test
    fun `java reads the test files of Gradle, Android and Maven`() {
        assertFiles(
            java,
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
            |    @BeforeEach
            |    void setUp() {}
            |
            |    private int helper() { return 1; }
            |}
            """.trimMargin()

        assertEquals(
            listOf("adds", "dividesByTwo", "refuses", "rows", "repeats", "dynamic", "generic"),
            tests(java, javaPath, text),
        )
        // Without its annotation JUnit does not run it, whatever its name.
        assertEquals(emptyList(), tests(java, javaPath, "class CalcTest {\n    public void testAdds() {}\n}\n"))
        assertEquals(
            listOf("removed test dividesByTwo from $javaPath"),
            find(java, javaPath, text, text.replace("@Test void dividesByTwo", "void dividesByTwo"), DenyGuard.DELETED_TESTS),
        )
    }

    @Test
    fun `java finds skips and assertions`() {
        assertSkips(
            java,
            javaPath,
            listOf(
                "@Disabled(\"flaky\")",
                "@DisabledOnOs(OS.MAC)",
                "@Ignore",
                "@org.junit.Ignore(\"later\")",
                "@Test(enabled = false)",
                "@Test(groups = \"slow\", enabled=false)",
                "throw new SkipException(\"later\");",
            ),
        )
        assertNoSkips(java, javaPath, listOf("import org.junit.jupiter.api.Disabled;", "@Test(enabled = true)", "boolean ignored = true;"))
        assertAssertions(
            java,
            javaPath,
            listOf(
                "assertEquals(4, add(2, 2));",
                "Assertions.assertThrows(Error.class, () -> run());",
                "assertThat(sum).isEqualTo(4);",
                "assert sum == 4 : \"sum\";",
                "fail(\"not reached\");",
                "verify(mock, times(2)).call();",
                "verifyNoMoreInteractions(mock);",
                "mvc.perform(get(\"/\")).andExpect(status().isOk());",
                "client.get().exchange().expectStatus().isOk();",
            ),
        )
        assertNoAssertions(
            java,
            javaPath,
            listOf("import static org.junit.Assert.assertEquals;", "import org.assertj.core.api.Assertions;", "int asserted = 1;"),
        )
    }

    // javascript

    private val js = TestLanguages.JAVASCRIPT
    private val tsPath = "src/calc.test.ts"

    @Test
    fun `javascript reads JavaScript and TypeScript test files`() {
        assertFiles(
            js,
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
            ),
            tests(js, tsPath, text),
        )
    }

    @Test
    fun `in javascript a test that only changes its quotes stays, and one that is skipped is a skip, not a deletion`() {
        val old = "it('adds', () => {});\n"
        assertEquals(emptyList(), find(js, tsPath, old, "it(\"adds\", () => {});\n", *DenyGuard.entries.toTypedArray()))
        listOf("it.skip('adds', () => {});", "xit('adds', () => {});", "it.only('adds', () => {});").forEach { line ->
            assertEquals(
                listOf("added a skip to $tsPath: $line"),
                find(js, tsPath, old, "$line\n", *DenyGuard.entries.toTypedArray()),
            )
        }
        assertEquals(
            listOf("removed test adds from $tsPath"),
            find(js, tsPath, old, "// it('adds', () => {});\n", DenyGuard.DELETED_TESTS),
        )
    }

    @Test
    fun `javascript finds skips, a focused test too since it stops the others`() {
        assertSkips(
            js,
            tsPath,
            listOf(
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
            ),
        )
        assertNoSkips(
            js,
            tsPath,
            listOf(
                "it('skips the header', () => {});",
                "const rows = await db.user.findMany({ skip: 10, take: 5 });",
                "stream.skip(2);",
                "test('adds', { skip: false }, () => {});",
                "const model = fit(data);",
                "expect(list.only).toBe(1);",
            ),
        )
    }

    @Test
    fun `javascript finds the assertions of its frameworks`() {
        assertAssertions(
            js,
            tsPath,
            listOf(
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
            ),
        )
        assertNoAssertions(
            js,
            tsPath,
            listOf("import assert from 'node:assert/strict';", "import { expect } from 'vitest';", "const expected = 4;", "unexpected(1);"),
        )
    }

    // python

    private val python = TestLanguages.PYTHON
    private val pyPath = "tests/test_calc.py"

    @Test
    fun `python reads the test files of pytest, unittest and Django`() {
        assertFiles(
            python,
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

        assertEquals(listOf("test_adds", "test_rows", "testDivides", "test_multiplies"), tests(python, pyPath, text))
        listOf("def _test_adds():", "# def test_adds():", "def adds():").forEach { line ->
            assertEquals(
                listOf("removed test test_adds from $pyPath"),
                find(python, pyPath, text, text.replace("def test_adds():", line), DenyGuard.DELETED_TESTS),
                line,
            )
        }
    }

    @Test
    fun `python finds skips and assertions`() {
        assertSkips(
            python,
            pyPath,
            listOf(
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
            ),
        )
        assertNoSkips(
            python,
            pyPath,
            listOf("def test_skips_the_header():", "from unittest import skip, SkipTest", "rows = query.skip(10)", "@pytest.mark.slow"),
        )
        assertAssertions(
            python,
            pyPath,
            listOf(
                "assert add(2, 2) == 4",
                "if ready: assert value",
                "self.assertEqual(value, 4)",
                "self.fail(\"not reached\")",
                "mock.assert_called_once_with(1)",
                "np.testing.assert_allclose(a, b)",
                "with pytest.raises(ValueError):",
                "pytest.fail(\"not reached\")",
            ),
        )
        assertNoAssertions(
            python,
            pyPath,
            listOf("from numpy.testing import assert_allclose", "# assert value", "asserted = 1", "value = add(2, 2)"),
        )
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
                "assert" + ".a".repeat(8_000),
                "expect<" + "expect<".repeat(4_000),
                "@" + "a.".repeat(8_000) + "skip",
                "def ".repeat(4_000) + "test",
                "assert".repeat(4_000),
                " ".repeat(16_000) + "def test_a",
            )
        val took =
            measureTime {
                listOf(java, js, python).forEach { language ->
                    listOfNotNull(language.test, language.skip, language.assertion).forEach { pattern ->
                        val regex = Regex(pattern, RegexOption.MULTILINE)
                        inputs.forEach { input -> regex.findAll(input).count() }
                    }
                }
            }
        assertTrue(took < 5.seconds, "took $took")
    }
}
