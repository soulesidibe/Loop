package loop.core.workflow

/**
 * More of the [NamedTestLanguages]: Ruby and Dart, and the Kotest and Quick specs, which are read with the tests of the
 * built in language they replace. Every repeated group is possessive here too.
 */
object RubyDartSpecTestLanguages {
    /**
     * A line up to its first [target] that is not in a [string] and not after a [comment]. A quote with no end is a
     * character, and an escape is read whole, so the quotes escaped after it are not each tried as a string.
     */
    private fun outside(
        string: String,
        comment: String,
        target: String,
    ): String = """^(?:(?!$target|$comment)(?:$string|\\.|[^\n]))*+(?:$target)"""

    // ruby

    /** What each kind of quotes holds, without them, an interpolation with quotes of its own included. */
    private const val RUBY_DOUBLE = """(?:\\.|#\{[^{}\n]*+}|[^"\\\n])*+"""
    private const val RUBY_SINGLE = """(?:\\.|[^'\\\n])*+"""

    /** A string, or a percent literal such as `%w[skip pending]`. */
    private const val RUBY_STRING =
        """"$RUBY_DOUBLE"|'$RUBY_SINGLE'|`(?:\\.|[^`\\\n])*+`|""" +
            """%[wWiIqQr]?+(?:\[[^\[\]\n]*+]|\([^()\n]*+\)|\{[^{}\n]*+}|<[^<>\n]*+>)"""

    private const val RUBY_COMMENT = """(?<!\S)#(?!\{)"""

    /** Where a call with no receiver starts: a line, a block, or the statement after a keyword. */
    private const val RUBY_START = """(?:^|[;{|]|\b(?:then|do|and|or|else)\b)[ \t]*+"""

    private const val RSPEC_TEST = """(?:it|specify|example|scenario)"""
    private const val RSPEC_CALL = """(?:it|specify|example|scenario|describe|context|feature)"""

    /** A `skip` that is a call, not a variable that is set, read or passed on. */
    private const val RUBY_SKIP_CALL =
        """(?:skip|pending|pend|omit(?:_if|_unless)?+)(?![\w:?!]|[ \t]*+(?:[.,)\]]|&&|\|\||[-+*/<>%?=]++(?=[ \t])|=))"""

    private const val RUBY_SKIP =
        """$RUBY_START(?:$RUBY_SKIP_CALL|should_eventually\b|focus(?=[ \t]*+(?:$|;|def\b|["']))|""" +
            """(?:RSpec\.)?+(?:x$RSPEC_CALL(?=[ \t]*+(?:["':{(]|do\b|[A-Z]))|""" +
            """f$RSPEC_CALL(?=[ \t]*+(?:["':{]|\([ \t]*+(?:["':A-Z]|$)|do\b|[A-Z]))))|""" +
            """\braise[ \t(]++(?:::)?+(?:Minitest::Skip|RSpec::Core::Pending)\b"""

    /** The metadata of an example or a group that turns it off or runs it alone: `skip: 'later'`, `:focus`. */
    private const val RSPEC_METADATA =
        """(?<![\w:])(?:skip|pending|focus):[ \t]*+(?!false\b|nil\b)|""" +
            """[,(][ \t]*+:(?:skip|pending|focus)\b(?![ \t]*+=>[ \t]*+(?:false|nil)\b)"""

    private const val RUBY_ASSERTION =
        """(?<![\w:$@])(?<!def )(?<!def self\.)(?:assert|refute)(?:\w*+[?!]?+(?=[ \t]*+\(|[ \t]++(?![ \t=,.)\]}&|;]))|""" +
            """_\w++[?!]?+(?=[ \t]*+(?:$|[;}])))|""" +
            """(?<![\w.:$@])(?<!def )expect(?!ed|ation|ing)\w*+(?=[ \t]*+[({]|[ \t]++do\b)|\bexpect_no_\w++$|""" +
            """(?<![\w.])(?:is|are)_expected\b|\.expects?+[ \t(]++:|""" +
            """\.should(?:_not)?+(?:_receive)?+\b(?![ \t]*+=(?![=~]))|""" +
            """(?:^|[{;]|\bdo\b)[ \t]*+should(?:_not)?+[ \t(]++[a-z]|\.(?:must|wont)_\w++|""" +
            """^(?:must|wont)_(?:equal|be|include|match|raise)\w*+(?:\(|[ \t]++[^\s=])|""" +
            """(?<![\w.:$@])(?<!def )flunk\b|""" +
            """(?:^|[})]|\bend)\.(?:to|not_to|to_not)[ \t(]"""

