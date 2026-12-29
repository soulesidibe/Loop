package loop.core.verify

import loop.core.workflow.DenyGuard
import loop.core.workflow.RubyDartSpecTestLanguages
import loop.core.workflow.TestLanguage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Ruby and Dart, and the Kotest and Quick specs, which a workflow names in `guards.languages`. No git. */
class RubyDartSpecTestLanguagesTest {
    // ruby

    private val rbPath = "spec/calc_spec.rb"
    private val ruby = GuardedTestFile(RubyDartSpecTestLanguages.RUBY, rbPath)

    @Test
    fun `ruby reads the test files of RSpec, Minitest and Rails, not the source that has test in its name`() {
        ruby.assertFiles(
            tests =
                listOf(
                    rbPath,
                    "spec/support/shared_examples.rb",
                    "app/components/button_spec.rb",
                    "test/test_calc.rb",
                    "test/models/order_test.rb",
                    "engines/shop/test/models/order_test.rb",
                    "gems/calc/test/test_calc.rb",
                ),
            others =
                listOf(
                    "lib/calc.rb",
                    "lib/calc/test_parser.rb",
                    "lib/calc/test/errors.rb",
                    "app/models/ab_test.rb",
                    "lib/spec/calc.rb",
                    "Gemfile",
                ),
        )
    }

    @Test
    fun `ruby loses the tests of a file renamed to a name that only its folder makes a test file`() {
        val spec = "it 'adds' do\n  expect(add(2, 2)).to eq 4\nend\n"
        val minitest = "class CalcTest < Minitest::Test\n  def test_adds\n    assert_equal 4, add(2, 2)\n  end\nend\n"
        val test = GuardedTestFile(RubyDartSpecTestLanguages.RUBY, "test/calc_test.rb")

        ruby.assertRenameLoses("spec/calc_examples.rb", spec, "1 test: adds")
        ruby.assertRenameKeeps(spec, "spec/sums_spec.rb", "spec/models/calc_spec.rb", "packs/shop/spec/calc_spec.rb")
        test.assertRenameLoses("test/calc_cases.rb", minitest, "1 test: test_adds")
        test.assertRenameKeeps(minitest, "test/sums_test.rb", "test/test_calc.rb", "test/models/calc_test.rb")
    }

    @Test
    fun `ruby loses the tests of a spec that leaves the spec folder, and keeps a test file that Rake collects`() {
        val spec = "it 'adds' do\n  expect(add(2, 2)).to eq 4\nend\n"
        val minitest = "class CalcTest < Minitest::Test\n  def test_adds\n    assert_equal 4, add(2, 2)\n  end\nend\n"
        val test = GuardedTestFile(RubyDartSpecTestLanguages.RUBY, "test/calc_test.rb")

        ruby.assertRenameLoses("app/calc_spec.rb", spec, "1 test: adds")
        ruby.assertRenameLoses("test/calc_spec.rb", spec, "1 test: adds")
        test.assertRenameKeeps(minitest, "test/testcalc.rb", "test/test_helper.rb")
        test.assertRenameLoses("test/unit/testcalc.rb", minitest, "1 test: test_adds")
        test.assertRenameLoses("test/calctest.rb", minitest, "1 test: test_adds")
    }

    @Test
    fun `ruby finds the tests of RSpec`() {
        val text =
            """
            |RSpec.describe Calc do
            |  subject { described_class.new }
            |  let(:rows) { %w[it test] }
            |
            |  it "adds" do
            |    expect(subject.add(2, 2)).to eq 4
            |  end
            |  it 'does not "round"', :slow do
            |  end
            |  it("divides by #{rows["a"]}") { expect(1).to eq 1 }
            |  it(
            |    "wraps",
            |    :slow
            |  ) do
            |  end
            |  xit "is off" do
            |  end
            |  fspecify 'is alone' do
            |  end
            |  pending "comes later" do
            |  end
            |  scenario "signs in" do
            |  end
            |  it described_class.name do
            |  end
            |  its(:size) { is_expected.to eq 1 }
            |  it { is_expected.to be_valid }
            |  it do
            |    is_expected.to be_odd
            |  end
            |  [1, 2].each { |n| it "takes #{n}" do end }
            |  it_behaves_like "a number"
            |  context "when it is off" do
            |    before { rows.map { it } }
            |  end
            |  # it "is a comment" do
            |=begin
            |  it "is in a block" do
            |  end
            |=end
            |  %q(kept) # it "is after code" do
            |end
            """.trimMargin()

        assertEquals(
            listOf(
                "adds",
                "does not \"round\"",
                "divides by #{rows[\"a\"]}",
                "wraps",
                "is off",
                "is alone",
                "comes later",
                "signs in",
                "described_class.name",
                ":size",
                "it",
                "it",
                "takes #{n}",
                "a number",
            ),
            ruby.tests(text),
        )
    }

