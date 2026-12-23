package loop.core.verify

import loop.core.workflow.CFamilyTestLanguages
import loop.core.workflow.DenyGuard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The languages `csharp`, `c` and `cpp` of `guards.languages`. No git. */
class CFamilyTestLanguagesTest {
    private fun GuardedTestFile.assertRemoved(
        test: String,
        path: String,
        text: String,
        vararg edits: Pair<String, String>,
    ) = edits.forEach { (old, new) ->
        assertTrue(old in text, old)
        assertEquals(listOf("removed test $test from $path"), find(text, text.replace(old, new), DenyGuard.DELETED_TESTS), new)
    }

    // csharp

    private val csPath = "tests/Calc.Tests/CalcTests.cs"
    private val cs = GuardedTestFile(CFamilyTestLanguages.CSHARP, csPath)

    @Test
    fun `csharp reads the files of test projects and the files named as tests`() {
        cs.assertFiles(
            tests =
                listOf(
                    csPath,
                    "Calc.UnitTests/Helpers/Rows.cs",
                    "src/Calc.Test/Rows.cs",
                    "Assets/Tests/EditMode/Rows.cs",
                    "test/Calc/Rows.cs",
                    "src/Calc/CalcTest.cs",
                ),
            others = listOf("src/Calc/Calc.cs", "src/Calc/Latest.cs", "src/Calc.Testing/Host.cs", "tests/rows.json", "src/Contests/Row.cs"),
        )
    }

    @Test
    fun `csharp finds the tests of xUnit, NUnit, MSTest and TUnit`() {
        val text =
            """
            |using Xunit;
            |
            |[TestFixture]
            |public class CalcTests
            |{
            |    [Fact]
            |    public void Adds() => Assert.Equal(4, Add(2, 2));
            |
            |    [Fact, Trait("kind", "a ] b (")]
            |    public async Task Waits() { }
            |
            |    [Trait("kind", "fast"), Fact(DisplayName = "a \") smile")]
            |    public void Smiles() { }
            |
            |    [Trait("kind", "fast")]
            |    [Theory] // on one line
            |    [InlineData(1, new[] { 1, 2 }, typeof(List<int>))]
            |    [InlineData(2, null, '"')]
            |    internal static async Task<Dictionary<string, List<int>>> Rows(int a, int[] b) { }
            |
            |    [Xunit.FactAttribute]
            |    public void Qualified() { }
            |
            |    [global::NUnit.Framework.Test]
            |    public (int, string) Tuple() { }
            |
            |    [TestCase(1, ExpectedResult = 2)]
            |    [TestCase(2, ExpectedResult = 3)]
            |    public int Next(int a) => a + 1;
            |
            |    [TestCaseSource(nameof(Cases))]
            |    #if NET8_0
            |    [Category("new")]
            |    #endif
            |    public void Sourced<T>(T a) { }
            |
            |    [TestMethod]
            |    [DataRow(1)]
            |    public void Method() { }
            |
            |    [DataTestMethod, DataRow(1)] public void Data(int a) { }
            |
            |    [Test, ClassDataSource<Db>(Shared = SharedType.PerClass)]
            |    /* the comment ] */
            |    public async Task Shared(Db db) { }
            |
            |    [SkippableFact]
            |    public void MaySkip() { }
            |
            |    [UnityTest]
            |    public IEnumerator Frames() { yield return null; }
            |
            |    [SetUp]
            |    public void SetUp() { }
            |
            |    [Artifact]
            |    public void Build() { }
            |
            |    private int Helper() => 1;
            |}
            """.trimMargin()

        assertEquals(
            listOf(
                "Adds",
                "Waits",
                "Smiles",
                "Rows",
                "Qualified",
                "Tuple",
                "Next",
                "Sourced",
                "Method",
                "Data",
                "Shared",
                "MaySkip",
                "Frames",
            ),
            cs.tests(text),
        )
        cs.assertRemoved(
            "Adds",
            csPath,
            text,
            "    [Fact]\n    public void Adds" to "    public void Adds",
            "    [Fact]\n    public void Adds" to "    // [Fact]\n    public void Adds",
            "    [Fact]\n    public void Adds() => Assert.Equal(4, Add(2, 2));\n" to "",
        )
    }

    @Test
    fun `csharp does not read a test in a string or in a comment`() {
        val quotes = "\"\"\""
        val text =
            """
            |var plain = "[Fact] public void A() { }";
            |var verbatim = @"C:\";
            |var path = @"
            |    [Fact] public void ""B""() { }
            |    [Fact] public void C() { }";
            |var raw = $quotes
            |    [Fact] public void D() { }
            |    a " quote
            |    $quotes;
            |var longer = "$quotes
            |    $quotes
            |    [Fact] public void E() { }
            |    "$quotes;
            |var braces = $@"{x} [Fact] public void F() { }";
            |Run(); /* [Fact]
            |    public void G() { } */
            |Run(); // [Fact] public void H() { }
            |var quote = '"';
            |[Fact] public void Last() { }
            """.trimMargin()

        assertEquals(listOf("Last"), cs.tests(text))
    }

