package loop.core.verify

import loop.api.IsolatedGit
import loop.core.workflow.DenyGuard
import loop.core.workflow.LineComment
import loop.core.workflow.NamedTestLanguages
import loop.core.workflow.TestLanguage
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/** The tests the deny guards find in the files git tracks, for `loop doctor`, on real git repositories. */
class TestCountsTest {
    private val root: Path = createTempDirectory("loop-test-counts").toRealPath()
    private val env = IsolatedGit.env(home = IsolatedGit.emptyHome, extra = mapOf("PATH" to (System.getenv("PATH") ?: "/usr/bin:/bin")))
    private val git = WorkspaceGit(env)

    private val zig =
        TestLanguage(
            name = "zig",
            files = listOf("**/*.zig"),
            test = """^\s*test\s+"([^"]+)"""",
            lineComments = listOf(LineComment("//")),
        )

    private fun write(
        name: String,
        text: String,
    ) {
        root.resolve(name).also { it.parent.createDirectories() }.writeText(text)
    }

    private fun commitless(vararg add: String = arrayOf(".")) {
        for (args in listOf(listOf("init", "-q"), listOf("add", "--", *add))) {
            val outcome = git.run(root, *args.toTypedArray())
            assertEquals(0, outcome.code, outcome.stderr)
        }
    }

    private fun count(
        vararg languages: TestLanguage,
        total: Duration = TestCounts.TOTAL,
        perLanguage: Duration = TestCounts.PER_LANGUAGE,
    ): List<TestCount> = TestCounts.count(languages.toList(), TestCounts.tracked(root, git), total, perLanguage)

    @Test
    fun `the tests and the files of a language are counted, comments left out, each match once`() {
        write("src/math.zig", "test \"adds\" {}\n// test \"off\" {}\ntest \"divides\" {}\n")
        write("src/list.zig", "test \"adds\" {}\n")
        write("src/none.zig", "const x = 1;\n")
        write("README.md", "test \"no\" {}\n")
        commitless()

        val count = count(zig).single()

        assertEquals(3, count.tests)
        assertEquals(3, count.files)
        assertEquals(3, count.filesRead)
        assertNull(count.stoppedAfter)
        assertNull(count.failure)
    }

    @Test
    fun `only the files git tracks count, not an ignored or untracked one, nor one that is gone`() {
        write(".gitignore", "node_modules/\n")
        write("node_modules/a/b.zig", "test \"vendored\" {}\n")
        write("src/math.zig", "test \"adds\" {}\n")
        write("src/gone.zig", "test \"gone\" {}\n")
        commitless()
        write("src/new.zig", "test \"untracked\" {}\n")
        root.resolve("src/gone.zig").deleteExisting()

        val count = count(zig).single()

        assertEquals(1 to 1, count.tests to count.files)
    }

    @Test
    fun `from a folder of the repository the whole repository is read, the globs anchored at its top as in a check`() {
        write("src/math.zig", "test \"adds\" {}\n")
        write("app/WORKFLOW.md", "x\n")
        commitless()

        val tracked = TestCounts.tracked(root.resolve("app"), git)

        assertEquals(root, tracked.root)
        assertEquals(listOf("app/WORKFLOW.md", "src/math.zig"), tracked.paths.sorted())
    }

    @Test
    fun `a folder outside a git repository cannot be read, with git's own words`() {
        val error = assertFailsWith<IOException> { TestCounts.tracked(root, git) }

        assertContains(error.message.orEmpty(), "not a git repository")
    }

    @Test
    fun `a file is read by the first language that matches it, and the later one says who took it`() {
        write("lib/src/test/kotlin/CalcTest.kt", "@Test\nfun adds() {}\n")
        commitless()
        val spec = TestLanguage(name = "spec", files = listOf("**/*Test.kt"), test = "adds")

        val (kotlin, mine) = count(TestLanguage.KOTLIN, spec)

        assertEquals(1 to 1, kotlin.tests to kotlin.files)
        assertEquals(0 to 0, mine.tests to mine.files)
        assertEquals(1, mine.taken)
        assertEquals(listOf("kotlin"), mine.takenBy)
    }