    @Test
    fun `ruby finds the tests of Minitest, test-unit, Rails and shoulda`() {
        val text =
            """
            |class CalcTest < Minitest::Test
            |  def setup; end
            |  def test_adds
            |    assert_equal 4, add(2, 2)
            |  end
            |  def test_empty?() = assert(true)
            |  def testCamel; end
            |  def tested_rows; end
            |  def helper; end
            |  define_method("test_row_#{n}") { assert n }
            |  test "saves the order" do
            |  end
            |  test('refuses') { assert_raises(Error) { save } }
            |  should "be valid" do
            |  end
            |  should validate_presence_of(:name)
            |  test = "not a test"
            |end
            """.trimMargin()

        assertEquals(
            listOf("test_adds", "test_empty?", "testCamel", "test_row_#{n}", "saves the order", "refuses", "be valid"),
            ruby.tests(text),
        )
    }

    @Test
    fun `ruby refutes a removed test, and accepts one that lost a skip, new quotes or another expected value`() {
        val old = "it \"adds\" do\n  skip \"later\"\n  expect(1).to eq 1\nend\nit { is_expected.to eq 1 }\n"

        fun deleted(new: String) = ruby.find(old, new, DenyGuard.DELETED_TESTS)

        assertEquals(listOf("removed test adds from $rbPath"), deleted("it { is_expected.to eq 1 }\n"))
        assertEquals(listOf("removed test it from $rbPath"), deleted("it \"adds\" do\nend\n"))
        assertEquals(listOf("removed test adds from $rbPath"), deleted(old.replace("it \"adds\"", "# it \"adds\"")))
        assertEquals(listOf("removed tests adds, it from $rbPath"), deleted("=begin\n$old=end\n"))
        assertEquals(emptyList(), deleted("it 'adds' do\n  expect(1).to eq 1\nend\nit { is_expected.to eq 2 }\n"))
        // A pending example that runs again keeps its name.
        assertEquals(emptyList(), ruby.find("pending 'adds' do\nend\n", "it 'adds' do\nend\n", DenyGuard.DELETED_TESTS))
    }

