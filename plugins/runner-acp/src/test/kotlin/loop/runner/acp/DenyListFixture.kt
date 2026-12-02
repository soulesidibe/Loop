package loop.runner.acp

import loop.api.DenyClass
import loop.api.DenyEntry
import loop.api.DenyListFixture

/**
 * The built in entries as `loop.core.sandbox.DenyList` hands them over (m5-08), from [DenyListFixture.BUILT_IN], which
 * `DenyListTest` keeps equal to it, then one a workflow added under `deny:`.
 */
internal val DENY_LIST: List<DenyEntry> =
    DenyListFixture.BUILT_IN +
        DenyEntry("deploy", DenyClass.Violation, listOf("make deploy"), executables = listOf("/usr/local/bin/deploy-prod"))
