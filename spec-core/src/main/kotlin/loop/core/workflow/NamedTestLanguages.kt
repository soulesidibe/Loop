package loop.core.workflow

/**
 * The test languages a workflow turns on by name in `guards.languages`, such as `languages: [java]`. They are not in
 * [TestLanguage.BUILT_IN]: a language read without being named would refute results that existing workflows accept.
 *
 * Every repeated group is possessive, as in the built in patterns, so no input can overflow the stack.
 */
object NamedTestLanguages {
    /** A double quoted string, which may span lines. A Java text block reads as an empty string, a string and another empty one. */
    private const val JAVA_STRING = """"(?:\\.|[^"\\])*+""""

    /** An annotation's arguments, one level of parentheses nested, the ones inside a string left out. */
    private const val JAVA_ARGS = """(?:\((?:$JAVA_STRING|[^()"]++|\((?:$JAVA_STRING|[^()"]++)*+\))*+\))?+"""

    /** The arguments of a TestNG `@Test` up to an `enabled = false` of its own, not one in a string or after its parentheses. */
    private const val JAVA_DISABLED =
        """\((?:(?!\benabled\b)(?:"(?:\\.|[^"\\\n])*+"|[^()"\n]|\([^()\n]*+\)))*+\benabled\s*+=\s*+false\b"""

    /** Java with JUnit 4, JUnit 5 and TestNG, and the assertions of AssertJ, Mockito and Spring. */
    val JAVA =
        TestLanguage(
            name = "java",
            files = listOf("**/src/test/**/*.java", "**/src/*Test/**/*.java", "**/*Test.java", "**/*Tests.java"),
            test =
                """@(?:[\w.]+\.)?(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b$JAVA_ARGS\s*+""" +
                    """(?:@[\w.]++$JAVA_ARGS\s*+|(?:public|protected|private|static|final|default|synchronized)\s++)*+""" +
                    // The type parameters, then the return type with its own.
                    """(?:<(?:[^<>]++|<[^<>]*+>)*+>\s*+)?+""" +
                    """[\w.$]++\s*+(?:<(?:[^<>]++|<(?:[^<>]++|<[^<>]*+>)*+>)*+>\s*+)?+(?:\[\s*+]\s*+)*+(\w++)\s*+\(""",
            skip =
                """@(?:[\w.]+\.)?(?:Disabled\w*|Ignore)\b|@(?:[\w.]+\.)?Test\s*+$JAVA_DISABLED|""" +
                    """\bnew\s++(?:[\w.]+\.)?SkipException\b""",
            assertion = """\bassert\b|\b(?:assert\w++|fail|verify\w*+|andExpect\w*+|expect[A-Z]\w*+|expect)\s*+\(""",
            lineComments = listOf(LineComment("//")),
            blockComment = "/*" to "*/",
        )

    private val JS_EXTENSIONS = listOf("js", "jsx", "mjs", "cjs", "ts", "tsx", "mts", "cts")

    /** The names that Jest, Vitest, `node --test`, Playwright, Cypress and Deno collect, and the folder of Jest and Deno. */
    private val JS_COLLECTED =
        listOf(
            "**/*.test",
            "**/*.spec",
            "**/*.cy",
            "**/*-test",
            "**/*_test",
            "**/test",
            "**/__tests__/**/*",
        )

    /** A file of these folders with another name is a test to Mocha or `node --test`, and a helper to the other runners. */
    private val JS_FILES = JS_COLLECTED + listOf("**/test/**/*", "**/tests/**/*")

    /** `test-*` of `node --test` and `spec` of Jest. The guards read a file with such a name only in the folders of [JS_FILES]. */
    private val JS_COLLECTED_IN_FOLDERS = listOf("**/test-*", "**/spec")

    /** What each kind of quotes holds, without them. */
    private const val JS_SINGLE = """(?:\\.|[^'\\\n])*+"""
    private const val JS_DOUBLE = """(?:\\.|[^"\\\n])*+"""
    private const val JS_TEMPLATE = """(?:\\[\s\S]|[^`\\])*+"""

