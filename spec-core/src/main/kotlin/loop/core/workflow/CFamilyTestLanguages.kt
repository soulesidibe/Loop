package loop.core.workflow

/**
 * C#, C and C++ among the [NamedTestLanguages]. Their patterns step over strings, raw strings, characters and comments,
 * so a test, a skip or an assertion quoted in one is not read.
 *
 * Every repeated group is possessive, as in the other languages, so no input can overflow the stack. A raw string or a
 * comment that never closes runs to the end, so it is read once.
 */
object CFamilyTestLanguages {
    private const val COMMENT = """//[^\n]*+|/\*(?:(?!\*/)[\s\S])*+(?:\*/)?+"""
    private const val STRING = """"(?:\\(?:\r\n|[\s\S])|[^"\\\n])*+""""
    private const val CHARACTER = """'(?:\\.[^'\n]{0,9}+|[^'\\\n])'"""

    /**
     * [token] where it is code: from the end of the last match, over everything [skipped] and every word that does not
     * start one. A capturing group of [token] must not sit in a possessive one, which would keep it after a failed try.
     */
    private fun inCode(
        token: String,
        skipped: String,
    ): String = """\G(?:(?!$token)(?:$skipped|\\[\s\S]|\w++|[\s\S]))*+(?:$token)"""

    /** `#if 0`, or another condition [never] true, alone or before an `&&`. */
    private fun neverCompiled(never: String): String = """^[ \t]*+#\s*+(?:el)?+if\s++(?:$never|\(\s*+$never\s*+\))\s*+(?:$|//|/\*|&&)"""

    // csharp

    /** `@"C:\"`, where only a doubled quote does not close it. */
    private const val CS_VERBATIM = """[$]?+@[$]?+"(?:[^"]|"")*+"?+"""

    /** A raw string of three quotes, or of four and more, which may hold three. */
    private const val CS_RAW =
        """"{4}+(?:(?!"{4})[\s\S])*+"*+|"{3}+(?:(?!"{3})[\s\S])*+"*+"""

    private const val CS_QUOTED = """$CS_VERBATIM|$STRING|$CHARACTER"""
    private const val CS_SKIPPED = """$COMMENT|$CS_VERBATIM|$CS_RAW|$STRING|$CHARACTER"""

    /** The same for [TestLanguage.stringsAndComments], a raw string closed by as many quotes as open it. */
    private const val CS_WHOLE =
        """$COMMENT|$CS_VERBATIM|("{3,}+)((?:(?!\1)[\s\S])*+)"*+|$STRING|$CHARACTER"""

    /** Type arguments, two levels nested. */
    private const val CS_TYPES = """(?:<(?:[^<>;{}]++|<(?:[^<>;{}]++|<[^<>;{}]*+>)*+>)*+>\s*+)?+"""

    /** What parentheses hold, two levels more of them nested. */
    private const val CS_ARG =
        """(?:$CS_QUOTED|[^()"']|\((?:$CS_QUOTED|[^()"']|\((?:$CS_QUOTED|[^()"'])*+\))*+\))"""
    private const val CS_ARGS = """(?:\($CS_ARG*+\)\s*+)?+"""

    private const val CS_NAMESPACE = """(?:\w++\s*+(?:::|\.)\s*+)*+"""

    /** One attribute of a list, and the start of a list with its target, such as `[method: `. */
    private const val CS_ATTRIBUTE = """$CS_NAMESPACE\w++\s*+$CS_TYPES$CS_ARGS"""
    private const val CS_LIST = """\[\s*+(?:\w++\s*+:(?!:)\s*+)?+"""

    /** Any attribute list, two levels of brackets nested. */
    private const val CS_ANY_LIST =
        """\[(?:$CS_QUOTED|[^\[\]"']|\[(?:$CS_QUOTED|[^\[\]"']|\[(?:$CS_QUOTED|[^\[\]"'])*+])*+])*+]"""

    /** A name that ends with one of [ends], such as `SkippableFact`. */
    private fun csEndsWith(ends: String): String = """(?:(?!(?:$ends)(?:Attribute)?+\b)\w)*+(?:$ends)"""