    /**
     * Ruby with RSpec, Minitest, test-unit, Rails and shoulda. An example with no text, `it { is_expected.to eq 4 }`, is
     * named `it`, so they are counted and another expected value deletes none.
     */
    val RUBY =
        TestLanguage(
            name = "ruby",
            // Not every file of a `test` folder or named `*_test`: `lib/rack/test/utils.rb` and `ab_test.rb` are source.
            files =
                listOf(
                    "**/*_spec.rb",
                    "**/test/**/*_test.rb",
                    "**/test/**/test_*.rb",
                    "spec/**/*.rb",
                    "test/**/*.rb",
                ),
            test =
                """(?:^|;)[ \t]*+(?:focus[ \t]++)?+def[ \t]++(test(?:_|[A-Z0-9])[^\s(;=]*+)|""" +
                    """\bdefine_method[ \t(]++:?+["']?+(test_[^\s"'),]++)|""" +
                    """(?:^|[;{|])[ \t]*+(?:""" +
                    """(?:[xf]?+$RSPEC_TEST|test|should|its|it_behaves_like|it_should_behave_like|include_examples)""" +
                    """(?:[ \t]++|[ \t]*+\(\s*+)""" +
                    """(?:"($RUBY_DOUBLE)"|'($RUBY_SINGLE)'|(:\w++)|%[qQ]?+[(\[{]([^)\]}\n]*+)[)\]}])|""" +
                    // A name that is an expression, before the block.
                    """(?:[xf]?+$RSPEC_TEST|test)(?:[ \t]++|[ \t]*+\([ \t]*+)(?!(?:do|if|unless|and|or)\b)""" +
                    """([A-Za-z_@][\w.:@]*+(?:\([^()\n]*+\))?+)\)?+[ \t]*+(?:,[^\n]*)?(?:\bdo\b|\{)|""" +
                    // With a block it is a test, without one a statement that skips the test it is in.
                    """(?:pending|skip)[ \t(]++(?:"($RUBY_DOUBLE)"|'($RUBY_SINGLE)')\)?+[ \t]*+(?:,[^\n]*)?(?:\bdo\b|\{)|""" +
                    """[xf]?+($RSPEC_TEST)(?=[ \t]*+(?:\([^()"'\n]*+\)[ \t]*+)?+(?:\{|do\b)))""",
            skip =
                outside(RUBY_STRING, RUBY_COMMENT, RUBY_SKIP) + "|" +
                    """^(?:RSpec\.)?+[xf]?+(?:$RSPEC_CALL|test|its)\b(?![ \t]*+[=.])""" +
                    """(?:(?!$RSPEC_METADATA|$RUBY_COMMENT|\{|\bdo\b)(?:$RUBY_STRING|\\.|[^\n]))*+(?:$RSPEC_METADATA)""",
            assertion = outside(RUBY_STRING, RUBY_COMMENT, RUBY_ASSERTION),
            lineComments = listOf(LineComment("#")),
            blockComment = "=begin" to "=end",
            // RSpec reads `spec`, and Rake, Minitest and Rails read `test`. They find a file there by its name, so
            // `spec/support/calc.rb` runs only when a spec loads it. Rake takes `test*.rb` at the top of `test` only.
            collected = listOf("**/spec/**/*_spec.rb", "**/test/**/*_test.rb", "**/test/**/test_*.rb", "**/test/test*.rb"),
        )

    // dart

