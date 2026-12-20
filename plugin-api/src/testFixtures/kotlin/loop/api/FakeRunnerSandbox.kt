package loop.api

import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The fake [RunnerSandbox] (m5-19): its [sandbox] is a [FakeSandbox] handing back the scripted [denials] after each
 * process, so a runner's test sees which commands it wrapped and what became of a denial, without macOS. Every profile is
 * empty, and the processes the runner declared are kept in [processes].
 */
public class FakeRunnerSandbox(
    override val loopHome: Path,
    denials: List<SandboxDenial> = emptyList(),
    override val userTemp: Path = Path.of(System.getProperty("java.io.tmpdir")),
    /** The paths of the home folder the workflow opens, `sandbox.read_home` ([RunnerSandbox.readsHome]). */
    private val readHome: List<Path> = emptyList(),
) : RunnerSandbox {
    override fun readsHome(path: Path): Boolean = readHome.any { path.startsWith(it) }

    override val sandbox: FakeSandbox = FakeSandbox(denials = denials)

    private val declared = CopyOnWriteArrayList<RunnerProcess>()

    /** Every process the runner asked a profile for, in order. */
    public val processes: List<RunnerProcess> get() = declared.toList()

    override fun agent(
        ctx: AttemptContext,
        process: RunnerProcess,
    ): SandboxProfile = SandboxProfile().also { declared += process }

    override fun reviewer(
        workspace: Path,
        process: RunnerProcess,
    ): SandboxProfile = SandboxProfile().also { declared += process }

    override fun agentHome(needs: SandboxNeeds): SandboxProfile = SandboxProfile()

    override fun environment(
        ctx: AttemptContext,
        env: Map<String, String>,
        temp: Path,
    ): Map<String, String> = env + ("TMPDIR" to temp.toString())
}