    @Test
    fun `csharp finds skips`() {
        cs.assertSkips(
            "[Fact(Skip = \"flaky\")]",
            "[Fact(DisplayName = \"adds (1)\", Skip=\"flaky\")]",
            "[Theory(Skip = Reasons.Flaky)]",
            "[Trait(\"a\", \"b\"), Fact(Timeout = Seconds(1), Skip = \"flaky\")]",
            "[InlineData(1, Skip = \"flaky\")]",
            "[Fact(Explicit = true)]",
            "Skip = \"flaky\")]",
            "[Ignore]",
            "[Ignore(\"flaky\")]",
            "[Test, Ignore(\"flaky\")]",
            "[Test][Ignore(\"flaky\")]",
            "[TestMethod, Ignore]",
            "Ignore(\"flaky\")]",
            "[NUnit.Framework.IgnoreAttribute(\"flaky\")]",
            "[Explicit]",
            "[Explicit(\"slow\")]",
            "[Category(\"a ] b\"), Explicit]",
            "[Skip(\"flaky\")]",
            "[TestCase(1, 2, Ignore = \"flaky\")]",
            "[TestCase(1, IgnoreReason = \"flaky\")]",
            "[TestFixture(Explicit = true)]",
            "[Platform(Exclude = \"Linux\")]",
            "[TestMethod, OSCondition(OperatingSystems.Windows)]",
            "[CICondition(ConditionMode.Exclude)]",
            "Assert.Ignore(\"flaky\");",
            "Assert.Ignore();",
            "if (slow) Assert.Inconclusive(\"flaky\");",
            "Assert.Skip(\"flaky\");",
            "Assert.SkipUnless(ready, \"flaky\");",
            "Skip.If(slow);",
            "Skip.IfNot(ready, \"flaky\");",
            "Skip.Test(\"flaky\");",
            "throw new SkipException(\"flaky\");",
            "throw new NUnit.Framework.IgnoreException(\"flaky\");",
            "yield return new TestCaseData(1, 2).SetName(\"a\").Ignore(\"flaky\");",
            "#if false",
            "# if (false) // later",
        )
        cs.assertNoSkips(
            "[Fact]",
            "[Fact(DisplayName = \"Skip = 1\")]",
            "[Fact(DisplayName = \"[Ignore]\")]",
            "[Fact(Skip = null)]",
            "[Fact(Explicit = false)]",
            "[JsonIgnore]",
            "[SkipLocalsInit]",
            "rows[Ignore] = 1;",
            "var page = new Page { Take = 5, Skip = 10 };",
            "Skip = 10,",
            "var page = GetData(1, options => options.Skip == 10);",
            "rows.Skip(10).Take(5);",
            "var text = \"Assert.Ignore()\";",
            "var text = @\"C:\\\" + \"Assert.Ignore()\";",
            "Run(); // Assert.Ignore();",
            "// [Ignore]",
            "public void SkipsTheHeader() { }",
            "    \"\"\"Assert.Ignore()\"\"\",",
            "builder.Ignore(x => x.Name);",
            "#if DEBUG",
        )
    }