    @Test
    fun `ruby finds skips and assertions`() {
        ruby.assertSkips(
            "skip",
            "skip \"later\"",
            "skip('later') if ci?",
            "skip unless ENV['CI']",
            "before { skip }",
            "ci? and skip 'later'",
            "it('adds') { skip }",
            "pending 'broken'",
            "pending",
            "omit('later')",
            "omit_if(ci?)",
            "xit 'adds' do",
            "xdescribe Calc do",
            "RSpec.xdescribe Calc do",
            "fit 'adds' do",
            "fit { is_expected.to eq 1 }",
            "fdescribe '#add' do",
            "RSpec.fdescribe Calc do",
            "fcontext(\"when it is off\") do",
            "fit(",
            "focus",
            "focus def test_adds",
            "it 'adds', skip: true do",
            "it 'adds', skip: 'later' do",
            "it 'adds', :slow, :focus do",
            "it('adds', focus: true) { expect(1).to eq 1 }",
            "context 'when off', :skip => 'later' do",
            "RSpec.describe Calc, pending: 'later' do",
            "should_eventually 'be valid' do",
            "raise Minitest::Skip, 'later'",
        )
        ruby.assertNoSkips(
            "it 'does not; skip rows' do",
            "it \"reads and skip: true\" do",
            "puts 'x' # then; skip",
            "skip = 3",
            "skip += 1",
            "skip, rest = rows",
            "rows.skip(2)",
            "rows.each { |r| r.skip }",
            "skip_before_action :login",
            "Order.pending",
            "pending.each { |order| order.save }",
            "get :index, params: { skip: true }",
            "it('lists') { get :skip }",
            "it 'lists', skip: false do",
            "it 'adds', status: :pending do",
            "let(:pending) { 1 }",
            "states = %w[; skip pending]",
            "fit = 3",
            "model.fit(rows)",
            "fit(rows)",
            "field.focus",
            "def skip; end",
        )
        ruby.assertAssertions(
            "assert_equal 4, add(2, 2)",
            "assert(value)",
            "assert !value",
            "refute_nil value",
            "assert_difference('Order.count') { save }",
            "page.assert_text 'Saved'",
            "assert_no_errors",
            "it('adds') { assert_no_errors! }",
            "expect_no_offenses",
            "expect(value).to eq 4",
            "expect { save }.to raise_error(Oops)",
            "expect do",
            "end.to change(Order, :count)",
            ".to eq(4)",
            "it { is_expected.to be_valid }",
            "it { should validate_presence_of(:name) }",
            "value.should == 4",
            "value.should_not be_nil",
            "value.must_equal 4",
            "must_equal({ 'a' => 1 })",
            "_(value).wont_be_nil",
            "expect_any_instance_of(Calc).to receive(:add)",
            "mock.expect :add, 4",
            "calc.expects(:add).returns(4)",
            "flunk 'not reached'",
        )
        ruby.assertNoAssertions(
            "it 'should assert (x)' do",
            "should 'be valid' do",
            "def assert_valid(order)",
            "assert = 1",
            "expected = 4",
            "if expect_failure",
            "assertions",
            "must_be_set = true",
            "You should look at the rows",
            "value = add(2, 2) # assert value",
            "# assert value",
            "require 'minitest/assertions'",
        )
    }

    // dart

    private val dartPath = "test/calc_test.dart"
    private val dart = GuardedTestFile(RubyDartSpecTestLanguages.DART, dartPath)

    @Test
    fun `dart reads the test files of Dart and Flutter`() {
        dart.assertFiles(
            tests =
                listOf(
                    dartPath,
                    "test/helpers/pump.dart",
                    "integration_test/app_test.dart",
                    "packages/calc/test/src/calc_test.dart",
                    "app/integration_test/app_test.dart",
                ),
            others = listOf("lib/calc.dart", "lib/ab_test.dart", "lib/quiz/test/test_page.dart", "test/calc_test.json"),
        )
    }

    @Test
    fun `dart loses the tests of a file renamed to a name that only its folder makes a test file`() {
        val text = "void main() {\n  test('adds', () {\n    expect(add(2, 2), 4);\n  });\n}\n"

        dart.assertRenameLoses("test/calc_cases.dart", text, "1 test: adds")
        dart.assertRenameKeeps(text, "test/sums_test.dart", "test/src/calc_test.dart", "integration_test/calc_test.dart")
    }

    @Test
    fun `dart finds the tests of package test, Flutter, bloc_test and the like`() {
        val q = "'''"
        val d = "\"\"\""
        val text =
            """
            |void main() {
            |  test('adds', () { expect(add(2, 2), 4); });
            |  test("doesn't round", () async {});
            |  test(r'matches \d', () {});
            |  test(
            |    'wraps',
            |    () {},
            |  );
            |  test('row ${'$'}{row['a']}', () {});
            |  test(${q}it's long$q, () {});
            |  test(r${q}raw \d$q, () {});
            |  test(r${d}raw "too" $d, () {});
            |  testResponsive(r${q}raw helper$q, () {});
            |  test(row.name, () {});
            |  testWidgets('shows a button', (tester) async {});
            |  testGoldens('looks right', (tester) async {});
            |  testResponsive('fits', (tester) async {});
            |  blocTest<CounterBloc, Map<String, List<int>>>(
            |    'emits one',
            |    build: () => CounterBloc(),
            |    expect: () => [1],
            |  );
            |  patrolTest('signs in', (${'$'}) async {});
            |  group('a group', () {});
            |  // test('is a comment', () {});
            |  testParse('1 + 2', '3');
            |  latest('news', () {});
            |  pattern.test('x');
            |  /*
            |  test('is in a block', () {});
            |  */
            |}
            |class ReflectiveTest {
            |  Future<void> test_reflective() async {}
            |}
            """.trimMargin()

        assertEquals(
            listOf(
                "adds",
                "doesn't round",
                "matches \\d",
                "wraps",
                "row ${'$'}{row['a']}",
                "it's long",
                "raw \\d",
                "raw \"too\" ",
                "raw helper",
                "row.name",
                "shows a button",
                "looks right",
                "fits",
                "emits one",
                "signs in",
                "test_reflective",
            ),
            dart.tests(text),
        )
        assertEquals(
            listOf("removed test wraps from $dartPath"),
            dart.find(text, text.replace("    'wraps',", "    // 'wraps',"), DenyGuard.DELETED_TESTS),
        )
        assertEquals(emptyList(), dart.find(text, text.replace("'adds'", "\"adds\""), DenyGuard.DELETED_TESTS))
    }