    private val CS_TEST_ATTRIBUTE =
        """$CS_NAMESPACE(?:${csEndsWith("Fact|Theory|TestMethod")}|Test|TestCase|TestCaseSource|UnityTest)(?:Attribute)?+\b"""

    /** White space, comments and preprocessor lines between attributes. */
    private const val CS_GAP =
        """(?:\s++|//[^\n]*+|/\*(?:(?!\*/)[\s\S])*+\*/|#(?:if|elif|else|endif|pragma|region|endregion|nullable)\b[^\n]*+)*+"""

    private const val CS_MODIFIERS =
        """(?:(?:public|private|protected|internal|static|async|virtual|override|sealed|abstract|new|unsafe|partial)\s++)*+"""
    private const val CS_TYPE =
        """(?:\((?:[^()]|\([^()]*+\))*+\)|[\w.:]++\s*+$CS_TYPES)\s*+\??+\s*+(?:\[[\s,]*+]\s*+)*+"""

    private val CS_TEST =
        """$CS_LIST(?:(?!$CS_TEST_ATTRIBUTE)$CS_ATTRIBUTE,\s*+)*+$CS_TEST_ATTRIBUTE\s*+$CS_TYPES$CS_ARGS""" +
            """(?:,\s*+$CS_ATTRIBUTE)*+,?+\s*+]$CS_GAP(?:$CS_ANY_LIST$CS_GAP)*+""" +
            """$CS_MODIFIERS$CS_TYPE(\w++)\s*+$CS_TYPES\("""

    /** The attributes that turn a test off, or run it only when asked for or on some systems. */
    private const val CS_OFF =
        """$CS_NAMESPACE(?:(?:Ignore|Explicit|OSCondition|CICondition)(?:Attribute)?+\s*+[(,\]]|""" +
            """(?:Skip|Platform)(?:Attribute)?+\s*+\()"""

    /** The same as a named argument, and the attributes of a test or of its rows that take it. */
    private const val CS_OFF_ARG =
        """\b(?:(?:Skip|Ignore|IgnoreReason|IgnoreMessage)\s*+=(?![=>]|\s*+null\b)|Explicit\s*+=\s*+true\b)"""
    private val CS_TAKES_OFF_ARG =
        """(?:${csEndsWith("Fact|Theory|Data")}|Test|TestCase|TestCaseSource|TestFixture|TestFixtureSource|DataRow)(?:Attribute)?+"""

    private val CS_SKIP =
        listOf(
            """(?<!\w)Assert\s*+\.\s*+(?:Ignore|Inconclusive|Skip\w*+)\s*+\(""",
            """(?<![\w.])Skip\s*+\.\s*+(?:If|IfNot|Test|When|Unless)\s*+\(""",
            """(?<!\w)new\s++$CS_NAMESPACE(?:Skip|SkipTest|Ignore|Inconclusive|AssertInconclusive)Exception\b""",
            // Not an index, `rows[Ignore]`.
            """(?<![\w)])$CS_LIST(?:(?!$CS_OFF)$CS_ATTRIBUTE,\s*+)*+$CS_OFF""",
            """(?<=[\[,.:]\s{0,8})$CS_TAKES_OFF_ARG\s*+$CS_TYPES\((?:(?!$CS_OFF_ARG)$CS_ARG)*+$CS_OFF_ARG""",
            // An attribute list that goes on from the line above.
            """^(?:Skip|Ignore|IgnoreReason|IgnoreMessage)\s*+=\s*+[$@]*+"""",
            """^(?:Ignore|Explicit|Skip)(?:Attribute)?+\s*+$CS_ARGS]""",
            """(?<!\w)TestCaseData\s*+$CS_TYPES$CS_ARGS(?:\.\s*+(?!(?:Ignore|Explicit)\b)\w++\s*+$CS_TYPES$CS_ARGS)*+""" +
                """\.\s*+(?:Ignore|Explicit)\s*+\(""",
            neverCompiled("false"),
        ).joinToString("|")