    @Test
    fun `csharp finds assertions`() {
        cs.assertAssertions(
            "Assert.Equal(4, Add(2, 2));",
            "await Assert.ThrowsAsync<ArgumentException>(() => Run());",
            "Assert.That(sum, Is.EqualTo(4));",
            "await Assert.That(sum).IsEqualTo(4);",
            "Xunit.Assert.True(ready);",
            "Assert.Throws<Dictionary<string, List<int>>>(Run);",
            "StringAssert.Contains(\"a\", text);",
            "CollectionAssert.AreEqual(a, b);",
            "ClassicAssert.IsTrue(ready);",
            "Assert.Fail(\"not reached\");",
            "sum.Should().Be(4);",
            ".Should().Be(4);",
            "act.Should().Throw<ArgumentException>();",
            "sum.ShouldBe(4);",
            "text.ShouldNotBeNull();",
            "Should.Throw<ArgumentException>(() => Run());",
            "mock.Verify(x => x.Add(2, 2), Times.Once);",
            "mock.VerifyNoOtherCalls();",
            "mock.VerifyAll();",
            "await Verify(result);",
            "calc.Received(1).Add(2, 2);",
            "calc.DidNotReceive().Add(2, 2);",
            "calc.ReceivedWithAnyArgs().Add(default, default);",
            "A.CallTo(() => calc.Add(2, 2)).MustHaveHappenedOnceExactly();",
            "call.MustNotHaveHappened();",
            "Expect(sum, Is.EqualTo(4));",
            "Received.InOrder(() => Run());",
            "[ExpectedException(typeof(ArgumentException))]",
            "[TestCase(2, 2, ExpectedResult = 4)]",
        )
        cs.assertNoAssertions(
            "using static Xunit.Assert;",
            "using FluentAssertions;",
            "Assert.Multiple(() =>",
            "Assert.Inconclusive(\"flaky\");",
            "Assert.Pass();",
            "Debug.Assert(ready);",
            "var calls = calc.ReceivedCalls();",
            "public void VerifyAdds()",
            "public async Task VerifyAdds()",
            "mock.Setup(x => x.Add(2, 2)).Returns(4).Verifiable();",
            "var text = \"Assert.Equal(4, sum)\";",
            "Run(); // Assert.Equal(4, sum);",
            "    \"\"\"Assert.Equal(4, sum)\"\"\",",
            "// Assert.Equal(4, sum);",
        )
        assertEquals(
            listOf("removed 2 assertions from $csPath and added none: Assert.True(a); Assert.True(b);, Assert.True(a); Assert.True(b);"),
            cs.find("Assert.True(a); Assert.True(b);\n", "\n", DenyGuard.WEAKER_ASSERTIONS),
        )
    }

    // c and cpp

    private val cppPath = "tests/calc_test.cc"
    private val cpp = GuardedTestFile(CFamilyTestLanguages.CPP, cppPath)
    private val cPath = "test/test_calc.c"
    private val c = GuardedTestFile(CFamilyTestLanguages.C, cPath)

    @Test
    fun `c and cpp read the files named as tests and the files of the test folders`() {
        c.assertFiles(
            tests =
                listOf(
                    cPath,
                    "test_calc.c",
                    "src/calc_test.c",
                    "src/calc_tests.c",
                    "tests/helpers/rows.h",
                    "src/calc_unittest.c",
                    "test.c",
                ),
            others =
                listOf(
                    "src/calc.c",
                    "src/latest.c",
                    "src/contest.h",
                    "src/attest.c",
                    "tests/calc.cc",
                    "tests/CMakeLists.txt",
                    "testing/a.c",
                ),
        )
        cpp.assertFiles(
            tests =
                listOf(
                    cppPath,
                    "src/calc_unittest.cc",
                    "src/CalcTest.cpp",
                    "src/CalcTests.cxx",
                    "test_calc.cpp",
                    "test/rows.hpp",
                    "tests/rows.hh",
                    "tests/rows.h",
                    "unittests/Support/Rows.cpp",
                    "src/calc.test.cpp",
                ),
            others = listOf("src/calc.cpp", "src/Latest.cpp", "include/calc.h", "tests/calc.c", "src/testing/rows.cc", "tests/calc.mm"),
        )
    }

    @Test
    fun `a file with the test prefix is read but still counts in the size of a diff, since it can be source`() {
        listOf(CFamilyTestLanguages.C, CFamilyTestLanguages.CPP).forEach { language ->
            GuardedTestFile(language.copy(files = language.testFiles), cPath).assertFiles(
                tests = listOf("tests/test_calc.h", "tests/rows.h", "src/calc_test.h"),
                others = listOf("src/test_mode.c", "src/test_mode.cpp", "src/test_mode.h", "src/calc.c", "src/calc.cpp"),
            )
            assertEquals(emptyList(), language.testFiles - language.files.toSet(), "the guards read every test file")
        }
    }

    @Test
    fun `c and cpp have the same patterns, so a header they share reads the same`() {
        assertTrue(CFamilyTestLanguages.C.readsLike(CFamilyTestLanguages.CPP))
        assertFalse(CFamilyTestLanguages.C.readsLike(CFamilyTestLanguages.CSHARP))
    }