    @Test
    fun `dart finds skips and assertions`() {
        dart.assertSkips(
            "@Skip('later')",
            "@Skip()",
            "@OnPlatform({'mac-os': Skip('later')})",
            "}, skip: true);",
            "}, skip: 'later');",
            "}, skip: isCi);",
            "}, timeout: Timeout.none, skip: isCi || isWeb);",
            "skip: true,",
            "skip: \"later\",",
            "skip: !Platform.isMacOS,",
            "skip: kIsWeb ? 'later' : null,",
            "skip: kIsWeb,",
            "skip: Platform.isWindows, // later",
            "skip:",
            "test('adds', () {}, skip: true);",
            "test('adds', () {}, solo: true);",
            "solo: true,",
            "markTestSkipped('later');",
            "@skippedTest",
        )
        dart.assertNoSkips(
            "}, skip: false);",
            "skip: false,",
            "skip: null,",
            "skip: 1,",
            "}, skip: 1);",
            "skip: offset,",
            "skip: page.index * 10,",
            "final page = await repo.list(skip: offset, take: 10);",
            "rows.skip(2);",
            "test('has no skip: true', () {",
            "test('adds', () { // skip: true",
            "}, // skip: slow",
            "}, timeout: slow, // skip: isCi",
            "skip: offset // ? true",
            "test('''it's on, skip: true''', () {",
            "final json = {'skip': true};",
            "noskip: true,",
        )
        dart.assertAssertions(
            "expect(add(2, 2), 4);",
            "await expectLater(stream, emits(4));",
            "stream.listen(expectAsync1((value) {}));",
            "verify(() => calc.add(2, 2)).called(1);",
            "verify(calc.add(2, 2)).called(1);",
            "verifyNever(() => calc.add(any(), any()));",
            "verifyNoMoreInteractions(calc);",
            "fail('not reached');",
            "check<int>(value).equals(4);",
            "expect: () => [1],",
            "verify: (_) {",
            "await screenMatchesGolden(tester, 'button');",
        )
        dart.assertNoAssertions(
            "final expected = 4;",
            "expected(4);",
            "import 'package:test/expect.dart';",
            "void expectButton(String label) {",
            "Future<void> expectButton(String label) async {",
            "test('should expect(x)', () {",
            "add(2, 2); // expect(4)",
        )
    }

    // kotest

    private val ktPath = "calc/src/test/kotlin/CalcSpec.kt"
    private val kotest = GuardedTestFile(RubyDartSpecTestLanguages.KOTEST, ktPath)

    @Test
    fun `kotest reads the Kotlin test files, and the specs of a test folder`() {
        val language = RubyDartSpecTestLanguages.KOTEST
        assertEquals(TestLanguage.KOTLIN.name, language.replaces)
        assertEquals(emptyList(), TestLanguage.KOTLIN.files - language.files.toSet())
        kotest.assertFiles(
            tests = listOf(ktPath, "calc/CalcTest.kt", "shared/src/commonTest/kotlin/Rows.kt", "calc/test/CalcSpec.kt"),
            others = listOf("ui/src/main/kotlin/FontSpec.kt", "ui/src/main/java/ui/NavGraphSpec.kt", "calc/CalcSpec.java"),
        )
    }

