package loop.cli

import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.process.SecurityCommand
import loop.runner.process.SecurityOutcome
import java.nio.file.Path
import java.time.Instant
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
 * unlocks the agent keychain, reads the login item's modification date from its attributes once the login ends, and
 * fails unless the item was saved since the login started: missing, or only an older one, an earlier login or a planted
 * item.
 */
class SignInLoginCheckTest {
    private val root: Path = createTempDirectory("loop-sign-in-check").toRealPath()
    private val home = ClaudeAgentHome.of(root.resolve("loop-home"))
    private val calls = mutableListOf<List<String>>()

    /** The login's start, 16:30:00.400 UTC: the keychain's dates are to the second. */
    private val started = Instant.parse("2026-12-07T16:30:00.400Z")

    init {
        // A stand in keychain file: the lookup needs it there, and the fake security never opens it.
        home.keychains.createDirectories()
        home.keychain.writeText("stand in")
    }

    /** A `security` whose lookup exits [exitCode], an item last saved at [saved], a `YYYYMMDDhhmmss` date in UTC. */
    private fun security(
        exitCode: Int,
        saved: String = "20261207163000",
        unlock: Int = 0,
    ) = SecurityCommand { args ->
        calls.add(args)
        when {
            args.first() == "unlock-keychain" -> SecurityOutcome(unlock, if (unlock == 0) "" else "security: unlock failed")
            exitCode == 0 -> SecurityOutcome(0, attributes(saved))
            else -> SecurityOutcome(exitCode, "security: The specified item could not be found in the keychain.")
        }
    }

    private fun attributes(saved: String): String {
        val hex = (saved + "Z").toByteArray().joinToString("") { "%02X".format(it) } + "00"
        return """
            |keychain: "${home.keychain}"
            |version: 512
            |class: "genp"
            |attributes:
            |    "acct"<blob>="me"
            |    "mdat"<timedate>=0x$hex  "${saved}Z\000"
            |    "svce"<blob>="${home.service}"
            |
            """.trimMargin()
    }

    @Test
    fun `an item saved in the second the login started passes, the keychain unlocked first, its value never read`() {
        assertNull(signInLoginFailure(home, security(0, "20261207163000"), "claude auth login", started))

        assertEquals(
            listOf(
                listOf("unlock-keychain", "-p", "", home.keychain.toString()),
                listOf("find-generic-password", "-s", home.service, home.keychain.toString()),
            ),
            calls,
        )
        assertTrue(calls.none { "-w" in it || "-g" in it }, "a login value was read: $calls")
    }

    @Test
    fun `an older item fails, saying this sign in saved nothing`() {
        val failure = signInLoginFailure(home, security(0, "20261207162959"), "claude auth login", started).orEmpty()

        assertContains(failure, "holds only an older login item ${home.service}, saved at 2026-12-07T16:29:59Z")
        assertContains(failure, "before this sign in started at 2026-12-07T16:30:00Z, so this sign in saved nothing")
    }

    @Test
    fun `no login item fails, naming the login, the keychain, the item, the locks and the sign in command`() {
        home.storageLock.createDirectories()

        val failure = signInLoginFailure(home, security(44), "claude auth login", started).orEmpty()

        assertContains(failure, "claude auth login ended, but the agent keychain ${home.keychain} holds no login item ${home.service}")
        assertContains(failure, "Claude Code is not signed in")
        assertContains(failure, "run `loop sign-in claude-code` again")
        assertContains(failure, "A lock Claude Code could not take is another cause: ${home.storageLock} is there now")
        assertContains(failure, "${home.refreshLock} is not there now")
    }

    @Test
    fun `a keychain that cannot be unlocked or read fails, saying why`() {
        val locked = signInLoginFailure(home, security(0, unlock = 51), "claude auth login", started).orEmpty()
        val unread = signInLoginFailure(home, security(51), "claude auth login", started).orEmpty()

        assertContains(locked, "the agent keychain ${home.keychain} cannot be unlocked")
        assertContains(unread, "the agent keychain ${home.keychain} cannot be read")
        assertContains(unread, "exit 51")
    }
}