    @Test
    fun `cpp finds the tests of GoogleTest`() {
        val text =
            """
            |#include <gtest/gtest.h>
            |
            |class CalcTest : public ::testing::Test { FRIEND_TEST(CalcTest, Friend); };
            |
            |TEST(CalcTest, Adds) { EXPECT_EQ(Add(2, 2), 4); }
            |TEST_F(CalcTest, Divides)
            |{
            |}
            |TEST_P(CalcTest,
            |       Rows) {
            |}
            |TYPED_TEST(CalcTest, Typed) {}
            |TYPED_TEST_P(CalcTest, TypedRows) {}
            |  GTEST_TEST(CalcTest, Prefixed) {}
            |TEST(CalcTest, DISABLED_Later) {}
            |
            |#define TEST_BOTH(name) TEST(CalcTest, name)
            |int main() { return RUN_ALL_TESTS(); }
            """.trimMargin()

        assertEquals(listOf("Adds", "Divides", "Rows", "Typed", "TypedRows", "Prefixed", "Later"), cpp.tests(text))
        cpp.assertRemoved(
            "Adds",
            cppPath,
            text,
            "TEST(CalcTest, Adds) { EXPECT_EQ(Add(2, 2), 4); }\n" to "",
            "TEST(CalcTest, Adds)" to "// TEST(CalcTest, Adds)",
            "TEST(CalcTest, Adds)" to "void Adds()",
        )
        // The prefix is a skip, not another test, so taking it away deletes nothing.
        val disabled = text.replace("CalcTest, Adds", "CalcTest, DISABLED_Adds")
        assertEquals(
            listOf("added a skip to $cppPath: TEST(CalcTest, DISABLED_Adds) { EXPECT_EQ(Add(2, 2), 4); }"),
            cpp.find(text, disabled, *DenyGuard.entries.toTypedArray()),
        )
        assertEquals(emptyList(), cpp.find(disabled, text, *DenyGuard.entries.toTypedArray()))
    }

    @Test
    fun `cpp finds the tests of Catch2, doctest, Boost Test and CppUnit`() {
        val text =
            """
            |TEST_CASE("adds", "[calc]") {
            |    SECTION("small \"numbers\"") { REQUIRE(add(2, 2) == 4); }
            |    SUBCASE("large numbers") {}
            |}
            |TEST_CASE_METHOD(Fixture, "divides", "[calc]") {}
            |TEMPLATE_TEST_CASE_METHOD((Fixture<int, 2>), "typed", "[calc]", int, float) {}
            |CATCH_TEST_CASE( R"(raw "name")" ) {}
            |SCENARIO("a user signs in") { GIVEN("a user") { WHEN("they sign in") { THEN("it works") {} } } }
            |TEST_CASE("decorated" * doctest::timeout(1)) {}
            |TEST_CASE() {}
            |BOOST_AUTO_TEST_CASE(boost_adds) {}
            |BOOST_FIXTURE_TEST_CASE( boost_fixture, Fixture ) {}
            |BOOST_AUTO_TEST_CASE_TEMPLATE(boost_typed, T, types) {}
            |BOOST_DATA_TEST_CASE(boost_rows, data::make({1, 2}), row) {}
            |BOOST_DATA_TEST_CASE_F(Fixture, boost_fixture_rows, data::make({1, 2}), row) {}
            |class CalcTest : public CppUnit::TestFixture {
            |    CPPUNIT_TEST_SUITE(CalcTest);
            |    CPPUNIT_TEST(testUnit);
            |    CPPUNIT_TEST_EXCEPTION(testThrows, std::exception);
            |    CPPUNIT_TEST_SUITE_END();
            |    void testUnit() {}
            |};
            |CPPUNIT_TEST_SUITE_REGISTRATION(CalcTest);
            """.trimMargin()

        assertEquals(
            listOf(
                "adds",
                "small \\\"numbers\\\"",
                "large numbers",
                "divides",
                "typed",
                "raw \"name\"",
                "a user signs in",
                "a user",
                "they sign in",
                "it works",
                "decorated",
                "TEST_CASE",
                "boost_adds",
                "boost_fixture",
                "boost_typed",
                "boost_rows",
                "boost_fixture_rows",
                "testUnit",
                "testThrows",
            ),
            cpp.tests(text),
        )
        cpp.assertRemoved("testUnit", cppPath, text, "    CPPUNIT_TEST(testUnit);\n" to "", "    CPPUNIT_TEST(" to "    // CPPUNIT_TEST(")
    }