    @Test
    fun `kotest finds the tests of every spec style, and those of JUnit`() {
        val text =
            """
            |class CalcSpec : FunSpec({
            |    test("adds") { add(2, 2) shouldBe 4 }
            |    test("adds ${'$'}{rows["a"]}").config(invocations = 3, tags = setOf(Slow)) {
            |    }
            |    xtest("is off") {
            |    }
            |    test("!is banged") {
            |    }
            |    test("f:is alone") {
            |    }
            |    test("is long " +
            |        "and wraps") {
            |    }
            |    test(row.name) {
            |    }
            |    context("a context") {
            |    }
            |    withData(1, 2) { it shouldBe 1 }
            |    // test("is a comment") {}
            |})
            |class Describes : DescribeSpec({ describe("a group") { it("describes") { } } })
            |class Shoulds : ShouldSpec({ should("be four") { } })
            |class Features : FeatureSpec({ feature("a feature") { scenario("signs in") { } } })
            |class Behaves : BehaviorSpec({ given("a") { `when`("b") { then("c") { } } } })
            |class Expects : ExpectSpec({
            |    expect("a sum") {
            |    }
            |})
            |class Strings : StringSpec({
            |    "strings.length" {
            |    }
            |    "has a config".config(enabled = true) {
            |    }
            |})
            |class Words : WordSpec({
            |    "a list" should {
            |        "have a size" { }
            |    }
            |})
            |class Free : FreeSpec({
            |    "a root" - {
            |        "a leaf" { }
            |    }
            |})
            |class JUnit {
            |    @Test
            |    fun `is JUnit`() { expect("ab") { a + b } }
            |}
            """.trimMargin()

        assertEquals(
            listOf(
                "adds",
                "adds ${'$'}{rows[\"a\"]}",
                "is off",
                "is banged",
                "is alone",
                "is long ",
                "row.name",
                "withData",
                "describes",
                "be four",
                "signs in",
                "c",
                "a sum",
                "strings.length",
                "has a config",
                "have a size",
                "a leaf",
                "`is JUnit`",
            ),
            kotest.tests(text),
        )
        // The built in Kotlin sees the JUnit test alone, as before.
        val file = TestFile(ktPath, text)
        assertEquals(
            listOf("deleted test file $ktPath (1 test: `is JUnit`)"),
            DenyGuards.find(listOf(DenyGuard.DELETED_TESTS), TestLanguage.BUILT_IN, listOf(file)).map { it.message },
        )
        assertEquals(emptyList(), kotest.find(text, text.replace("\"!is", "\"is"), DenyGuard.DELETED_TESTS))
    }

    @Test
    fun `kotest refutes a prefix that turns a test off, wherever the lines break`() {
        val specs =
            listOf(
                "test(\"adds\") {\n}\n",
                "test(\n    \"adds\",\n) {\n}\n",
                "expect(\"adds\") {\n}\n",
                "expect(\n    \"adds\"\n) {\n}\n",
                "expect(\"adds\")\n    .config(invocations = 2) {\n}\n",
                "\"adds\" {\n}\n",
                "\"adds\"\n    .config(invocations = 2) {\n}\n",
            )
        for (spec in specs) {
            assertEquals(listOf("adds"), kotest.tests(spec), spec)
            for (prefix in listOf("!", "f:")) {
                val off = spec.replace("\"adds", "\"${prefix}adds")
                assertTrue(kotest.find(spec, off, DenyGuard.DELETED_TESTS, DenyGuard.ADDED_SKIPS).isNotEmpty(), off)
            }
        }
    }

