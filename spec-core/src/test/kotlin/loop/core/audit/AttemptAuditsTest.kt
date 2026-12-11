package loop.core.audit

import loop.core.sandbox.DenyList
import loop.core.sandbox.Profiles
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Review round 2 of #277: what the audit of an attempt says of its network once a merge risk reviewer ran in its
 * workspace with open outbound, outside the attempt's proxy. Loop-324: the audits tests give the orchestrator sit on an
 * empty home, never the owner's.
 */
class AttemptAuditsTest {
    /** Loop-326: JUnit deletes it after each test. */
    @TempDir
    lateinit var loopHome: Path

    @Test
    fun `an audited network is incomplete once a reviewer ran open in the workspace, and nothing else changes`() {
        assertEquals(NetworkAudit.INCOMPLETE, AttemptAudits.networkOf(NetworkAudit.AUDITED, reviewedOpen = true))
        assertEquals(NetworkAudit.AUDITED, AttemptAudits.networkOf(NetworkAudit.AUDITED, reviewedOpen = false))
        assertEquals(NetworkAudit.INCOMPLETE, AttemptAudits.networkOf(NetworkAudit.INCOMPLETE, reviewedOpen = true))
        assertEquals(NetworkAudit.NOT_AUDITED, AttemptAudits.networkOf(NetworkAudit.NOT_AUDITED, reviewedOpen = true))
    }

    @Test
    fun `the orchestrator's default audits resolve no secret path under the real home`() {
        // The name is Loop-324's: the orchestrator has no default audits since Loop-326, and tests give it these.
        // Loop-324: no path under the real home reaches a call that touches the file system, as the check sandbox denies
        // that stat. Loop-326: the test never names the real home. It reads the deny paths' entries, with no file system
        // call, and compares names only (Path.startsWith, equality), so it holds whatever the real home is, `/` or `/var`.
        val audits = AttemptAudits.ofEmptyHome()
        val denyPaths = audits.denyPaths(loopHome = loopHome, deny = DenyList())
        // DenyPaths holds each path with and without macOS's /private prefix, so the test compares them without it.
        val entries = denyPaths.entryPaths.map(::public)

        assertEquals(AttemptAudits.EMPTY_HOME, audits.home)
        assertTrue(audits.keychainFile.startsWith(AttemptAudits.EMPTY_HOME), "${audits.keychainFile} is not under the empty home")
        entries.forEach { path ->
            assertTrue(
                path.startsWith(AttemptAudits.EMPTY_HOME) || path.startsWith(public(loopHome)),
                "$path is not under the empty home or the loop home",
            )
        }
        // Homes an owner could have, the root and /var among them, and a fake one under the test's folder: no secret of
        // theirs is a deny path, as the deny paths name the empty home's.
        listOf(Path.of("/"), Path.of("/var"), public(loopHome).resolve("owner")).forEach { home ->
            (Profiles.SECRET_FOLDERS + Profiles.SECRET_FILES).map { home.resolve(it) }.forEach { secret ->
                assertFalse(secret in entries, "the secret $secret of the home $home is a deny path")
            }
        }
        assertTrue(denyPaths.matches("/var/empty/.ssh/id_ed25519"))
        assertTrue(denyPaths.matches("/var/empty/.config/gh/hosts.yml"))
        assertTrue(denyPaths.matches("/var/empty/.docker/config.json"))
    }

    private fun public(path: Path): Path = if (path.startsWith(PRIVATE)) Path.of("/").resolve(PRIVATE.relativize(path)) else path

    private companion object {
        val PRIVATE: Path = Path.of("/private")
    }
}