    @Test
    fun `c finds the tests of Unity, CMocka, Check and Criterion`() {
        val unity =
            """
            |void setUp(void) {}
            |void test_adds(void) { TEST_ASSERT_EQUAL(4, add(2, 2)); }
            |void test_divides(void)
            |{
            |}
            |static int
            |test_plain (int row)
            |{
            |}
            |void test_declared(void);
            |static void helper(void) {}
            """.trimMargin()
        assertEquals(listOf("test_adds", "test_divides", "test_plain"), c.tests(unity))

        // A runner written by hand runs only the tests it names, so its line is a test too.
        val runner = "$unity\nint main(void) { UNITY_BEGIN(); RUN_TEST(test_adds); RUN_TEST(test_divides); return UNITY_END(); }\n"
        assertEquals(listOf("test_adds", "test_divides", "test_plain", "test_adds", "test_divides"), c.tests(runner))
        c.assertRemoved("test_adds", cPath, runner, " RUN_TEST(test_adds);" to "", "RUN_TEST(test_adds);" to "/* RUN_TEST(test_adds); */")

        assertEquals(
            listOf("Adds", "Later", "Adds"),
            c.tests("TEST(Calc, Adds) {}\nIGNORE_TEST(Calc, Later) {}\nTEST_GROUP_RUNNER(Calc) { RUN_TEST_CASE(Calc, Adds); }\n"),
        )

        val cmocka =
            """
            |static void test_adds(void **state) { assert_int_equal(4, add(2, 2)); }
            |static void test_divides(void** state) {}
            |const struct CMUnitTest tests[] = {
            |    cmocka_unit_test(test_adds), cmocka_unit_test_setup_teardown(test_divides, setup, teardown),
            |};
            """.trimMargin()
        assertEquals(listOf("test_adds", "test_divides"), c.tests(cmocka))
        c.assertRemoved("test_adds", cPath, cmocka, "cmocka_unit_test(test_adds), " to "")

        val check =
            """
            |START_TEST(test_adds) { ck_assert_int_eq(add(2, 2), 4); }
            |END_TEST
            |    tcase_add_checked_fixture(tc_core, setup, teardown);
            |    tcase_add_test(tc_core, test_adds);
            |    tcase_add_loop_test(suites[0], test_rows, 0, 5);
            """.trimMargin()
        assertEquals(listOf("test_adds", "test_rows"), c.tests(check))

        val criterion =
            """
            |Test(calc, adds) { cr_assert(add(2, 2) == 4); }
            |Test(calc, divides, .init = setup, .timeout = 1) {}
            |ParameterizedTest(struct row *row, calc, rows) {}
            |Theory((int a, int b), calc, theory) {}
            |    Test(calc, called, 5);
            """.trimMargin()
        assertEquals(listOf("adds", "divides", "rows", "theory"), c.tests(criterion))
    }

    @Test
    fun `c and cpp do not read a test in a string or in a comment`() {
        val text =
            """
            |const char* plain = "RUN_TEST(a)";
            |const char* escaped = "\"RUN_TEST(b)";
            |const char* joined = "a \
            |RUN_TEST(c)";
            |const char* raw = R"(
            |TEST(Calc, D) {} " )x"
            |)";
            |const char* delimited = u8R"cc(
            |TEST(Calc, E) {} )"
            |)cc";
            |run(); // RUN_TEST(f);
            |run(); /* a comment
            |TEST(Calc, G) {}
            |*/
            |char quote = '"', other = '\'', wide = L'"';
            |int big = 1'000'000;
            |TEST(Calc, Last) {}
            """.trimMargin()

        assertEquals(listOf("Last"), cpp.tests(text))
        assertEquals(listOf("Last"), c.tests(text))
    }

    @Test
    fun `c and cpp find skips`() {
        val skips =
            arrayOf(
                "GTEST_SKIP();",
                "if (slow) GTEST_SKIP() << \"flaky\";",
                "TEST(CalcTest, DISABLED_Adds) {",
                "TEST_F(DISABLED_CalcTest, Adds) {",
                "TYPED_TEST(CalcTest, DISABLED_Adds) {",
                "DISABLED_AddsManyNumbers) {",
                "DISABLED_AddsManyNumbers)",
                "INSTANTIATE_TEST_SUITE_P(DISABLED_Rows, CalcTest, Values(1, 2));",
                "class DISABLED_CalcTest : public CalcTest {};",
                "#define MAYBE_Adds DISABLED_Adds",
                "TEST_CASE(\"adds\", \"[.]\") {",
                "TEST_CASE(\"adds\", \"[!hide]\") {",
                "TEST_CASE(\"adds\", \"[hide]\") {",
                "TEST_CASE(\"adds\", \"[calc][.integration]\") {",
                "TEST_CASE( \"adds (1)\", \"[calc] [!mayfail]\" ) {",
                "TEST_CASE_METHOD(Fixture, \"adds\", \"[!shouldfail]\") {",
                "CATCH_TEST_CASE(\"adds\", \"[.][calc]\") {",
                "\"[calc][.]\") {",
                "SKIP(\"flaky\");",
                "SKIP();",
                "TEST_CASE(\"adds\" * doctest::skip()) {",
                "TEST_CASE(\"adds\" * doctest::description(\"a\") * doctest::may_fail()) {",
                "TEST_SUITE(\"calc\" * doctest::skip(true)) {",
                "* doctest::skip()) {",
                "BOOST_AUTO_TEST_CASE(adds, * utf::disabled()) {",
                "BOOST_AUTO_TEST_CASE(adds, *boost::unit_test::disabled()) {",
                "BOOST_AUTO_TEST_SUITE(calc, * utf::enable_if<false>())",
                "BOOST_AUTO_TEST_CASE(adds, * utf::expected_failures(1)) {",
                "TEST_IGNORE();",
                "cmocka_set_skip_filter(\"test_adds\");",
                "cmocka_set_test_filter(\"test_divides\");",
                "TEST_IGNORE_MESSAGE(\"flaky\");",
                "IGNORE_TEST(Calc, Adds) {",
                "skip();",
                "Test(calc, adds, .disabled = true) {",
                "TestSuite(calc, .init = setup, .disabled = 1);",
                ".disabled = true) {",
                "cr_skip_test(\"flaky\");",
                "#if 0",
                "#  if 0 // flaky",
                "#elif 0",
                "#if false",
            )
        val none =
            arrayOf(
                "TEST(CalcTest, SkipsDisabledRows) {",
                "EXPECT_EQ(color, DISABLED_COLOR);",
                "TEST_CASE(\"reads [.] tags\", \"[calc]\") {",
                "TEST_CASE(\"adds\", \"[calc][!throws]\") {",
                "REQUIRE(tags == \"[.]\");",
                "TEST_CASE(\"adds\" * doctest::skip(false)) {",
                "auto area = width * skip(2);",
                "parser.skip();",
                "parser->skip();",
                "EXPECT_EQ(text, \"GTEST_SKIP()\");",
                "EXPECT_EQ(text, R\"(a \" GTEST_SKIP())\");",
                "EXPECT_EQ(text, R\"x(a )y\" GTEST_SKIP())x\");",
                "run(); // GTEST_SKIP();",
                "run(); /* GTEST_SKIP(); */",
                "// GTEST_SKIP();",
                "button.disabled = true;",
                "#if 0 < VERSION",
                "#if defined(LINUX)",
                "#if 1",
                "int skipped = 0;",
            )
        listOf(c, cpp).forEach {
            it.assertSkips(*skips)
            it.assertNoSkips(*none)
        }
    }

