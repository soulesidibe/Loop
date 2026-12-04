package loop.cli

import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Send back H2 of PR #230: `claude auth login` runs sandboxed with a temporary folder it writes, so a link it leaves there
 * must never make Loop, which removes the folder outside the sandbox, delete the link's target.
 */
@OptIn(ExperimentalPathApi::class)
class SignInTempTest {
    @Test
    fun `a link left in the sign in's temporary folder never makes Loop delete its target, and the folder goes`() {
        val root = createTempDirectory("sign-in-temp").toRealPath()
        val victim = root.resolve("home/Documents/victim").createDirectories()
        val file = victim.resolve("thesis.txt").also { it.writeText("keep me") }
        val temp = root.resolve("T/claude-sign-in-1").createDirectories()
        Files.createSymbolicLink(temp.resolve("l"), victim)
        temp.resolve("nested").createDirectories().also { Files.createSymbolicLink(it.resolve("l"), victim) }

        removeSignInTemp(temp)

        assertTrue(file.exists(), "Loop deleted the target of the link")
        assertEquals("keep me", file.readText())
        assertFalse(temp.exists(), "the temporary folder stayed")
        root.deleteRecursively()
    }
}