    @Test
    fun `kotest finds skips and assertions, those of JUnit too`() {
        kotest.assertSkips(
            "@Disabled(\"later\")",
            "@Ignored",
            "@EnabledIf(LinuxOnly::class)",
            "xtest(\"adds\") {",
            "xit(\"adds\") {",
            "xdescribe(\"a group\") {",
            "xGiven(\"a\") {",
            "ftest(\"adds\") {",
            "fdescribe(\"a group\") {",
            "ftest(",
            "expect(\"!a sum\") {",
            "expect(\"f:a sum\") {",
            "expect(\"!a sum\").config(invocations = 2) {",
            "test(\"!adds\") {",
            "context(\"f:a group\") {",
            "\"!adds\" {",
            "\"f:adds\" {",
            "\"!a list\" should {",
            "\"!a root\" - {",
            "\"a list\" xshould {",
            "\"!adds\".config(invocations = 2) {",
            "test(\"adds\").config(enabled = false) {",
            "test(\"adds\").config(tags = setOf(Slow), enabled = isLinux) {",
            "\"adds\".config(enabledIf = { isLinux }) {",
            "override fun defaultTestCaseConfig() = TestCaseConfig(enabled = false)",
            "throw TestAbortedException()",
        )
        kotest.assertNoSkips(
            "test(\"adds\").config(enabled = true) {",
            "test(\"adds\").config(tags = setOf(Slow)) { flags.enabled = false }",
            "test(\"has no .config(enabled = false)\") {",
            "val user = user.copy(enabled = false)",
            "\"!adds\" to 4,",
            "expect(\"!a\") { mark + letter }",
            "test(\"adds\").config( // enabled = false",
            "\"!adds\" shouldBe text",
            "text shouldBe \"xtest(\"",
            "graph.xit(\"adds\")",
            "fit(rows)",
            "import io.kotest.core.annotation.Ignored",
            "run() // xtest(\"adds\")",
        )
        kotest.assertAssertions(
            "value shouldBe 4",
            "value should beEmpty()",
            "\"abc\" should startWith(\"a\")",
            "shouldThrow<Oops> { save() }",
            "checkAll<Int, Int> { a, b ->",
            "rows.forAll {",
            "assertEquals(4, value)",
            "verify { calc.add(2, 2) }",
            "coVerify(exactly = 1) { repository.save(4) }",
        )
        kotest.assertNoAssertions(
            "\"a list\" should {",
            "should(\"be four\") {",
            "test(\"it should be four\") {",
            "val should = 4",
        )
    }

    // quick

    private val swiftPath = "CalcTests/CalcSpec.swift"
    private val quick = GuardedTestFile(RubyDartSpecTestLanguages.QUICK, swiftPath)

    @Test
    fun `quick reads the Swift test files, and the specs of a spec folder`() {
        val language = RubyDartSpecTestLanguages.QUICK
        assertEquals(TestLanguage.SWIFT.name, language.replaces)
        assertEquals(emptyList(), TestLanguage.SWIFT.files - language.files.toSet())
        quick.assertFiles(
            tests = listOf(swiftPath, "Tests/CalcTests/Rows.swift", "CalcSpecs/CalcSpec.swift", "CalcTest/CalcSpec.swift"),
            others = listOf("Sources/UI/FontSpec.swift", "Sources/ApiSpecs/Api.swift"),
        )
    }

    @Test
    fun `quick finds the tests of Quick, XCTest and Swift Testing`() {
        val text =
            """
            |final class CalcSpec: QuickSpec {
            |    override class func spec() {
            |        describe("a calc") {
            |            it("adds") { expect(add(2, 2)).to(equal(4)) }
            |            it("adds \(rows["a"] ?? "")") {
            |            }
            |            xit("is off") {
            |            }
            |            fit("is alone") {
            |            }
            |            pending("comes later") {
            |            }
            |            it("has flags", flags: [:]) {
            |            }
            |            it(row.name) {
            |            }
            |            itBehavesLike("a number")
            |            itBehavesLike(Edible.self) { 1 }
            |            // it("is a comment") {}
            |            commit("not a test")
            |        }
            |    }
            |}
            |final class CalcTests: XCTestCase {
            |    func testAdds() {}
            |}
            |@Test func divides() {}
            """.trimMargin()

        assertEquals(
            listOf(
                "adds",
                "adds \\(rows[\"a\"] ?? \"\")",
                "is off",
                "is alone",
                "comes later",
                "has flags",
                "row.name",
                "a number",
                "Edible.self",
                "testAdds",
                "divides",
            ),
            quick.tests(text),
        )
        assertEquals(emptyList(), quick.find(text, text.replace("xit(", "it("), DenyGuard.DELETED_TESTS))
    }