    @Test
    fun `c and cpp find assertions`() {
        val assertions =
            arrayOf(
                "EXPECT_EQ(Add(2, 2), 4);",
                "ASSERT_TRUE(ready) << \"why\";",
                "EXPECT_THAT(rows, ElementsAre(1, 2));",
                "EXPECT_CALL(mock, Add(2, 2)).Times(1);",
                "ASSERT_NO_FATAL_FAILURE(Run());",
                "ADD_FAILURE() << \"not reached\";",
                "FAIL() << \"not reached\";",
                "REQUIRE(add(2, 2) == 4);",
                "CHECK_FALSE(ready);",
                "CHECK_THROWS_AS(run(), Error);",
                "CATCH_REQUIRE_THAT(a, Equals(b));",
                "STATIC_REQUIRE(ready);",
                "FAIL_CHECK(\"not reached\");",
                "CHECK_EQ(a, b);",
                "BOOST_TEST(add(2, 2) == 4);",
                "BOOST_TEST_REQUIRE(ready);",
                "BOOST_CHECK_EQUAL(a, b);",
                "BOOST_REQUIRE(ready);",
                "BOOST_FAIL(\"not reached\");",
                "BOOST_ERROR(\"not reached\");",
                "CPPUNIT_ASSERT_EQUAL(4, add(2, 2));",
                "CPPUNIT_FAIL(\"not reached\");",
                "TEST_ASSERT_EQUAL_INT(4, add(2, 2));",
                "TEST_FAIL_MESSAGE(\"not reached\");",
                "assert_int_equal(4, add(2, 2));",
                "expect_value(add, a, 2);",
                "fail_msg(\"not reached\");",
                "fail();",
                "ck_assert_int_eq(add(2, 2), 4);",
                "ck_abort_msg(\"not reached\");",
                "cr_assert_eq(add(2, 2), 4);",
                "cr_expect(ready);",
                "assert(add(2, 2) == 4);",
                "static_assert(sizeof(int) == 4);",
            )
        val none =
            arrayOf(
                "#include <assert.h>",
                "#define ASSERT_CLOSE(a, b) \\",
                "#define MY_ASSERT(a) \\",
                "static void assert_close(double a, double b)",
                "CHECK_NOFAIL(ready);",
                "BOOST_TEST_MESSAGE(\"adding\");",
                "BOOST_WARN(ready);",
                "SUCCEED();",
                "WARN(\"adding\");",
                "if (stream.fail()) {",
                "int asserted = 1;",
                "reassert(ready);",
                "log(\"EXPECT_EQ(a, b)\");",
                "run(); // EXPECT_EQ(a, b);",
                "// EXPECT_EQ(a, b);",
            )
        listOf(c, cpp).forEach {
            it.assertAssertions(*assertions)
            it.assertNoAssertions(*none)
        }
        assertEquals(
            listOf("removed 1 assertion from $cppPath and added none: CHECK(ready);"),
            cpp.find("CHECK(ready);\n", "CHECK_NOFAIL(ready);\n", DenyGuard.WEAKER_ASSERTIONS),
        )
    }

