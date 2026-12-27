package loop.sandbox.seatbelt

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.Sandbox
import loop.api.SandboxDenial
import loop.api.SandboxPath
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.api.SandboxProviderContract
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEvent
import loop.runner.process.ProcessGroupLauncher
import loop.runner.process.SandboxLaunch
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * m5-38: [SandboxProviderContract] against the Seatbelt provider under a real `sandbox-exec`, its denials read from the
 * unified log. The profile of each case keeps the workspace writable and adds a secret folder, so the denied probe
 * hands back a denied write and a denied read with their operation and their path. Skips with a reason off macOS and
 * inside an outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set ([RealSeatbelt]). A failure's message
 * reaches the Gradle output ([FailuresOnConsole]).
 */
@ExtendWith(FailuresOnConsole::class)
class ProviderContractSeatbeltTest : SandboxProviderContract() {
    private val seen = CopyOnWriteArrayList<SandboxProfile>()
    private val outside: Path = Files.createTempDirectory("loop-contract-outside").toRealPath()
    private val secrets: Path = Files.createTempDirectory("loop-contract-secrets").toRealPath()
    private val secret: Path = secrets.resolve("token.txt").also { it.writeText("not for the sandbox") }

    @BeforeEach
    fun realSeatbelt() = RealSeatbelt.require()

    /** The Seatbelt provider, its sandboxes recording each profile they render. */
    override fun provider(): SandboxProvider =
        object : SandboxProvider {
            override val kind: String = SeatbeltProvider().kind

            override fun create(): Sandbox =
                SeatbeltSandbox(
                    render = { profile, tag, report ->
                        seen += profile
                        SeatbeltRender.render(profile, tag, report)
                    },
                )
        }

    override fun profilesSeen(): List<SandboxProfile> = seen

    override fun profile(workspace: Path): SandboxProfile = super.profile(workspace).copy(secrets = listOf(SandboxPath(secrets.toString())))

    override fun deniedProbe(workspace: Path): DeniedProbe =
        DeniedProbe(
            listOf("sh", "-c", "echo x > '${outside.resolve("written.txt")}'; cat '$secret'; exit 0"),
            listOf(
                SandboxDenial("file-write-create", outside.resolve("written.txt").toString()),
                SandboxDenial("file-read-data", secret.toString()),
            ),
        )

    @Test
    fun `through the shared start, the denied write and read come back on the end and nothing was written or read`() {
        val workspace = Files.createTempDirectory("loop-contract-launch").toRealPath()
        val probe = deniedProbe(workspace)
        val spec =
            LaunchSpec(
                probe.argv,
                workspace,
                mapOf("PATH" to "/usr/bin:/bin"),
                sandbox = SandboxLaunch(SeatbeltProvider().create(), profile(workspace)),
            )

        val events = runBlocking { withTimeout(60.seconds) { ProcessGroupLauncher().launch(spec).toList() } }

        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertTrue(exited.denials.containsAll(probe.denials), "the sandbox handed back ${exited.denials}")
        assertNull(exited.incomplete)
        assertFalse(outside.resolve("written.txt").exists(), "the denied write happened")
        val stdout = events.filterIsInstance<ProcessEvent.Line>().map { it.text }
        assertTrue(stdout.none { "not for the sandbox" in it }, "the denied read happened: $stdout")
    }

    @Test
    fun `a process with nothing denied hands back no denial of its rules`() {
        val workspace = Files.createTempDirectory("loop-contract-clean").toRealPath()
        val wrapped =
            SeatbeltProvider().create().wrap(
                loop.api.SandboxCommand(listOf("/bin/echo", "clean"), workspace, mapOf("PATH" to "/usr/bin:/bin")),
                SandboxProfile(writable = listOf(SandboxPath(workspace.toString()))),
            )
        val process = ProcessBuilder(wrapped.argv).directory(workspace.toFile()).start()
        process.inputStream.readAllBytes()
        process.waitFor()

        assertEquals(emptyList(), wrapped.denials().filter { it.operation.startsWith("file-") && !it.target.startsWith("/dev/") })
    }
}