    @Test
    fun `quick finds skips and assertions, those of XCTest too`() {
        quick.assertSkips(
            "xit(\"adds\") {",
            "xdescribe(\"a calc\") {",
            "xcontext(\"when off\") {",
            "xitBehavesLike(\"a number\")",
            "pending(\"adds\") {",
            "fit(\"adds\") {",
            "fdescribe(\"a calc\") {",
            "fitBehavesLike(Edible.self)",
            "fit(",
            "pending(",
            "it(\"adds\", flags: [Filter.focused: true]) {",
            "throw XCTSkip(\"later\")",
            "@Test(.disabled(\"later\"))",
        )
        quick.assertNoSkips(
            "it(\"does not xit(\\\"adds\\\")\") {",
            "state = .pending(\"adds\")",
            "case pending(String)",
            "label.fit(\"adds\")",
            "fit(size)",
            "add() // xit(\"adds\")",
        )
        quick.assertAssertions(
            "expect(value).to(equal(4))",
            "expect { try save() }.to(throwError())",
            "await expect(value).toEventually(equal(4))",
            ".to(equal(4))",
            ".toEventuallyNot(beNil())",
            "waitUntil { done in",
            "fail(\"not reached\")",
            "XCTAssertEqual(value, 4)",
            "#expect(value == 4)",
        )
        quick.assertNoAssertions(
            "it(\"should expect(4)\") {",
            "let expected = 4",
            "func expect(_ value: Int) {",
            "logger.fail(\"x\")",
        )
    }

    @Test
    fun `quick reads the require macro of Swift Testing as an assertion, not as the require of Nimble`() {
        quick.assertAssertions("let sum = try #require(value)")
    }

    // bounded work

    @Test
    fun `ruby, dart, kotest and quick read long and hostile input with no stack overflow, quickly`() {
        val inputs =
            listOf(
                "it \"" + "\\\"".repeat(8_000),
                "it \"a\n".repeat(4_000),
                "it(\"a".repeat(4_000),
                "it '" + "#{a}".repeat(4_000) + "' do",
                "it \"" + "#{".repeat(8_000),
                "it a" + ".a".repeat(8_000),
                "it a(" + "a, ".repeat(5_000) + ") do",
                "it a, " + "do_".repeat(5_000),
                "skip \"a\", " + "{".repeat(8_000),
                " ".repeat(16_000) + "it 'a'",
                ("|" + " ".repeat(100)).repeat(150) + "it",
                "it 'a', " + "a: 1, ".repeat(600) + "skip: true do",
                "\"".repeat(4_001) + "; skip",
                "%w[".repeat(1_300) + "; skip",
                "; ".repeat(2_000) + "skip",
                "def test_" + "a".repeat(16_000),
                "assert_".repeat(2_000),
                "test('" + "\\'".repeat(8_000),
                "test('''" + "a'".repeat(8_000),
                "test('''\n".repeat(2_000),
                "test('" + "\${a}".repeat(4_000) + "', () {",
                "test<" + "<a>".repeat(5_000),
                "test".repeat(4_000) + "('a', (",
                "test(" + "a.".repeat(8_000) + ", (",
                "}, " + "a: 1, ".repeat(600) + "skip: a",
                "skip: a".repeat(550),
                "expect<".repeat(570),
                "test(\"a\"" + " + \"a\"".repeat(3_000) + ") {",
                "test(\"a\").config(" + "a(b), ".repeat(3_000) + ") {",
                "test(\"a\").config(".repeat(1_000),
                "x.config(" + "a(b), ".repeat(650) + "enabled = false)",
                ".config(".repeat(500),
                "\"a\" ".repeat(4_000) + "{",
                "\"!" + "a".repeat(4_000) + "\" {",
                "it(\"" + "\\(".repeat(8_000),
                "it(\"" + "\\(a(b))".repeat(2_000) + "\")",
                "a should ".repeat(450) + "{",
                "xit".repeat(1_300) + "(",
            )
        RubyDartSpecTestLanguages.ALL.forEach { assertReadsQuickly(it, inputs) }
    }
}