    private const val JS_STRING = """'$JS_SINGLE'|"$JS_DOUBLE"|`$JS_TEMPLATE`"""

    /** The same, its text a group: the name of a test. */
    private const val JS_NAME = """'($JS_SINGLE)'|"($JS_DOUBLE)"|`($JS_TEMPLATE)`"""

    /** Parentheses and what they hold, [levels] more of them nested, the ones inside a string left out. */
    private fun jsParentheses(levels: Int): String {
        val nested = if (levels == 0) "" else "|" + jsParentheses(levels - 1)
        return """\((?:$JS_STRING|[^()'"`]++$nested)*+\)"""
    }

    /** What a test function takes before the call that names the test: `it.each([1, 2])('adds %i', ...)`. */
    private val JS_ARGS = """(?:${jsParentheses(3)}|`[^`]*+`)"""

    /** The type parameters of a TypeScript call, two levels nested, an arrow `=>` in them read as one. */
    private const val JS_TYPES =
        """(?:<(?:=>|[^<>]|<(?:=>|[^<>]|<(?:=>|[^<>])*+>)*+>)*+>\s*+)?+"""

    /** The words that turn a test off, or run it alone and so turn the others off, or expect it to fail. */
    private const val JS_SKIPS = "skip|only|todo|fixme|fail|fails|failing|ignore|skipIf|runIf|todoIf|if"

    /** An option object up to one that turns the test off, such as `{ skip: true` or `{ todo: 'later'`, on one line. */
    private const val JS_OPTION = """\b(?:skip|only|todo|ignore)\s*+:\s*+(?:true\b|['"`])"""
    private const val JS_SKIP_OPTION = """\{(?:(?!$JS_OPTION)(?:$JS_STRING|[^{}'"`\n]|\{[^{}\n]*+}))*+$JS_OPTION"""

    /** Deno's `{ name: 'adds', fn() {} }` up to the name. */
    private const val JS_OBJECT_TO_NAME = """\{(?:(?!\bname\b)(?:$JS_STRING|[^{}'"`]|\{[^{}]*+}))*+\bname\s*+:\s*+"""

    /**
     * JavaScript and TypeScript with Jest, Vitest, Mocha, `node:test`, Playwright, Cypress, Deno and QUnit. A test is
     * named by its text without the quotes, so a formatter that changes them removes no test, or by the expression given.
     */
    val JAVASCRIPT =
        TestLanguage(
            name = "javascript",
            files = JS_FILES.flatMap { file -> JS_EXTENSIONS.map { "$file.$it" } },
            test =
                """(?<![\w$.])(?:(?:s?+t|Deno|QUnit)\.test|QUnit(?=\.(?:skip|only|todo)\b)|[xf]?+(?:it|test|specify))""" +
                    """(?:\.(?:(?:each|for|skipIf|runIf|todoIf|if)\s*+$JS_TYPES$JS_ARGS|""" +
                    """(?:only|skip|todo|concurrent|sequential|fail|fails|failing|fixme|ignore)\b))*+\s*+$JS_TYPES\(\s*+""" +
                    // The name, Deno's object that holds it, a named function, or an expression. A string after an
                    // expression is the reason of a Playwright skip, `test.skip(isMac, 'later')`, which names no test.
                    """(?:$JS_OBJECT_TO_NAME)?+(?:$JS_NAME|(?:async\s++)?+function\s++(\w++)|([\w$.]++)\s*+,\s*+(?!['"`]))""",
            skip =
                """(?<![\w$.])(?:(?:s?+t|Deno)\.test|QUnit|it|test|describe|suite|context|specify)""" +
                    """(?:\.(?!(?:$JS_SKIPS)\b)\w++)*+\.(?:$JS_SKIPS)\b|""" +
                    """(?<![\w$.])x(?:it|test|describe|context|specify)\s*+[.(]|""" +
                    """(?<![\w$.])f(?:it|describe|context)(?:\s*+\(\s*+['"`]|\.each\b)|""" +
                    """(?<![\w$.])(?:this|s?+t|ctx)\.(?:skip|todo)\s*+\(|""" +
                    """(?<![\w$.])(?:(?:s?+t|Deno)\.test|it|test|describe|suite)\s*+\((?:$JS_STRING|[^'"`\n{=(])*+$JS_SKIP_OPTION""",
            assertion =
                """(?<![\w$])(?:expect(?!ed)\w*+(?:\.(?:soft|poll|element|assertions|hasAssertions|unreachable)\b)?+""" +
                    """\s*+$JS_TYPES|assert\w*+(?:\.\w++)*+\s*+$JS_TYPES|fail\s*+|""" +
                    """(?:strictEqual|notStrictEqual|deepEqual|notDeepEqual|deepStrictEqual|notDeepStrictEqual)\s*+|""" +
                    """s?+t\.(?:is|not|like|true|false|truthy|falsy|""" +
                    """throws\w*+|notThrows\w*+|snapshot|regex|equal\w*+|same|ok|notOk|match)""" +
                    """\s*+)\(|\.should\b""",
            lineComments = listOf(LineComment("//")),
            blockComment = "/*" to "*/",
            collected = (JS_COLLECTED + JS_COLLECTED_IN_FOLDERS).flatMap { file -> JS_EXTENSIONS.map { "$file.$it" } },
        )