    private val CS_ASSERTION =
        listOf(
            """(?<!\w)(?:(?!Assert\b)\w)*+Assert\s*+\.\s*+""" +
                """(?!(?:Ignore|Inconclusive|Skip\w*+|Pass|Warn|Multiple\w*+|EnterMultipleScope)\b)\w++\s*+$CS_TYPES\(""",
            """\.\s*+Should(?![a-z])\w*+\s*+$CS_TYPES\(""",
            """(?<![\w.])Should\s*+\.\s*+\w++\s*+$CS_TYPES\(""",
            """(?<!\w)(?<!void )(?<!Task )Verify(?![a-z])\w*+\s*+$CS_TYPES\(""",
            """\.\s*+(?:(?:Received|DidNotReceive)(?:WithAnyArgs)?+|Must(?:Not)?+HaveHappened\w*+)\s*+\(""",
            """(?<![\w.])Received\s*+\.\s*+InOrder\s*+\(""",
            """(?<![\w.])Expect\s*+\(""",
            """(?<=[\[,]\s{0,8})ExpectedException\w*+\s*+\(""",
            """(?<=[(,]\s{0,8})ExpectedResult\s*+=(?!=)""",
        ).joinToString("|")

    /** C# with xUnit, NUnit, MSTest and TUnit, and the assertions of FluentAssertions, Shouldly, Moq, NSubstitute and FakeItEasy. */
    val CSHARP =
        TestLanguage(
            name = "csharp",
            files =
                listOf(
                    "**/*Test.cs",
                    "**/*Tests.cs",
                    "**/*Tests/**/*.cs",
                    "**/*.Test/**/*.cs",
                    "**/tests/**/*.cs",
                    "**/test/**/*.cs",
                ),
            test = inCode(CS_TEST, CS_SKIPPED),
            skip = inCode(CS_SKIP, CS_SKIPPED),
            assertion = inCode(CS_ASSERTION, CS_SKIPPED),
            lineComments = listOf(LineComment("//")),
            blockComment = "/*" to "*/",
            stringsAndComments = CS_WHOLE,
        )

    // c and cpp

    /** `R"(...)"` and `R"name(...)name"`, the second closed by any name: [CPP_WHOLE] leaves no other quote in one. */
    private const val CPP_RAW_NAME = """[^()\\\s"]{1,16}+"""
    private const val CPP_RAW_START = """(?:u8|[uUL])?+R""""
    private const val CPP_RAW =
        """$CPP_RAW_START\((?:(?!\)")[\s\S])*+(?:\)")?+|$CPP_RAW_START$CPP_RAW_NAME\((?:(?!\)$CPP_RAW_NAME")[\s\S])*+(?:\)$CPP_RAW_NAME")?+"""

    private const val CPP_SKIPPED = """$COMMENT|$CPP_RAW|$STRING|$CHARACTER"""

    /**
     * The same for [TestLanguage.stringsAndComments], a raw string closed by its own name. That takes a capturing group,
     * so the pattern of the tests, whose first group is a name, cannot do it.
     */
    private const val CPP_WHOLE =
        """$COMMENT|(?<!\w)$CPP_RAW_START([^()\\\s"]{0,16}+)\(((?:(?!\)\1")[\s\S])*+)(?:\)\1")?+|$STRING|$CHARACTER"""

    /** The text that names a test, as a group. */
    private const val CPP_TEXT =
        """(?:"((?:\\[\s\S]|[^"\\\n])++)"|$CPP_RAW_START\(((?:(?!\)")[\s\S])++)\)"|""" +
            """$CPP_RAW_START$CPP_RAW_NAME\(((?:(?!\)$CPP_RAW_NAME")[\s\S])++)\)$CPP_RAW_NAME")"""

    /** The macros of Catch2 and doctest that take the text of a test, up to it, the fixture of some of them before it. */
    private const val CPP_TEXT_CASE =
        """(?:(?:CATCH|DOCTEST|TEMPLATE|PRODUCT|LIST|METHOD_AS)_)*+(?:TEST_CASE|SCENARIO)(?:_\w++)?+\s*+\(\s*+""" +
            """(?:(?:[\w:]++\s*+(?:<[^<>;]*+>\s*+)?+|\([^()]*+\)\s*+),\s*+)?+"""