    @Test
    fun `the count of a file is the tests the deleted_tests guard names when that file goes`() {
        val text = "it('adds', () => {})\n/*\nit('off', () => {})\n*/\nit.each([1, 2])('adds %i', () => {})\ndescribe('x', () => {})\n"
        write("src/math.test.js", text)
        commitless()
        val javascript = NamedTestLanguages.JAVASCRIPT

        val deleted =
            DenyGuards.find(
                listOf(DenyGuard.DELETED_TESTS),
                listOf(javascript),
                listOf(TestFile(oldPath = "src/math.test.js", oldText = text)),
            )

        assertContains(deleted.single().message, "(${count(javascript).single().tests} tests: ")
    }

    @Test
    fun `a language with no test pattern has its files and no test`() {
        write("src/math.zig", "test \"adds\" {}\n")
        commitless()

        val count = count(zig.copy(test = null, skip = "SkipZigTest")).single()

        assertEquals(0 to 1, count.tests to count.files)
    }

    @Test
    fun `a language with no test pattern leaves out a tracked file that is gone`() {
        write("src/math.zig", "test \"adds\" {}\n")
        write("src/gone.zig", "test \"gone\" {}\n")
        commitless()
        root.resolve("src/gone.zig").deleteExisting()

        assertEquals(1, count(zig.copy(test = null, skip = "SkipZigTest")).single().files)
    }

    @Test
    fun `a slow pattern stops at its own limit, names its file, and leaves the time of the other languages`() {
        write("a/slow.txt", "a".repeat(40) + "b\n")
        write("src/math.zig", "test \"adds\" {}\n")
        commitless()
        val slow = TestLanguage(name = "slow", files = listOf("**/*.txt"), test = """(.*a){20}$""")

        val (counts, took) = measureTimedValue { count(slow, zig, perLanguage = 200.milliseconds) }

        assertTrue(took < 5.seconds, "took $took")
        assertEquals(200.milliseconds, counts[0].stoppedAfter)
        assertEquals("a/slow.txt", counts[0].slowFile)
        assertEquals(1 to 0, counts[0].files to counts[0].filesRead)
        assertEquals(1, counts[1].tests)
        assertNull(counts[1].stoppedAfter)
    }

    @Test
    fun `past the total limit nothing more is read, and no file is blamed`() {
        write("src/math.zig", "test \"adds\" {}\n")
        commitless()

        val count = count(zig, total = Duration.ZERO).single()

        assertEquals(Duration.ZERO, count.stoppedAfter)
        assertEquals(0, count.filesRead)
        assertNull(count.slowFile)
    }

    @Test
    fun `a pattern that overflows the stack is a failure of its language, never an error`() {
        write("a/deep.txt", "ab".repeat(200_000).chunked(4000).joinToString("\n"))
        write("src/math.zig", "test \"adds\" {}\n")
        commitless()
        val deep = TestLanguage(name = "deep", files = listOf("**/*.txt"), test = "(?:a|b|\\n)*c")

        val counts = count(deep, zig)

        assertEquals("a/deep.txt", counts[0].failure?.path)
        assertContains(counts[0].failure?.reason.orEmpty(), "StackOverflowError")
        assertEquals(1, counts[1].tests)
    }

    @Test
    fun `a file over the size a check reads is not read, and is named`() {
        write("src/math.zig", "test \"adds\" {}\n")
        write("src/big.zig", "")
        Files.newByteChannel(root.resolve("src/big.zig"), StandardOpenOption.WRITE).use { channel ->
            channel.position(CoreChecks.FILE_MAX)
            channel.write(ByteBuffer.wrap(byteArrayOf('\n'.code.toByte())))
        }
        commitless()

        val count = count(zig).single()

        assertEquals(1, count.tests)
        assertEquals(2 to 1, count.files to count.filesRead)
        assertEquals(listOf("src/big.zig"), count.unread)
    }
}