    private const val DART_SINGLE = """(?:\\.|\$\{[^{}\n]*+}|[^'\\\n])*+"""
    private const val DART_DOUBLE = """(?:\\.|\$\{[^{}\n]*+}|[^"\\\n])*+"""

    private const val DART_STRING =
        """(?:(?<!\w)r)?+(?:'''(?:(?!''').)*+'''|"{3}(?:(?!"{3}).)*+"{3})|""" +
            """(?<!\w)r(?:'[^'\n]*+'|"[^"\n]*+")|'$DART_SINGLE'|"$DART_DOUBLE""""

    /** A string, its text a group: the name of a test. Three quotes come first, or `r''` would read as an empty name. */
    private const val DART_NAME =
        """(?:r?+'''((?:(?!''')[\s\S])*+)'''|r?+"{3}((?:(?!"{3})[\s\S])*+)"{3}|r'([^'\n]*+)'|r"([^"\n]*+)"|""" +
            """'($DART_SINGLE)'|"($DART_DOUBLE)")"""

    /** The type parameters of a call, two levels nested. */
    private const val DART_TYPES = """(?:<(?:[^<>]|<(?:[^<>]|<[^<>]*+>)*+>)*+>\s*+)?+"""

    private const val DART_TEST =
        """(?:test(?:Widgets|Goldens|WithGame|WithFlameGame)?+|(?:bloc|golden|patrol|patrolWidget|widget)Test)"""

    private const val DART_SKIP =
        """(?<![\w.$])(?:skip|solo)\s*+:\s*+(?:true\b|!|r?+['"]|$|(?:[a-zA-Z]\w*+\.)*+k?+[iI]s[A-Z]|""" +
            """(?:(?!//)[^,;?'"\n])*+\?\s*+(?:['"]|true\b|false\b|null\b))|""" +
            // Any condition, once the option follows the body of a test. A number is the `skip` of bloc_test, or a page's.
            """^[})\]]++\s*+,(?:(?!\bskip\b|\bsolo\b|//)(?:$DART_STRING|\\.|[^\n]))*+(?:skip|solo)\s*+:\s*+(?!false\b|null\b|\d)\S|""" +
            """(?<![\w.$])Skip\s*+\(|(?<![\w.$])markTestSkipped\s*+\(|@(?:[sS]kipped|[sS]olo|[fF]ailing)Test\b"""

    private const val DART_ASSERTION =
        """(?<![\w.$])(?<!void )(?<!> )(?:expect(?!ed)\w*+|verify\w*+|check|fail|assert|screenMatchesGolden|multiScreenGolden)""" +
            """\s*+$DART_TYPES\(|(?<![\w.$])(?:expect|verify)\s*+:"""

    /** Dart with package:test, flutter_test, bloc_test, golden_toolkit, patrol and test_reflective_loader, mockito and mocktail. */
    val DART =
        TestLanguage(
            name = "dart",
            files =
                listOf(
                    "**/test/**/*_test.dart",
                    "**/integration_test/**/*_test.dart",
                    "test/**/*.dart",
                    "integration_test/**/*.dart",
                ),
            test =
                """(?<![\w.$])$DART_TEST\s*+$DART_TYPES\(\s*+(?:$DART_NAME|([\w.$]++(?:\([^()\n]*+\))?+)\s*+,\s*+\()|""" +
                    // A function of the project's own, such as `testResponsive('fits', (tester) {`.
                    """(?<![\w.$])test[A-Z]\w*+\s*+$DART_TYPES\(\s*+$DART_NAME\s*+,\s*+(?:\(|\w++\s*+:)|""" +
                    """^[ \t]*+(?:void|Future(?:Or)?+(?:<\w*+>)?+)[ \t]++(test_\w++)\s*+\(""",
            skip = outside(DART_STRING, "//", DART_SKIP),
            assertion = outside(DART_STRING, "//", DART_ASSERTION),
            lineComments = listOf(LineComment("//")),
            blockComment = "/*" to "*/",
            // `dart test` and `flutter test` run the files whose name ends with `_test.dart`.
            collected = listOf("**/test/**/*_test.dart", "**/integration_test/**/*_test.dart"),
        )