    /** The macros of GoogleTest and of Unity's fixtures up to the arguments. */
    private const val CPP_NAMED_CASE = """(?:GTEST_|TYPED_|IGNORE_)?+TEST(?:_F|_P)?+\s*+\(\s*+"""

    private val CPP_TEST =
        listOf(
            // A test that GoogleTest does not run keeps its name, so the prefix is a skip and not another test.
            """^[ \t]*+$CPP_NAMED_CASE(?:[\w:]++\s*+,\s*+)?+(?:DISABLED_|MAYBE_)?+(\w++)\s*+\)(?!\s*+;)""",
            """^[ \t]*+$CPP_TEXT_CASE$CPP_TEXT""",
            """^[ \t]*+(?:CATCH_|DOCTEST_)?+(TEST_CASE)\s*+\(\s*+\)""",
            """(?<!\w)(?:CATCH_|DOCTEST_)?+(?:(?:DYNAMIC_)?+SECTION|SUBCASE|(?:AND_)?+(?:GIVEN|WHEN|THEN))\s*+\(\s*+$CPP_TEXT""",
            """^[ \t]*+BOOST_(?:(?:AUTO|FIXTURE|DATA)_TEST_CASE(?:_TEMPLATE)?+\s*+\(|DATA_TEST_CASE_F\s*+\(\s*+[\w:]++\s*+,)\s*+(\w++)""",
            // Criterion. A body follows, unlike after a call of a function with the same name.
            """^[ \t]*+Test\s*+\(\s*+\w++\s*+,\s*+(\w++)\s*+(?:,(?:[^()]|\([^()]*+\))*+)?+\)\s*+\{""",
            """^[ \t]*+(?:ParameterizedTest\s*+\([^,()]++|Theory\s*+\(\s*+\([^()]*+\)\s*+),\s*+\w++\s*+,\s*+(\w++)""",
            // A function named as a test, at the start of a line, except CMocka's, which its table names.
            """^(?:static\s++)?+(?:inline\s++)?+(?:void|int|bool|_Bool)\s++((?:test|spec|should)(?![a-z])\w*+)\s*+""" +
                """\((?:(?!\*\s*+\*)[^()])*+\)\s*+\{""",
            // The line that makes a runner run a test. Without it the test only compiles.
            """(?<!\w)(?<!#define )(?:cmocka_unit_test\w*+|RUN_TEST|BOOST_(?:PARAM_)?+TEST_CASE|""" +
                """CPPUNIT_TEST(?:_EXCEPTION|_FAIL|_PARAMETERIZED)?+)\s*+\(\s*+&?+\s*+(\w++)""",
            """(?<!\w)(?<!#define )(?:RUN_TEST_CASE\s*+\(\s*+\w++\s*+|""" +
                """tcase_add_(?:loop_)?+(?:exit_)?+test(?:_raise_signal)?+\s*+\([^,()]++),\s*+(\w++)""",
        ).joinToString("|")

    /** The tags of Catch2 that hide a test, or that let it fail. */
    private const val CPP_HIDDEN = """\[(?:\.|!mayfail]|!shouldfail]|!?+hide])"""

    private val CPP_SKIP =
        listOf(
            """(?<!\w)(?<!#define )(?:GTEST_SKIP\w*+|TEST_IGNORE(?:_MESSAGE)?+|IGNORE_TEST|(?:CATCH_)?+SKIP|cr_skip\w*+|""" +
                """cmocka_set_(?:skip|test)_filter)\s*+\(""",
            """(?<![\w.>:])(?<!void )skip\s*+\(\s*+\)\s*+;""",
            """(?<!\w)$CPP_NAMED_CASE(?:(?!DISABLED_)[\w:]++\s*+,\s*+)?+DISABLED_""",
            """(?<!\w)INSTANTIATE_(?:TYPED_)?+TEST_(?:SUITE|CASE)_P\s*+\(\s*+DISABLED_""",
            """(?<!\w)(?:class|struct|using)\s++DISABLED_\w""",
            """^#\s*+define\s++\w++\s++DISABLED_\w""",
            """^DISABLED_\w++\s*+\)\s*+(?:\{|$)""",
            """(?<!\w)$CPP_TEXT_CASE(?:(?:$CPP_RAW|$STRING)\s*+)++,\s*+"(?:(?!$CPP_HIDDEN)[^"\\\n])*+$CPP_HIDDEN""",
            """^"(?:\s*+(?!$CPP_HIDDEN)\[[^\[\]"\n]*+])*+\s*+$CPP_HIDDEN[^"\n]*+"\s*+[,)]""",
            // The decorators of doctest and Boost.Test, not a product.
            """(?:^|(?<=[,)"]\s{0,8}))\*\s*+(?:\w++\s*+::\s*+)*+(?:disabled\s*+\(|enable_if\s*+<\s*+false\b|""" +
                """expected_failures\s*+\(|(?:skip|may_fail|should_fail)\s*+\((?!\s*+false\b))""",
            """(?:^|(?<=[,(]\s{0,8}))\.disabled\s*+=\s*+(?:true|1)\b""",
            neverCompiled("(?:0|false)"),
        ).joinToString("|")