    @Test
    fun `a string or a comment of several lines holds no code, and the code after it is read`() {
        val quotes = "\"\"\""
        val strings =
            listOf(
                Triple(cs, "var a = @\"\n/* a \"\"\nAssert.Ignore();\nAssert.True(b);\n\"", "[Fact] public void Last() { }"),
                Triple(
                    cs,
                    "var a = $quotes\n    /* a\n    Assert.Ignore();\n    Assert.True(b);\n    $quotes",
                    "[Fact] public void Last() { }",
                ),
                Triple(cs, "Run(); /* a \"\nAssert.Ignore();\nAssert.True(b);\n*/ Run()", "[Fact] public void Last() { }"),
                Triple(cpp, "auto a = R\"(\n/* a \"\nGTEST_SKIP();\nEXPECT_TRUE(b);\n)\"", "TEST(Calc, Last) {}"),
                Triple(cpp, "auto a = R\"x(\n/* a )y\"\nGTEST_SKIP();\nEXPECT_TRUE(b);\n)x\"", "TEST(Calc, Last) {}"),
                Triple(c, "run(); /* a \"\nTEST_IGNORE();\nTEST_ASSERT(b);\n*/ run()", "TEST(Calc, Last) {}"),
            )
        strings.forEach { (file, string, test) ->
            assertEquals(listOf("Last"), file.tests("$string;\n$test\n"), string)
            assertEquals(emptyList(), file.find("\n", "$string;\n", DenyGuard.ADDED_SKIPS), string)
            assertEquals(emptyList(), file.find("$string;\n", "\n", DenyGuard.WEAKER_ASSERTIONS), string)
        }
        assertEquals(
            listOf("added a skip to $csPath: ; Assert.Ignore();"),
            cs.find("\n", "var a = $quotes\n    b\n    $quotes; Assert.Ignore();\n", DenyGuard.ADDED_SKIPS),
        )
        assertEquals(
            listOf("removed 1 assertion from $csPath and added none: .ShouldBe(text);"),
            cs.find("$quotes\n    b\n    $quotes.ShouldBe(text);\n", "\n", DenyGuard.WEAKER_ASSERTIONS),
        )
    }

    @Test
    fun `a raw string on one line ends only at the mark that opens it`() {
        val five = "\"".repeat(5)
        val four = "\"".repeat(4)
        val strings =
            listOf(
                cpp to "const char* s = R\"x(a )y\" RUN_TEST(fake); GTEST_SKIP(); EXPECT_TRUE(b); )x\";",
                c to "const char* s = u8R\"x(a )\" RUN_TEST(fake); GTEST_SKIP(); EXPECT_TRUE(b); )x\";",
                cs to "var s = $five $four [Fact] public void Fake() { } Assert.Ignore(); Assert.True(b); $five;",
            )
        strings.forEach { (file, string) ->
            assertEquals(emptyList(), file.tests("$string\n"), string)
            assertEquals(emptyList(), file.find("\n", "$string\n", DenyGuard.ADDED_SKIPS), string)
            assertEquals(emptyList(), file.find("$string\n", "\n", DenyGuard.WEAKER_ASSERTIONS), string)
        }
        // The code after it counts, and only a quote that seems to end the name reads as a single one.
        assertEquals(listOf("a )y' b", "Last"), cpp.tests("TEST_CASE(R\"x(a )y\" b)x\") {}\nTEST(Calc, Last) {}\n"))
        assertEquals(1, cs.find("\n", "var s = $five $four $five; Assert.Ignore();\n", DenyGuard.ADDED_SKIPS).size)
        assertEquals(listOf("\""), cpp.tests("TEST_CASE(R\"(\")\") {}\n"))
        assertEquals(1, cpp.find("\n", "run(R\"x(a )y\" b)x\"); GTEST_SKIP();\n", DenyGuard.ADDED_SKIPS).size)
    }

    @Test
    fun `a string that a backslash continues holds no code, whatever the line ends are`() {
        val text = "auto a = \"a \\\n/* RUN_TEST(fake); \\\nGTEST_SKIP(); EXPECT_TRUE(b); \";\nTEST(Calc, Last) {}\n"
        listOf(text, text.replace("\n", "\r\n")).forEach {
            assertEquals(listOf("Last"), cpp.tests(it), it)
            assertEquals(emptyList(), cpp.find("\n", it, DenyGuard.ADDED_SKIPS), it)
            assertEquals(emptyList(), cpp.find(it, "\n", DenyGuard.WEAKER_ASSERTIONS), it)
        }
    }

