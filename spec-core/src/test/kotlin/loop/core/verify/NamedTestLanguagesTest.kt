package loop.core.verify

import loop.core.workflow.CFamilyTestLanguages
import loop.core.workflow.DenyGuard
import loop.core.workflow.NamedTestLanguages
import loop.core.workflow.TestLanguage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The languages a workflow names in `guards.languages`: Java, JavaScript with TypeScript, Python, Go, Rust and PHP. The
 * others are in [CFamilyTestLanguagesTest] and [RubyDartSpecTestLanguagesTest]. No git.
 */
class NamedTestLanguagesTest {
    // java

    private val javaPath = "app/src/test/java/calc/CalcTest.java"
    private val java = GuardedTestFile(NamedTestLanguages.JAVA, javaPath)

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
    private val js = GuardedTestFile(NamedTestLanguages.JAVASCRIPT, tsPath)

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
    fun `javascript loses the tests of a file renamed to a name that only its folder makes a test file`() {
        val text = "test('adds', () => { expect(add(2, 2)).toBe(4); });\n"
        val from = GuardedTestFile(NamedTestLanguages.JAVASCRIPT, "test/math.test.js")

        from.assertRenameLoses("test/math.cases.js", text, "1 test: adds")
        from.assertRenameLoses("tests/unit/math.js", text, "1 test: adds")
        from.assertRenameKeeps(text, "test/sums.test.js", "src/math.spec.ts", "src/__tests__/math.js", "test/math-test.mjs")
        from.assertRenameKeeps(text, "math_test.ts", "e2e/math.cy.ts", "test.js")
    }

