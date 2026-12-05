package loop.core.audit

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Review round 2 of #277: what the audit of an attempt says of its network once a merge risk reviewer ran in its
 * workspace with open outbound, outside the attempt's proxy.
 */
class AttemptAuditsTest {
    @Test
    fun `an audited network is incomplete once a reviewer ran open in the workspace, and nothing else changes`() {
        assertEquals(NetworkAudit.INCOMPLETE, AttemptAudits.networkOf(NetworkAudit.AUDITED, reviewedOpen = true))
        assertEquals(NetworkAudit.AUDITED, AttemptAudits.networkOf(NetworkAudit.AUDITED, reviewedOpen = false))
        assertEquals(NetworkAudit.INCOMPLETE, AttemptAudits.networkOf(NetworkAudit.INCOMPLETE, reviewedOpen = true))
        assertEquals(NetworkAudit.NOT_AUDITED, AttemptAudits.networkOf(NetworkAudit.NOT_AUDITED, reviewedOpen = true))
    }
}