    /** The last words of an assertion macro or function and its parenthesis: `CHECK_EQUAL(` of `BOOST_CHECK_EQUAL(`. */
    private const val CPP_ASSERTS =
        """(?:(?:assert|ASSERT)(?![a-z])\w*+|EXPECT(?![A-Z])\w*+|(?:CHECK|REQUIRE)(?![A-Z]|_NOFAIL)\w*+|""" +
            """FAIL(?:_CHECK|_MESSAGE)?+|ADD_FAILURE(?:_AT)?+)\s*+\("""

    private val CPP_ASSERTION =
        listOf(
            """(?<!\w)(?<!#define )(?<!void )(?=\w++\s*+\()_*+(?:(?!$CPP_ASSERTS)[A-Za-z0-9]++_++)*+$CPP_ASSERTS""",
            """(?<!\w)BOOST_(?:ERROR|TEST(?:_(?:EQ|NE|LT|LE|GT|GE|NOT|ALL_\w++|CSTR_\w++|THROWS|NO_THROW|TRAIT_\w++))?+)\s*+\(""",
            """(?<![\w.>])(?<!void )(?:(?:cr_)?+expect(?:_\w++)?+|check_expected\w*+|ck_abort\w*+)\s*+\(""",
            """(?<![\w.>:])(?<!void )fail(?:_msg|_unless|_if)?+\s*+\(""",
        ).joinToString("|")

    /** The files of [extensions] that hold nothing but tests, by their folder or by the end of their name. */
    private fun testFiles(extensions: List<String>): List<String> =
        listOf(
            "**/*_test",
            "**/*_tests",
            "**/*_unittest",
            "**/*-test",
            "**/*.test",
            "**/*Test",
            "**/*Tests",
            "**/test",
            "**/tests",
            "**/test/**/*",
            "**/tests/**/*",
            "**/Tests/**/*",
            "**/unittest/**/*",
            "**/unittests/**/*",
            "**/unit_tests/**/*",
        ).flatMap { file -> extensions.map { "$file.$it" } }

    /**
     * C and C++ read each other's frameworks, so the guards read both as one language. `test_mode.c`
     * can be a source file, so the guards read `test_*` but only the other files are the [TestLanguage.testFiles].
     */
    private fun language(
        name: String,
        extensions: List<String>,
    ) = TestLanguage(
        name = name,
        files = testFiles(extensions) + extensions.map { "**/test_*.$it" },
        test = inCode(CPP_TEST, CPP_SKIPPED),
        skip = inCode(CPP_SKIP, CPP_SKIPPED),
        assertion = inCode(CPP_ASSERTION, CPP_SKIPPED),
        lineComments = listOf(LineComment("//")),
        blockComment = "/*" to "*/",
        testFiles = testFiles(extensions),
        stringsAndComments = CPP_WHOLE,
    )

    /** C with Unity, CMocka, Check and Criterion, and with a plain `assert` in functions named as tests. */
    val C = language("c", listOf("c", "h"))

    /** C++ with GoogleTest, Catch2, doctest, Boost.Test and CppUnit. */
    val CPP = language("cpp", listOf("cc", "cpp", "cxx", "h", "hh", "hpp", "hxx"))

    val ALL: List<TestLanguage> = listOf(CSHARP, C, CPP)
}
