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
        // that stat. Path.startsWith compares names only. Loop-326: every deny path sits under the empty home or the
        // test's loop home, and no secret of the real home is a deny path, whatever the real home is, `/` or `/var` too.
        val realHomes =
            listOfNotNull(
                Path.of(System.getProperty("user.home")),
                System.getenv("HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) },
            ).map { it.toAbsolutePath().normalize() }
                .distinct()
                .filter { it != AttemptAudits.EMPTY_HOME }
        val audits = AttemptAudits.ofEmptyHome()
        val denyPaths = audits.denyPaths(loopHome = loopHome, deny = DenyList())

        assertEquals(AttemptAudits.EMPTY_HOME, audits.home)
        assertTrue(audits.keychainFile.startsWith(AttemptAudits.EMPTY_HOME), "${audits.keychainFile} is not under the empty home")
        // DenyPaths holds each path with and without macOS's /private prefix, so the test compares them without it.
        denyPaths.entryPaths.map(::public).forEach { path ->
            assertTrue(
                path.startsWith(AttemptAudits.EMPTY_HOME) || path.startsWith(public(loopHome)),
                "$path is not under the empty home or the loop home",
            )
        }
        realHomes.forEach { real ->
            // A file in each secret folder, as any path named gh is a deny path by its name alone.
            (Profiles.SECRET_FOLDERS.map { "$it/secret" } + Profiles.SECRET_FILES).forEach { secret ->
                assertFalse(denyPaths.matches(real.resolve(secret).toString()), "the $secret of $real is a deny path")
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