    // kotest

    private const val KOTLIN_TEXT = """(?:\\.|\$\{[^{}\n]*+}|[^"\\\n])*+"""
    private const val KOTLIN_STRING = """"{3}(?:(?!"{3}).)*+"{3}|"$KOTLIN_TEXT"|'(?:\\.|[^'\\\n])'"""

    /** The start of a Kotest name that turns the test off, or runs it alone. */
    private const val KOTEST_PREFIX = """(?:!|f:)"""

    /** What follows a name that is a test on its own line: its config or its body. */
    private const val KOTEST_BODY = """[ \t]*+(?:\.config\b|\{)"""

    /** `.config(...)` between the name of a test and its body, two levels of parentheses nested. */
    private const val KOTEST_CONFIG =
        """\s*+(?:\.config\s*+\((?:$KOTLIN_STRING|[^()"]|\((?:$KOTLIN_STRING|[^()"]|\((?:$KOTLIN_STRING|[^()"])*+\))*+\))*+\)\s*+)?+"""

    private const val KOTEST_TEST = """(?:[xf]?+(?:test|it|should|scenario)|x?+[tT]hen)"""
    private const val KOTEST_CALL =
        """(?:test|it|should|scenario|feature|describe|context|[gG]iven|[wW]hen|[tT]hen|[aA]nd)"""

    private const val KOTEST_DISABLED = """(?<![\w.])enabled(?:If|OrReasonIf)?+\s*+=(?!=)\s*+(?!true\b)"""

    private const val KOTEST_SKIP =
        """(?<![\w.])x(?:$KOTEST_CALL|expect)\s*+\(|(?<![\w.])f$KOTEST_CALL\s*+\(\s*+(?:"|$)|""" +
            """(?<![\w.])$KOTEST_CALL`?+\s*+\(\s*+"$KOTEST_PREFIX|""" +
            """(?<![\w.])expect\s*+\(\s*+"$KOTEST_PREFIX$KOTLIN_TEXT"\s*+\)\s*+(?:\.config\b|\{\s*+$)|""" +
            """^"$KOTEST_PREFIX$KOTLIN_TEXT"\s*+(?:\.config\b|(?:-\s*+|`?+(?:should|[wW]hen)`?+\s*+)?+\{)|""" +
            """\sx(?:should|[wW]hen)\s*+\{|""" +
            """(?:\.config|\b(?:Default)?+Test(?:Case)?+Config)\s*+\(""" +
            """(?:(?!$KOTEST_DISABLED|//)(?:$KOTLIN_STRING|\((?:$KOTLIN_STRING|[^()\n])*+\)|[^()\n]))*+$KOTEST_DISABLED|""" +
            """@(?:[\w.]++\.)?+Ignored\b|@EnabledIf\s*+\(\s*+\w++::class|\bthrow\s++TestAbortedException\b"""

    private const val KOTEST_ASSERTION =
        """\sshould\s++[a-z]|\b(?:checkAll|for(?:All|None|One|Some|Any|AtLeastOne|AtLeast|AtMostOne|AtMost|Exactly))\s*+[<({]"""

