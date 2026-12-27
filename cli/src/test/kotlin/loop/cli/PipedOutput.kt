package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.assertEquals

/**
 * Loop-645: whole outputs of a command in a pipe, captured on the code before it had a layout. A script can read these lines,
 * so they do not change. A test that fails leaves what it got under `build/piped-output`.
 */
internal object PipedOutput {
    private const val FOLDER = "piped-output"

    /** [result] is the output in the file [name], where `ROOT` stands for [root] and `LINK` for a page on this machine. */
    fun assertSame(
        name: String,
        result: CliktCommandTestResult,
        root: Path,
    ) {
        val text =
            listOf(root.toRealPath(), root)
                .fold("${result.stdout}--- stderr\n${result.stderr}") { text, folder -> text.replace(folder.toString(), "ROOT") }
                .replace(Regex("""http://127\.0\.0\.1:\d+[^\s"]*"""), "LINK")
                .replace(Regex("""ssh -L \d+:127\.0\.0\.1:\d+"""), "ssh -L PORT:127.0.0.1:PORT")
        val expected = javaClass.getResource("/$FOLDER/$name.txt")?.readText()
        if (text != expected) {
            Files.writeString(Path.of("build", FOLDER).createDirectories().resolve("$name.txt"), text)
        }
        assertEquals(expected, text)
    }
}
