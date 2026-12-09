package loop.core.audit

import loop.core.sandbox.DenyList
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Review round 2 of #277: what the audit of an attempt says of its network once a merge risk reviewer ran in its
 * workspace with open outbound, outside the attempt's proxy. Loop-324: the orchestrator's default audits sit on an empty
 * home, never the owner's.
 */
class AttemptAuditsTest {
    private val loopHome: Path = createTempDirectory("loop-attempt-audits")

    @Test
    fun `an audited network is incomplete once a reviewer ran open in the workspace, and nothing else changes`() {
        assertEquals(NetworkAudit.INCOMPLETE, AttemptAudits.networkOf(NetworkAudit.AUDITED, reviewedOpen = true))
        assertEquals(NetworkAudit.AUDITED, AttemptAudits.networkOf(NetworkAudit.AUDITED, reviewedOpen = false))
        assertEquals(NetworkAudit.INCOMPLETE, AttemptAudits.networkOf(NetworkAudit.INCOMPLETE, reviewedOpen = true))
        assertEquals(NetworkAudit.NOT_AUDITED, AttemptAudits.networkOf(NetworkAudit.NOT_AUDITED, reviewedOpen = true))
    }

    @Test
    fun `the orchestrator's default audits resolve no secret path under the real home`() {
        // Loop-324: no path under the real home reaches a call that touches the file system, as the check sandbox denies
        // that stat. Path.startsWith compares names only.
        val realHomes =
            listOfNotNull(
                Path.of(System.getProperty("user.home")),
                System.getenv("HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) },
            ).distinct()
        val audits = AttemptAudits.ofEmptyHome()
        val denyPaths = audits.denyPaths(loopHome = loopHome, deny = DenyList())

        assertEquals(AttemptAudits.EMPTY_HOME, audits.home)
        realHomes.forEach { real ->
            assertFalse(AttemptAudits.EMPTY_HOME.startsWith(real), "the empty home sits under $real")
            denyPaths.entryPaths.forEach { path -> assertFalse(path.startsWith(real), "$path sits under $real") }
        }
        assertTrue(denyPaths.matches("/var/empty/.ssh/id_ed25519"))
        assertTrue(denyPaths.matches("/var/empty/.config/gh/hosts.yml"))
        assertTrue(denyPaths.matches("/var/empty/.docker/config.json"))
    }
}