    /** Kotlin with the spec styles of Kotest, and all that the built in Kotlin reads, since one file has one reader. */
    val KOTEST =
        TestLanguage(
            name = "kotest",
            // Not every `*Spec.kt`: `FontSpec.kt` may be source.
            files = TestLanguage.KOTLIN.files + listOf("**/test/**/*Spec.kt", "**/tests/**/*Spec.kt"),
            test =
                TestLanguage.KOTLIN.test + "|" +
                    // The prefix is left out of the name only where the skip pattern, which reads one line, sees it.
                    """(?<![\w.])$KOTEST_TEST\s*+(?:\((?:[ \t]*+"$KOTEST_PREFIX|\s*+")($KOTLIN_TEXT)"(?:\s*+\+\s*+"$KOTLIN_TEXT")*+|""" +
                    """\(\s*+([\w.]++))\s*+(?:,\s*+)?+\)$KOTEST_CONFIG\{|""" +
                    // On one line it is the `expect` of kotlin.test, whose text is a value.
                    """(?<![\w.])x?+expect\s*+\((?:[ \t]*+"$KOTEST_PREFIX(?=$KOTLIN_TEXT"[ \t]*+\)$KOTEST_BODY)|\s*+")""" +
                    """($KOTLIN_TEXT)"\s*+(?:,\s*+)?+\)$KOTEST_CONFIG\{[ \t]*+$|""" +
                    """^[ \t]*+"(?:$KOTEST_PREFIX(?=$KOTLIN_TEXT"$KOTEST_BODY))?+($KOTLIN_TEXT)"$KOTEST_CONFIG\{|""" +
                    """(?<![\w.])(withData)\s*+[<({]""",
            skip = TestLanguage.KOTLIN.skip + "|" + outside(KOTLIN_STRING, "//", KOTEST_SKIP),
            assertion = TestLanguage.KOTLIN.assertion + "|" + outside(KOTLIN_STRING, "//", KOTEST_ASSERTION),
            lineComments = TestLanguage.KOTLIN.lineComments,
            blockComment = TestLanguage.KOTLIN.blockComment,
            replaces = TestLanguage.KOTLIN.name,
        )

    // quick

    /** What a string holds, an interpolation with one level of parentheses and its own quotes included. */
    private const val SWIFT_TEXT = """(?:\\\((?:[^()\n]|\([^()\n]*+\))*+\)|\\.|[^"\\\n])*+"""
    private const val SWIFT_STRING = """"$SWIFT_TEXT""""

    private const val QUICK_SKIP =
        """(?<![\w.])x(?:it|describe|context|itBehavesLike)\s*+(?:<[^<>\n]*+>\s*+)?+\(|(?<![\w.])pending\s*+\(\s*+(?:"|$)|""" +
            """(?<![\w.])f(?:it|describe|context|itBehavesLike)\s*+\(\s*+(?:"|\w++\.self\b|$)|""" +
            """\bFilter\.(?:focused|pending)\s*+:\s*+true\b"""

    private const val QUICK_ASSERTION =
        """(?<![\w.#])(?<!func )(?:expects?+|expecta|require|requires|requirea|unwrap\w*+|pollUnwrap\w*+|waitUntil|fail)\s*+[({]|""" +
            """^\.(?:to(?:Not|Eventually(?:Not)?+|Never|Always)?+|notTo)\s*+\("""

    /** Swift with Quick and Nimble, and all that the built in Swift reads, since one file has one reader. */
    val QUICK =
        TestLanguage(
            name = "quick",
            // Not every `*Spec.swift`: `FontSpec.swift` may be source.
            files = TestLanguage.SWIFT.files + listOf("**/*Specs/**/*Spec.swift", "**/*Test/**/*Spec.swift"),
            test =
                TestLanguage.SWIFT.test + "|" +
                    """(?<![\w.])(?:[xf]?+it|pending)\s*+\(\s*+(?:"($SWIFT_TEXT)"|([\w.]++)\s*+\)\s*+\{)|""" +
                    """(?<![\w.])[xf]?+itBehavesLike\s*+\(\s*+(?:"($SWIFT_TEXT)"|([\w.]++))""",
            skip = TestLanguage.SWIFT.skip + "|" + outside(SWIFT_STRING, "//", QUICK_SKIP),
            assertion = TestLanguage.SWIFT.assertion + "|" + outside(SWIFT_STRING, "//", QUICK_ASSERTION),
            lineComments = TestLanguage.SWIFT.lineComments,
            blockComment = TestLanguage.SWIFT.blockComment,
            replaces = TestLanguage.SWIFT.name,
        )

    val ALL: List<TestLanguage> = listOf(RUBY, DART, KOTEST, QUICK)
}
