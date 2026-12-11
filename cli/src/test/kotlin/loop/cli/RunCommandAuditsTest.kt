package loop.cli

import loop.core.audit.AttemptAudits
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** Loop-326: the audits `loop run` gives the orchestrator sit on the owner's home and Loop's keychain file. */
class RunCommandAuditsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `the audits of loop run sit on the host's home and Loop's keychain file`() {
        val home = root.resolve("home")
        val keychain = root.resolve("elsewhere/loop.keychain-db")
        val host = Host(env = mapOf("HOME" to home.toString(), "LOOP_KEYCHAIN" to keychain.toString()), null, "/unused")

        val audits = attemptAuditsOf(host)

        assertEquals(home, audits.home)
        assertEquals(keychain, audits.keychainFile)
        assertNotEquals(AttemptAudits.EMPTY_HOME, audits.home)
    }

    @Test
    fun `with no LOOP_KEYCHAIN the audits of loop run read the keychain file under the host's home`() {
        val home = root.resolve("home")
        val host = Host(env = mapOf("HOME" to home.toString()), null, "/unused")

        val audits = attemptAuditsOf(host)

        assertEquals(home, audits.home)
        assertEquals(home.resolve("Library/Keychains/loop.keychain-db"), audits.keychainFile)
    }
}
