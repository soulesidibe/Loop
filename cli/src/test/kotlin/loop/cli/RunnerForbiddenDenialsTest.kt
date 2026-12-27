package loop.cli

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import loop.api.FakeSandbox
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEvent
import loop.runner.process.ProcessGroupLauncher
import loop.runner.process.SandboxLaunch
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A runner's process keeps at most 1,000 of its denials, and a denial of a deny list path is among them however late it came. */
class RunnerForbiddenDenialsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `an agent's forbidden denial that came after a thousand others is kept`() {
        val home = root.toRealPath().resolve("home").createDirectories()
        val workspaces = root.resolve("workspaces").createDirectories()
        val key = SandboxDenial("file-read-data", home.resolve(".ssh/id_ed25519").toString())
        val noise = (1..1200).map { SandboxDenial("file-read-data", "/opt/noise/$it") }
        val sandbox =
            HostRunnerSandbox(
                sandbox = FakeSandbox(denials = noise + key),
                config = SandboxConfig(kind = "fake"),
                deny = DenyList(),
                loopHome = home.resolve(".loop"),
                workspaceRoot = workspaces,
                host =
                    HostPaths(
                        home = home,
                        userTemp = root.resolve("user-temp"),
                        userCache = root.resolve("user-cache"),
                        keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
                        agentPath = "/usr/bin:/bin",
                    ),
            )
        val spec =
            LaunchSpec(
                listOf("true"),
                workspaces,
                mapOf("PATH" to "/usr/bin:/bin"),
                sandbox = SandboxLaunch(sandbox.sandbox, SandboxProfile()),
            )

        val exited = assertIs<ProcessEvent.Exited>(runBlocking { ProcessGroupLauncher().launch(spec).toList() }.last())

        assertTrue(key in exited.denials)
        assertEquals(201, exited.incomplete?.dropped)
    }
}
