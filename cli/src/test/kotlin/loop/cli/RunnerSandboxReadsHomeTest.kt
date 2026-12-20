package loop.cli

import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-534: [HostRunnerSandbox.readsHome] tells the claude-code runner whether `sandbox.read_home` opens the owner's
 * `~/.gitconfig`, listed itself or by a folder above it, so the agent keeps reading it rather than a git config of Loop's.
 */
class RunnerSandboxReadsHomeTest {
    @TempDir
    lateinit var root: Path

    private fun sandbox(readHome: List<Path>): HostRunnerSandbox {
        val home = root.resolve("home")
        return HostRunnerSandbox(
            sandbox =
                object : Sandbox {
                    override val kind = "probe"

                    override fun wrap(
                        command: SandboxCommand,
                        profile: SandboxProfile,
                    ): SandboxedCommand = error("nothing runs here")
                },
            config = SandboxConfig(kind = "probe", readHome = readHome),
            deny = DenyList(),
            loopHome = home.resolve(".loop"),
            workspaceRoot = root.resolve("workspaces"),
            host =
                HostPaths(
                    home = home,
                    userTemp = root.resolve("user-temp"),
                    userCache = root.resolve("user-cache"),
                    keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
                    agentPath = "/usr/bin:/bin",
                ),
        )
    }

    @Test
    fun `read_home opens the gitconfig when it lists the file or a folder above it, and not otherwise`() {
        val home = root.resolve("home")
        val gitconfig = home.resolve(".gitconfig")

        assertTrue(sandbox(listOf(gitconfig)).readsHome(gitconfig))
        assertTrue(sandbox(listOf(home)).readsHome(gitconfig))
        assertFalse(sandbox(emptyList()).readsHome(gitconfig))
        assertFalse(sandbox(listOf(home.resolve(".local/bin"), home.resolve(".gitconfig.d"))).readsHome(gitconfig))
    }
}
