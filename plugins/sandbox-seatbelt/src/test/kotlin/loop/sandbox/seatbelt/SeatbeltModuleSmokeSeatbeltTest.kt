package loop.sandbox.seatbelt

import kotlinx.coroutines.test.runTest
import loop.api.ProjectId
import loop.api.RealIntegration
import loop.api.Sandbox
import loop.api.SandboxProvider
import loop.runner.process.ProcessGroupLauncher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * m5-03: proves the module's classpath before m5-18 and m5-38 need it, so a missing dependency fails here. Its name
 * ends in `SeatbeltTest`, so the macOS CI job runs it too.
 */
class SeatbeltModuleSmokeSeatbeltTest {
    @Test
    fun `plugin-api, the coroutines test library and the plugin-api test fixtures are on the classpath`() =
        runTest {
            assertEquals("p-1", ProjectId("p-1").value)
            assertTrue(RealIntegration.targets(emptyMap()).isEmpty())
        }

    @Test
    fun `runner-process is on the classpath`() {
        assertEquals("ProcessGroupLauncher", ProcessGroupLauncher::class.simpleName)
    }

    @Test
    fun `the Sandbox and SandboxProvider interfaces of plugin-api are on the classpath`() {
        assertTrue(Sandbox::class.java.isInterface)
        assertTrue(SandboxProvider::class.java.isInterface)
    }
}