    @Test
    fun `javascript keeps the tests of a file renamed to the test- name of node test or the spec name of Jest`() {
        val text = "test('adds', () => { expect(add(2, 2)).toBe(4); });\n"
        val from = GuardedTestFile(NamedTestLanguages.JAVASCRIPT, "tests/calc.test.js")
        val node = GuardedTestFile(NamedTestLanguages.JAVASCRIPT, "tests/test-calc.js")

        from.assertRenameKeeps(text, "tests/test-calc.js", "tests/unit/test-calc.mts", "tests/spec.js", "tests/unit/spec.tsx")
        from.assertRenameLoses("tests/calc-cases.js", text, "1 test: adds")
        from.assertRenameLoses("tests/testcalc.js", text, "1 test: adds")
        from.assertRenameLoses("tests/calc.specs.js", text, "1 test: adds")
        node.assertRenameLoses("tests/calc-cases.js", text, "1 test: adds")
        node.assertRenameKeeps(text, "tests/calc.test.js")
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
    private val python = GuardedTestFile(NamedTestLanguages.PYTHON, pyPath)

    @Test
    fun `python reads the test files of pytest, unittest and Django`() {
        python.assertFiles(
            tests = listOf(pyPath, "test_calc.py", "pkg/calc_test.py", "pkg/tests/unit/helpers.py", "tests/conftest.py", "shop/tests.py"),
            others = listOf("pkg/calc.py", "pkg/latest.py", "pkg/contest.py", "pkg/testing.py", "tests/data.json"),
        )
    }

    @Test
    fun `python loses the tests of a file renamed to a name that only its folder makes a test file`() {
        val text = "def test_adds():\n    assert add(2, 2) == 4\n"

        python.assertRenameLoses("tests/calc_cases.py", text, "1 test: test_adds")
        python.assertRenameKeeps(text, "tests/test_sums.py", "tests/unit/sums_test.py", "test_calc.py", "shop/tests.py")
    }

    @Test
    fun `python keeps the tests of a file renamed to a name that starts with test, as unittest and Django collect it`() {
        val text = "def test_adds():\n    assert add(2, 2) == 4\n"
        val from = GuardedTestFile(NamedTestLanguages.PYTHON, "app/tests/test_views.py")
        val plain = GuardedTestFile(NamedTestLanguages.PYTHON, "app/tests/testviews.py")

        from.assertRenameKeeps(text, "app/tests/testviews.py", "app/tests/unit/testViews.py")
        from.assertRenameLoses("app/tests/view_helpers.py", text, "1 test: test_adds")
        from.assertRenameLoses("app/tests/views_tests.py", text, "1 test: test_adds")
        plain.assertRenameLoses("app/tests/view_helpers.py", text, "1 test: test_adds")
        plain.assertRenameKeeps(text, "app/tests/test_views.py")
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

    // go

    private val goPath = "calc/calc_test.go"
    private val go = GuardedTestFile(NamedTestLanguages.GO, goPath)

    @Test
    fun `go reads the files of go test`() {
        go.assertFiles(
            tests = listOf(goPath, "main_test.go", "internal/a/a_linux_test.go"),
            others = listOf("calc/calc.go", "calc/test.go", "testdata/input.txt", "calc/contest.go"),
        )
    }

    @Test
    fun `go finds tests, benchmarks, fuzz tests, examples, subtests, suite methods and Ginkgo specs`() {
        val text =
            """
            |package calc
            |
            |func TestMain(m *testing.M) { os.Exit(m.Run()) }
            |
            |func TestAdds(t *testing.T) {
            |	t.Run("two numbers", func(t *testing.T) {})
            |	t.Run(`raw "name"`, func(t *testing.T) {})
            |	t.Run(tc.name, func(t *testing.T) {})
            |}
            |
            |func Test_divides(t *testing.T) {}
            |func Test(t *testing.T) {}
            |func BenchmarkAdd(b *testing.B) {}
            |func FuzzAdd(f *testing.F) {}
            |func ExampleAdd() {}
            |func (s *CalcSuite) TestSubtracts() {}
            |
            |var _ = Describe("calc", func() {
            |	It("multiplies", func() {})
            |	FIt("rounds", func() {})
            |})
            |
            |func Testing(t *testing.T) {}
            |func helperTest(t *testing.T) {}
            |func testAdds(t *testing.T) {}
            """.trimMargin()

        assertEquals(
            listOf(
                "TestAdds",
                "two numbers",
                "raw \"name\"",
                "tc.name",
                "Test_divides",
                "Test",
                "BenchmarkAdd",
                "FuzzAdd",
                "ExampleAdd",
                "TestSubtracts",
                "multiplies",
                "rounds",
            ),
            go.tests(text),
        )
        listOf("func Test_divides(" to "func test_divides(", "func Test_divides(" to "// func Test_divides(").forEach { (old, new) ->
            assertEquals(
                listOf("removed test Test_divides from $goPath"),
                go.find(text, text.replace(old, new), DenyGuard.DELETED_TESTS),
                new,
            )
        }
    }

    @Test
    fun `go finds skips and assertions`() {
        go.assertSkips(
            "t.Skip()",
            "t.Skip(\"later\")",
            "if testing.Short() { t.Skipf(\"%s\", why) }",
            "b.SkipNow()",
            "tb.Skip()",
            "s.T().Skip(\"later\")",
            "XIt(\"adds\", func() {",
            "PDescribe(\"calc\", func() {",
            "FIt(\"adds\", func() {",
            "FDescribeTable(\"calc\",",
            "Skip(\"later\")",
            "It(\"adds\", Pending, func() {",
            "Describe(\"calc\", Label(\"a\"), Focus, func() {",
            "Entry(\"two\", Row{1, 2}, Pending),",
        )
        go.assertNoSkips(
            "func TestSkip(t *testing.T) {",
            "rows := query.Skip(10)",
            "it.Skip()",
            "if got.Skipped() {",
            "state := Pending",
            "It(\"keeps Pending, Focus and more\", func() {",
            "It(\"adds\", func() {}) // not Skipped, Pending",
            "// t.Skip()",
        )
        go.assertAssertions(
            "t.Error(\"no\")",
            "t.Errorf(\"got %d\", got)",
            "if err != nil { t.Fatal(err) }",
            "tb.FailNow()",
            "assert.Equal(t, 4, got)",
            "require.NoError(t, err)",
            "assert.IsType[int](t, got)",
            "s.Equal(4, got)",
            "s.Require().NoError(err)",
            "suite.ErrorIs(err, target)",
            "store.AssertExpectations(t)",
            "Expect(got).To(Equal(4))",
            "Eventually(ready).Should(BeTrue())",
            "assertEqual(t, 4, got)",
            "requireNoError(t, err)",
        )
        go.assertNoAssertions(
            "got := Add(2, 2)",
            "t.Log(got)",
            "log.Fatal(err)",
            "err := errors.New(\"no\")",
            "// t.Error(\"no\")",
            "\"github.com/stretchr/testify/assert\"",
        )
    }

    // rust

    private val rsPath = "src/calc.rs"
    private val rust = GuardedTestFile(NamedTestLanguages.RUST, rsPath)

    @Test
    fun `rust reads every source file, since unit tests live there, and only the test files count as tests`() {
        rust.assertFiles(tests = listOf(rsPath, "tests/api.rs", "build.rs"), others = listOf("Cargo.toml", "src/calc.rs.bk"))
        val testFiles = ProtectedPaths(NamedTestLanguages.RUST.testFiles)
        listOf(
            "tests/api.rs",
            "crates/a/tests/common/mod.rs",
            "src/calc/tests.rs",
            "src/calc_test.rs",
            "src/calc_tests.rs",
            "src/tests/a.rs",
        ).forEach { assertNotNull(testFiles.match(it), it) }
        listOf(
            rsPath,
            "src/main.rs",
            "src/test_utils.rs",
            "src/contests.rs",
            "src/latest.rs",
        ).forEach { assertNull(testFiles.match(it), it) }
    }

    @Test
    fun `every other language counts the files it reads as tests`() {
        val split = setOf(NamedTestLanguages.RUST, CFamilyTestLanguages.C, CFamilyTestLanguages.CPP)
        (TestLanguage.BUILT_IN + NamedTestLanguages.ALL - split).forEach { assertEquals(it.files, it.testFiles, it.name) }
    }

    @Test
    fun `rust finds the tests of cargo test, tokio, rstest and test_case`() {
        val text =
            """
            |pub fn add(a: i32, b: i32) -> i32 { a + b }
            |
            |#[cfg(test)]
            |mod tests {
            |    use super::*;
            |
            |    #[test]
            |    fn adds() { assert_eq!(add(2, 2), 4); }
            |
            |    #[test] // on one line
            |    #[ignore = "slow [1]"] // later
            |    fn divides() {}
            |
            |    #[should_panic(expected = "a ] b")]
            |    #[test]
            |    #[cfg(not(target_os = "macos"))]
            |    pub(crate) fn refuses() {}
            |
            |    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
            |    async fn waits() {}
            |
            |    #[rstest]
            |    #[case('"', &[1, 2])]
            |    #[case('\'', &[])]
            |    fn rows(#[case] a: char, #[case] b: &[u8]) {}
            |
            |    #[test_case(1, 2; "one")]
            |    #[test_case(2, 3; "two")]
            |    fn cases(a: i32, b: i32) {}
            |
            |    #[test]
            |    unsafe extern "C" fn calls() {}
            |
            |    #[test]
            |    fn r#match() {}
            |
            |    #[derive(Debug)]
            |    struct Row;
            |
            |    fn helper() {}
            |}
            """.trimMargin()

        assertEquals(
            listOf("adds", "divides", "refuses", "waits", "rows", "cases", "calls", "r#match"),
            rust.tests(text),
        )
        listOf(
            "    #[test]\n    fn adds()" to "    fn adds()",
            "    #[test]\n    fn adds()" to "    // #[test]\n    fn adds()",
            "    #[test]\n    fn adds()" to "    #[cfg(test)]\n    fn adds()",
        ).forEach { (old, new) ->
            assertEquals(listOf("removed test adds from $rsPath"), rust.find(text, text.replace(old, new), DenyGuard.DELETED_TESTS), new)
        }
        // The unit tests may move to a file of their own.
        val moved = listOf(TestFile(rsPath, text, rsPath, "mod tests;\n"), TestFile(newPath = "src/calc/tests.rs", newText = text))
        assertEquals(emptyList(), DenyGuards.find(DenyGuard.entries, listOf(NamedTestLanguages.RUST), moved))
    }

    @Test
    fun `rust finds skips and assertions`() {
        rust.assertSkips(
            "#[ignore]",
            "#[ignore = \"slow\"]",
            "#[test] #[ignore] fn adds() {}",
            "#[cfg_attr(miri, ignore)]",
            "#[cfg_attr(target_os = \"macos\", ignore = \"later\")]",
            "#[test_case(1 => ignore)]",
            "#[test_case(1 => ignore[\"later\"] 2)]",
            "#[test_case(vec![1], \"a ] b\" => ignore)]",
            "#[cfg_attr(feature = \"a ] b\", ignore)]",
            "#[cfg_attr(test, case([1]), ignore)]",
            "#[cfg(any())]",
            "#![cfg(any())]",
            "#[cfg(false)]",
        )
        rust.assertNoSkips(
            "#[cfg(test)]",
            "#[cfg(any(test, feature = \"utils\"))]",
            "#[allow(unused)]",
            "let ignore = true;",
            "fn ignore() {}",
            "#[error(\"cannot ignore this\")]",
            "#[cfg_attr(test, allow(unused))] // ignore",
            "#[cfg_attr(test, allow(unused))] fn ignore() {}",
            "#[cfg_attr(test, doc = \"ignore\")]",
            "#[test_case(1 => 2)] // 1 => ignore",
            "// #[ignore]",
        )
        rust.assertAssertions(
            "assert!(ready);",
            "assert_eq!(add(2, 2), 4);",
            "assert_ne! { a, b }",
            "pretty_assertions::assert_eq!(a, b);",
            "insta::assert_snapshot!(text);",
            "assert_def_name_eq!(a, \"b\");",
            "prop_assert_eq!(a, b);",
            "expect_that!(a, eq(b));",
            "verify_that!(a, eq(b))",
            "#[should_panic(expected = \"no\")]",
            "mock.assert_async().await;",
        )
        rust.assertNoAssertions(
            "debug_assert!(ready);",
            "use pretty_assertions::assert_eq;",
            "macro_rules! assert_close {",
            "let value = add(2, 2);",
            "value.expect(\"a number\");",
            "// assert!(ready);",
        )
    }

    // php

    private val phpPath = "tests/Unit/CalcTest.php"
    private val php = GuardedTestFile(NamedTestLanguages.PHP, phpPath)

    @Test
    fun `php reads the test files of PHPUnit, Pest, Laravel and Symfony`() {
        php.assertFiles(
            tests = listOf(phpPath, "tests/Pest.php", "src/Calc/Tests/Row.php", "src/CalcTest.php", "tests/unit/CalcCest.php"),
            others = listOf("src/Calc.php", "app/Http/Contest.php", "tests/data.json", "src/Testing/Row.php"),
        )
    }

    @Test
    fun `php loses the tests of a file renamed to a name that only its folder makes a test file`() {
        val text = "<?php\nclass CalcTest extends TestCase {\n    public function testAdds(): void { \$this->assertTrue(true); }\n}\n"

        php.assertRenameLoses("tests/Unit/CalcCases.php", text, "1 test: testAdds")
        php.assertRenameKeeps(text, "tests/Unit/SumsTest.php", "tests/Feature/CalcTest.php", "tests/acceptance/CalcCest.php")
    }

    @Test
    fun `php finds the tests of PHPUnit and Pest`() {
        val text =
            """
            |<?php
            |
            |final class CalcTest extends TestCase
            |{
            |    public function testAdds(): void { self::assertSame(4, add(2, 2)); }
            |
            |    public static function test_divides() {}
            |
            |    #[Test]
            |    public function multiplies(): void {}
            |
            |    #[\PHPUnit\Framework\Attributes\Test]
            |    #[DataProvider('rows]')]
            |    final public function rounds(int ${'$'}a): void {}
            |
            |    #[DataProvider('rows'), Test]
            |    # a comment
            |    function subtracts() {}
            |
            |    #[Test, DataProvider('rows')]
            |    public function first(): void {}
            |
            |    #[Group('a, b'), \PHPUnit\Framework\Attributes\Test, DataProvider('rows')]
            |    public function middle(): void {}
            |
            |    #[TestDox('Test, a row'), Group('Test')]
            |    public function notOne(): void {}
            |
            |    #[Test] public function testOnce() {}
            |
            |    /** @test */
            |    public function it_negates() {}
            |
            |    #[TestDox('a row')]
            |    public function rows(): array { return []; }
            |
            |    protected function setUp(): void {}
            |}
            |
            |test('adds up', function () {});
            |it("isn't \"odd\"", fn () => expect(1)->toBe(1));
            |describe('calc', function () {
            |    it('nests', function () {});
            |});
            |${'$'}this->it('is a call');
            """.trimMargin()

        assertEquals(
            listOf(
                "testAdds",
                "test_divides",
                "multiplies",
                "rounds",
                "subtracts",
                "first",
                "middle",
                "testOnce",
                "it_negates",
                "adds up",
                "isn't \\\"odd\\\"",
                "nests",
            ),
            php.tests(text),
        )
        listOf(
            "    public function testAdds()" to "    // public function testAdds()",
            "    public function testAdds()" to "    # public function testAdds()",
            "    public function testAdds()" to "    public function adds()",
        ).forEach { (old, new) ->
            assertEquals(
                listOf("removed test testAdds from $phpPath"),
                php.find(text, text.replace(old, new), DenyGuard.DELETED_TESTS),
                new,
            )
        }
    }

    @Test
    fun `php finds skips and assertions, and a hash comment is no code`() {
        php.assertSkips(
            "\$this->markTestSkipped('later');",
            "self::markTestIncomplete();",
            "#[RequiresPhp('>= 9')]",
            "#[RequiresOperatingSystem('Linux')]",
            "#[Test, RequiresPhp('>= 9')]",
            "#[Group('a'), \\PHPUnit\\Framework\\Attributes\\RequiresPhp('>= 9'), Test]",
            "})->skip();",
            "})->skip('later');",
            "it('adds', function () {})->skip(fn () => true);",
            "->skip(\"later\")",
            "})->skipOnWindows();",
            "})->todo();",
            "it('adds')->todo();",
            "})->only();",
        )
        php.assertNoSkips(
            "User::query()->skip(10)->take(5)->get();",
            "\$rows->skip(\$offset);",
            "#[TestDox('a, RequiresPhp')]",
            "\$rows->only('name');",
            "\$request->only(['name']);",
            "public function testSkipsTheHeader(): void",
            "// \$this->markTestSkipped();",
            "# \$this->markTestSkipped();",
        )
        php.assertAssertions(
            "\$this->assertSame(4, \$value);",
            "self::assertTrue(\$value);",
            "Assert::assertCount(2, \$rows);",
            "\$response->assertOk();",
            "\$this->expectException(Oops::class);",
            "\$this->fail('not reached');",
            "\$mock->expects(\$this->once())",
            "\$mock->shouldReceive('add')->once();",
            "expect(\$value)->toBe(4);",
            "->toBe(4)",
            "->not->toBeNull();",
            "\$I->seeResponseCodeIs(200);",
        )
        php.assertNoAssertions(
            "\$value = add(2, 2);",
            "use PHPUnit\\Framework\\Assert;",
            "\$value->toString();",
            "// \$this->assertSame(4, \$value);",
            "# \$this->assertSame(4, \$value);",
        )
        assertEquals(
            listOf("removed 1 assertion from $phpPath and added none: \$this->assertSame(4, \$a);"),
            php.find("\$this->assertSame(4, \$a);\n", "# \$this->assertSame(4, \$a);\n", DenyGuard.WEAKER_ASSERTIONS),
        )
        assertEquals(
            emptyList(),
            php.find("#[Test]\nfunction adds() {}\n", "#[Test]\nfunction adds() {}\n# done\n", *DenyGuard.entries.toTypedArray()),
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
                "func ".repeat(4_000) + "TestA(",
                "func (" + "a".repeat(16_000),
                "t.Run(".repeat(4_000),
                "It(\"a\", " + "a, ".repeat(1_200) + "Pending",
                "assert.A" + "[a]".repeat(4_000),
                "#[test]\n" + "#[case(\"]\")]\n".repeat(4_000) + "fn a() {}",
                "#[test(" + "[".repeat(8_000),
                "#[test]" + " // a\n".repeat(4_000) + "fn a",
                "#[case(".repeat(4_000),
                "#[" + "a::".repeat(8_000) + "test]",
                "#[cfg_attr(" + "a, ".repeat(1_300) + "ignore)]",
                "#[cfg_attr(".repeat(370),
                "#[test_case(" + "[1], ".repeat(800) + "=> ignore)]",
                "#[" + "a\\\\".repeat(5_000) + "Test]",
                "It(".repeat(1_300),
                "#[" + "A('b'), ".repeat(2_000) + "Test]\nfunction a() {}",
                "#[Test]\n" + "#[A]\n".repeat(4_000) + "function a() {}",
                "public ".repeat(4_000) + "function testA(",
                "})" + "->a()".repeat(800) + "->skip()",
            )
        NamedTestLanguages.ALL.forEach { assertReadsQuickly(it, inputs) }
    }
}