    /** Python with pytest and unittest, Django's test files included. A docstring is code to it: `#` alone opens a comment. */
    val PYTHON =
        TestLanguage(
            name = "python",
            files = listOf("**/test_*.py", "**/*_test.py", "**/tests.py", "**/tests/**/*.py", "**/test/**/*.py"),
            test = """^[ \t]*+(?:async[ \t]++)?+def[ \t]++(test\w*+)""",
            skip =
                """@(?:\w++\.)*+(?:skip\w*+|xfail|expectedFailure)\b|""" +
                    """\bpytest\.(?:mark\.)?+(?:skip\w*+|xfail|importorskip)\b|""" +
                    """\bself\.skipTest\b|\braise\s++(?:\w++\.)*+SkipTest\b|\b__test__\s*+=\s*+False\b""",
            assertion =
                """\bassert\b|\bassert\w++\s*+\(|\bself\.fail\w*+\s*+\(|\bpytest\.(?:raises|warns|fail|deprecated_call)\s*+\(""",
            lineComments = listOf(LineComment("#")),
            // pytest takes `test_*.py` and `*_test.py`, unittest and Django `test*.py`. Another file is a helper to them.
            collected = listOf("**/test*.py", "**/*_test.py"),
        )

    /** What names a Go subtest or a Ginkgo spec: its text, or the expression given when a function follows it. */
    private const val GO_NAME = """(?:"((?:\\.|[^"\\\n])*+)"|`([^`]*+)`|([\w.]++)\s*+,\s*+func\b)"""

    private const val GINKGO = """(?:It|Specify|Describe\w*+|Context|When|Entry)"""

    /** A `Pending` or a `Focus` among a spec's arguments, not in a string or in a comment that ends the line. */
    private const val GINKGO_DECORATOR =
        """(?:(?!,\s*+(?:Pending|Focus)\b|//)(?:"(?:\\.|[^"\\\n])*+"|`[^`\n]*+`|[^"`\n]))*+,\s*+(?:Pending|Focus)\b"""

