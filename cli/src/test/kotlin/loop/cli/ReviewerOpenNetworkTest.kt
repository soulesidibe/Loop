package loop.cli

import loop.api.RunnerProcess
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxNetwork
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Review round 2 of #277: a merge risk reviewer keeps open outbound for its model API, outside any proxy, so the host
 * sandbox tells the run the workspace key of each reviewer profile it builds, and the audit says that workspace's
 * network incomplete.
 */
class ReviewerOpenNetworkTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a reviewer profile with open outbound tells the key of its workspace`() {
        val real = root.toRealPath()
        val home = real.resolve("home").createDirectories()
        val workspaceRoot = real.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("Loop-7").createDirectories()
        val told = mutableListOf<String>()
        val sandbox =
            HostRunnerSandbox(
                sandbox =
                    object : Sandbox {
                        override val kind = "probe"

                        override fun wrap(
                            command: SandboxCommand,
                            profile: SandboxProfile,
                        ): SandboxedCommand = error("nothing runs here")
                    },
                config = SandboxConfig(kind = "probe"),
                deny = DenyList(),
                loopHome = home.resolve(".loop").createDirectories(),
                workspaceRoot = workspaceRoot,
                host =
                    HostPaths(
                        home = home,
                        userTemp = real.resolve("user-temp").createDirectories(),
                        userCache = real.resolve("user-cache").createDirectories(),
                        keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
                        agentPath = "/usr/bin:/bin",
                    ),
                openReview = { told += it },
            )

        val profile = sandbox.reviewer(workspace, RunnerProcess(real.resolve("review-tmp").createDirectories()))

        assertEquals(SandboxNetwork.Outbound.Open, profile.network.outbound)
        assertEquals(listOf("Loop-7"), told)
    }
}
