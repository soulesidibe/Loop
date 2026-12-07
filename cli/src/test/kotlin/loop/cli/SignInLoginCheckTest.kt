package loop.cli

import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.process.SecurityCommand
import loop.runner.process.SecurityOutcome
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Loop-300: Claude Code 2.1.330 says "Login successful" and exits 0 when the save of its login fails, so the sign in
 * looks the login item up by its attributes once the login ends, as the start refusal does, and fails when it is missing.
 */
class SignInLoginCheckTest {
    private val root: Path = createTempDirectory("loop-sign-in-check").toRealPath()
    private val home = ClaudeAgentHome.of(root.resolve("loop-home"))
    private val calls = mutableListOf<List<String>>()

    init {
        // A stand in keychain file: the lookup needs it there, and the fake security never opens it.
        home.keychains.createDirectories()
        home.keychain.writeText("stand in")
    }

    private fun security(exitCode: Int) =
        SecurityCommand { args ->
            calls.add(args)
            SecurityOutcome(exitCode, if (exitCode == 0) "" else "security: The specified item could not be found in the keychain.")
        }

    @Test
    fun `a login item there passes, looked up by its service in the agent keychain, its value never read`() {
        assertNull(signInLoginFailure(home, security(0), "claude auth login"))

        assertEquals(listOf(listOf("find-generic-password", "-s", home.service, home.keychain.toString())), calls)
        assertTrue(calls.none { "-w" in it || "-g" in it }, "a login value was read: $calls")
    }

    @Test
    fun `no login item fails, naming the login, the keychain, the item and the sign in command`() {
        val failure = signInLoginFailure(home, security(44), "claude auth login").orEmpty()

        assertContains(failure, "claude auth login ended, but the agent keychain ${home.keychain} holds no login item ${home.service}")
        assertContains(failure, "Claude Code is not signed in")
        assertContains(failure, "run `loop sign-in claude-code` again")
    }

    @Test
    fun `a keychain that cannot be read fails, saying why`() {
        val failure = signInLoginFailure(home, security(51), "claude auth login").orEmpty()

        assertContains(failure, "the agent keychain ${home.keychain} cannot be read")
        assertContains(failure, "exit 51")
    }
}
