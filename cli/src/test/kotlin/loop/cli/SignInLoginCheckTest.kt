package loop.cli

import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.process.AgentHome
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
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Loop-300: Claude Code 2.1.330 says "Login successful" and exits 0 when the save of its login fails, so the sign in
 * unlocks the agent keychain, reads the login item's modification date from its attributes once the login ends, and
 * fails unless the item was saved since the login started: missing, or only an older one, an earlier login or a planted
 * item, or one dated later than now. A runtime that may keep a login that still works, as `agy` may, passes with the
 * item found before the login, unchanged, and the sign in says so.
 */
class SignInLoginCheckTest {
    private val root: Path = createTempDirectory("loop-sign-in-check").toRealPath()
    private val home = ClaudeAgentHome.of(root.resolve("loop-home"))
    private val calls = mutableListOf<List<String>>()

    /** The login's start, 16:30:00.400 UTC: the keychain's dates are to the second. */
    private val started = Instant.parse("2026-12-07T16:30:00.400Z")

    /** Now, half a minute after the login started. */
    private val clock = { started.plusSeconds(30) }

    /** The same agent home for a runtime that may end its login well without saving one that still works, as `agy` may. */
    private val keeping: AgentHome =
        object : AgentHome by home {
            override val loginMayBeKept: Boolean = true
        }

    private fun check(
        security: SecurityCommand,
        before: Instant? = null,
        of: AgentHome = home,
    ): SignInLogin = checkSignInLogin(of, security, "claude auth login", started, before, clock)

    private fun failure(
        security: SecurityCommand,
        before: Instant? = null,
        of: AgentHome = home,
    ): String = assertIs<SignInLogin.Failed>(check(security, before, of)).message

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
        assertEquals(SignInLogin.Saved, check(security(0, "20261207163000")))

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
        // Claude Code saves its login at every sign in, so the item found before the login, unchanged, is no login of it.
        val failure = failure(security(0, "20261207162959"), before = Instant.parse("2026-12-07T16:29:59Z"))

        assertContains(failure, "holds only an older login item ${home.service}, saved at 2026-12-07T16:29:59Z")
        assertContains(failure, "before this sign in started at 2026-12-07T16:30:00Z, so this sign in saved nothing")
    }

    @Test
    fun `no login item fails, naming the login, the keychain, the item, the locks and the sign in command`() {
        home.storageLock.createDirectories()

        val failure = failure(security(44))

        assertContains(failure, "claude auth login ended, but the agent keychain ${home.keychain} holds no login item ${home.service}")
        assertContains(failure, "Claude Code is not signed in")
        assertContains(failure, "run `loop sign-in claude-code` again")
        assertContains(failure, "A lock Claude Code could not take is another cause: ${home.storageLock} is there now")
        assertContains(failure, "${home.refreshLock} is not there now")
    }

    @Test
    fun `a keychain that cannot be unlocked or read fails, saying why`() {
        val locked = failure(security(0, unlock = 51))
        val unread = failure(security(51))

        assertContains(locked, "the agent keychain ${home.keychain} cannot be unlocked")
        assertContains(unread, "the agent keychain ${home.keychain} cannot be read")
        assertContains(unread, "exit 51")
    }

    @Test
    fun `an item dated later than now fails, since no save gives that date, one within the clock's jitter passes`() {
        // Now is 16:30:30.400: two seconds ahead passes, three does not.
        assertEquals(SignInLogin.Saved, check(security(0, "20261207163032")))

        val failure = failure(security(0, "20261207163034"))

        assertContains(failure, "holds a login item ${home.service} dated 2026-12-07T16:30:34Z, later than now")
        assertContains(failure, "delete that item from ${home.keychain} and run `loop sign-in claude-code` again")
    }

    @Test
    fun `a runtime that may keep its login passes with the item found before the login, unchanged, and says so`() {
        val before = Instant.parse("2026-12-07T16:29:59Z")

        val kept = assertIs<SignInLogin.Kept>(check(security(0, "20261207162959"), before, keeping))

        assertContains(kept.note, "claude auth login saved no login item")
        assertContains(kept.note, "the item ${home.service} saved at 2026-12-07T16:29:59Z, before this sign in, is kept as the login")
        assertContains(kept.note, "Loop cannot tell it from an item an agent put there")
        // A save of this sign in is still a save.
        assertEquals(SignInLogin.Saved, check(security(0, "20261207163001"), before, keeping))
    }

    @Test
    fun `a runtime that may keep its login still fails on an older item that is not the one found before the login`() {
        // None before the login, and one that changed during it to a date before it: neither is the login it kept.
        val none = failure(security(0, "20261207162959"), before = null, of = keeping)
        val changed = failure(security(0, "20261207162959"), before = Instant.parse("2026-12-07T16:00:00Z"), of = keeping)

        listOf(none, changed).forEach { assertContains(it, "holds only an older login item ${home.service}") }
        assertContains(failure(security(44), before = null, of = keeping), "holds no login item")
    }
}