    /** Go with its testing package, testify, Gomega and Ginkgo. A subtest is a test of its own. */
    val GO =
        TestLanguage(
            name = "go",
            files = listOf("**/*_test.go"),
            test =
                """^func\s++(?:\([^()\n]*+\)\s*+)?+((?!TestMain\b)(?:Test|Benchmark|Fuzz|Example)(?![a-z])\w*+)\s*+\(|""" +
                    """(?<![\w.])(?:(?:t|b|tt|s|suite)\.Run|[FPX]?+(?:It|Specify))\s*+\(\s*+$GO_NAME""",
            skip =
                """(?:(?<![\w.])(?:t|b|f|tb|tt|c)|\.T\(\))\.Skip(?:f|Now)?+\s*+\(|(?<![\w.])Skip\s*+\(|""" +
                    """(?<![\w.])[FPX]$GINKGO\s*+\(|(?<![\w.])$GINKGO\s*+\($GINKGO_DECORATOR""",
            assertion =
                """(?:(?<![\w.])(?:t|b|f|tb|tt|c)|\.T\(\))\.(?:Error|Errorf|Fatal|Fatalf|Fail|FailNow)\s*+\(|""" +
                    """(?<![\w.])(?:assert|require)\.(?!New\b)\w++\s*+(?:\[[^\[\]\n]*+]\s*+)?+\(|""" +
                    """(?<![\w.])(?:s|suite)\.(?:Require|Assert|(?:Not|No)?+(?:Equal|Error|Nil|Zero|Empty|Contains|Panics)\w*+|""" +
                    """True|False|Len|ElementsMatch|JSONEq|Eventually)\s*+\(|""" +
                    """\.Assert\w*+\s*+\(|(?<![\w.])(?:Expect\w*+|Eventually|Consistently|Ω)\s*+\(|""" +
                    """(?<![\w.])(?<!func )(?:assert|require)\w++\s*+\(""",
            lineComments = listOf(LineComment("//")),
            blockComment = "/*" to "*/",
        )

    private const val RUST_STRING = """"(?:\\[\s\S]|[^"\\])*+""""

    /** What an attribute holds, two levels of brackets nested, the ones inside a string or a character left out. */
    private const val RUST_ATOM = """$RUST_STRING|'(?:\\.|[^'\\\n])'|[^\[\]"]"""
    private const val RUST_BODY = """(?:$RUST_ATOM|\[(?:$RUST_ATOM|\[(?:$RUST_ATOM)*+])*+])*+"""

    /** An attribute up to [end] on one line, not past its closing bracket and not inside a string. */
    private fun rustUpTo(end: String): String =
        """(?:(?!$end)(?:"(?:\\.|[^"\\\n])*+"|[^"\[\]\n]|\[(?:"(?:\\.|[^"\\\n])*+"|[^"\[\]\n])*+]))*+$end"""

    /** White space and comments that end a line. */
    private const val RUST_GAP = """(?:\s++|//[^\n]*+)*+"""

    /**
     * Rust with cargo test, tokio and the like, rstest, test_case, proptest and googletest. Unit tests live in the source
     * files, so the guards read every one of them, and only the files that hold nothing else are its [TestLanguage.testFiles].
     */
    val RUST =
        TestLanguage(
            name = "rust",
            files = listOf("**/*.rs"),
            test =
                """#\[\s*+(?:\w++\s*+::\s*+)*+(?:test|rstest|test_case|wasm_bindgen_test|quickcheck|proptest)\b$RUST_BODY]""" +
                    """$RUST_GAP(?:#\[$RUST_BODY]$RUST_GAP)*+""" +
                    """(?:pub\s*+(?:\([^()\n]*+\)\s*+)?+|(?:async|unsafe|const)\s++|extern\s++(?:"[^"\n]*+"\s*+)?+)*+""" +
                    """fn\s++((?:r#)?+\w++)""",
            skip =
                """#!?+\[\s*+ignore\b|""" +
                    """#!?+\[\s*+cfg_attr\s*+\(${rustUpTo("""\bignore\b""")}|""" +
                    """#\[\s*+test_case\s*+\(${rustUpTo("""=>\s*+ignore\b""")}|""" +
                    """#!?+\[\s*+cfg\s*+\(\s*+(?:any\s*+\(\s*+\)|false)\s*+\)""",
            assertion =
                """\b(?:prop_)?+assert\w*+!\s*+[(\[{]|\b(?:expect|verify)_\w++!\s*+[(\[{]|\.assert\w*+\s*+\(|""" +
                    """#\[\s*+should_panic\b""",
            lineComments = listOf(LineComment("//")),
            blockComment = "/*" to "*/",
            testFiles = listOf("**/tests/**/*.rs", "**/tests.rs", "**/*_test.rs", "**/*_tests.rs"),
        )