    @Test
    fun `a test, a skip or an assertion may move between the files of c and cpp, in any order of the two`() {
        val text = "TEST(Calc, Adds) {\n    GTEST_SKIP();\n    EXPECT_TRUE(ready);\n}\n"
        val paths = listOf("tests/a.c", "tests/a.h", "tests/a.cc")
        val languages = listOf(CFamilyTestLanguages.C, CFamilyTestLanguages.CPP)
        for (order in listOf(languages, languages.reversed())) {
            for (from in paths) {
                for (to in paths - from) {
                    val moved = listOf(TestFile(from, text, from, "\n"), TestFile(newPath = to, newText = text))
                    assertEquals(emptyList(), DenyGuards.find(DenyGuard.entries, order, moved), "$from to $to, ${order.map { it.name }}")
                }
            }
        }
        // The test files of another language are not the same.
        val gone = listOf(TestFile("tests/a.cc", text, "tests/a.cc", "\n"), TestFile(newPath = "tests/a.cs", newText = text))
        assertEquals(
            listOf("removed test Adds from tests/a.cc"),
            DenyGuards.find(listOf(DenyGuard.DELETED_TESTS), languages + CFamilyTestLanguages.CSHARP, gone).map { it.message },
        )
    }

    // bounded work

    @Test
    fun `the languages of the C family read long and hostile input with no stack overflow, quickly`() {
        val inputs =
            listOf(
                "[Fact(" + "x".repeat(16_000) + ")]\npublic void A() {}",
                "[Fact(" + "(a)".repeat(4_000) + ")]\npublic void A() {}",
                "[Fact" + "(".repeat(8_000),
                "[A(".repeat(4_000),
                "[A<".repeat(4_000),
                "[Fact(Skip".repeat(1_500),
                "[Fact(" + "a, ".repeat(1_300) + "Skip = \"a\")]",
                "[" + "A(\"b\"), ".repeat(2_000) + "Fact]\npublic void A() {}",
                "[" + "A, ".repeat(4_000) + "Ignore",
                "[Fact]\n" + "[InlineData(\"]\")]\n".repeat(2_000) + "public void A() {}",
                "[Fact]".repeat(1_000),
                "[Fact]" + " // a\n".repeat(4_000) + "public void A() {}",
                "[Fact]" + "\n".repeat(16_000),
                "[Fact] " + "public ".repeat(2_000) + "void A() {}",
                "[Fact] A" + "<a".repeat(6_000),
                "[" + "a.".repeat(8_000) + "Fact]",
                "a.".repeat(8_000) + "Assert.Equal(",
                "Assert.A" + "<a".repeat(6_000),
                "new TestCaseData(1)" + ".A(1)".repeat(3_000) + ".Ignore(",
                "new A.".repeat(3_000) + "SkipException",
                "@\"" + "\"\"".repeat(8_000),
                "@\"a".repeat(5_000),
                "\"\"\"".repeat(5_000),
                "\"\"\"a\n".repeat(3_000),
                "$".repeat(16_000) + "\"",
                "\"".repeat(16_001),
                "\"" + "\\\"".repeat(8_000),
                "'".repeat(16_000),
                "'\\".repeat(8_000),
                "/*".repeat(8_000),
                "a /* ".repeat(3_000),
                "R\"(".repeat(4_000),
                "R\"(" + ")a".repeat(8_000),
                "R\"abcdefghijklmnop".repeat(900),
                "a".repeat(16_000),
                " ".repeat(16_000) + "TEST(A, B)",
                "a ".repeat(8_000) + "RUN_TEST(a)",
                "A_".repeat(8_000) + "ASSERT(",
                "assert_".repeat(2_500),
                "TEST(".repeat(3_000),
                "TEST(" + "a::".repeat(5_000) + "A, B)",
                "TEST_CASE(\"a\", \"" + "[a]".repeat(5_000) + "[.]\")",
                "TEST_CASE(\"a\", \"[".repeat(1_000),
                "TEST_CASE(" + "\"a\" ".repeat(4_000),
                "TEST_CASE((" + "a, ".repeat(5_000),
                "TEST_CASE_".repeat(1_600),
                "TEST_".repeat(3_000),
                "\"a\" " + "* a::".repeat(3_000) + "skip()",
                "* " + "a::".repeat(5_000) + "disabled()",
                "Theory(" + "(a), ".repeat(3_000) + "a, b)",
                "tcase_add_test(" + "a".repeat(16_000),
                "tcase_add_test(".repeat(1_000),
                "static ".repeat(2_300) + "void test_a() {",
                "void test_a(".repeat(1_300),
                "void test_a(" + "a, ".repeat(5_000) + ") {",
                "#define ".repeat(2_000) + "ASSERT(",
                "#" + " ".repeat(16_000) + "if 0",
            )
        listOf(CFamilyTestLanguages.CSHARP, CFamilyTestLanguages.CPP).forEach { assertReadsQuickly(it, inputs) }
    }
}
