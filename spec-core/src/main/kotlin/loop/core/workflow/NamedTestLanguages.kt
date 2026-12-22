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
            lineComment = "//",
            blockComment = "/*" to "*/",
        )

    private val JS_EXTENSIONS = listOf("js", "jsx", "mjs", "cjs", "ts", "tsx", "mts", "cts")

    private val JS_FILES =
        listOf(
            "**/*.test",
            "**/*.spec",
            "**/*.cy",
            "**/*-test",
            "**/*_test",
            "**/test",
            "**/__tests__/**/*",
            "**/test/**/*",
            "**/tests/**/*",
        )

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
            lineComment = "//",
            blockComment = "/*" to "*/",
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
            lineComment = "#",
        )

    /** The languages read only when a workflow names them. */
    val ALL: List<TestLanguage> = listOf(JAVA, JAVASCRIPT, PYTHON)
}