    private const val PHP_STRING = """"(?:\\[\s\S]|[^"\\])*+"|'(?:\\[\s\S]|[^'\\])*+'"""

    /** An attribute's arguments, one level of parentheses nested. */
    private const val PHP_ARGS = """(?:\((?:$PHP_STRING|[^()"']|\((?:$PHP_STRING|[^()"'])*+\))*+\)\s*+)?+"""

    /** What an attribute holds, one level of brackets nested. */
    private const val PHP_BODY = """(?:$PHP_STRING|[^\[\]"']|\[(?:$PHP_STRING|[^\[\]"'])*+])*+"""

    /** The attribute whose name matches [name], alone or after others in one `#[...]` list, with or without its namespace. */
    private fun phpAttribute(name: String): String {
        val named = """\\?+(?:\w++\\)*+$name"""
        return """(?:(?!$named)[\w\\]++\s*+$PHP_ARGS,\s*+)*+$named"""
    }

    private const val PHP_FUNCTION = """(?:(?:public|protected|private|static|final)\s++)*+function\s++&?+"""

    /** PHP with PHPUnit, Pest, Mockery, Codeception and Laravel's assertions. `@test` sits in a comment, so it is not read. */
    val PHP =
        TestLanguage(
            name = "php",
            files = listOf("**/*Test.php", "**/*Cest.php", "**/tests/**/*.php", "**/Tests/**/*.php"),
            test =
                """#\[\s*+${phpAttribute("""Test\b""")}$PHP_BODY]\s*+(?:#\[$PHP_BODY]\s*+)*+""" +
                    """$PHP_FUNCTION(\w++)|""" +
                    """^[ \t]*+$PHP_FUNCTION((?:test|it_)\w*+)\s*+\(|""" +
                    """^[ \t]*+(?:test|it)\s*+\(\s*+(?:'((?:\\[\s\S]|[^'\\])*+)'|"((?:\\[\s\S]|[^"\\])*+)")""",
            skip =
                """\bmarkTest(?:Skipped|Incomplete)\w*+\s*+\(|#\[\s*+${phpAttribute("Requires[A-Z]")}|""" +
                    // Collections and queries have a `skip` and an `only` too, which take a count or names.
                    """->\s*+(?:skip\s*+\(\s*+(?:\)|['"]|(?:true|fn|function|static)\b)|skip(?:On|Locally)\w*+\s*+\(|""" +
                    """todo\s*+\(|only\s*+\(\s*+\))""",
            assertion =
                """(?<!function )\bassert\w*+\s*+\(|\bexpect(?:s|Exception\w*+|Output\w*+|NotToPerformAssertions)?+\s*+\(|""" +
                    """\bshould(?:Not)?+(?:Have)?+Receive\w*+\s*+\(|(?:\${'$'}this\s*+->|\b(?:self|static)\s*+::)\s*+fail\s*+\(|""" +
                    """^->\s*+(?:not\s*+->\s*+)?+to(?!String\b|Array\b|Json\b)[A-Z]\w*+\s*+\(|""" +
                    """\${'$'}I\s*+->\s*+(?:see|dontSee)\w*+\s*+\(""",
            // `#[` starts an attribute.
            lineComments = listOf(LineComment("//"), LineComment("#", except = "#[")),
            blockComment = "/*" to "*/",
            // PHPUnit, Pest and Codeception find a file by the end of its name, in the folders that the project gives them.
            collected = listOf("**/*Test.php", "**/*Cest.php"),
        )

    /** The languages read only when a workflow names them. */
    val ALL: List<TestLanguage> =
        listOf(JAVA, JAVASCRIPT, PYTHON, GO, RUST, PHP) + RubyDartSpecTestLanguages.ALL + CFamilyTestLanguages.ALL
}
