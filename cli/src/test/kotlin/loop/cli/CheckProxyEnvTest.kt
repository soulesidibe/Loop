package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNetwork
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.broker.AttemptBroker
import loop.core.broker.AttemptGrant
import loop.core.broker.NetworkProxyBroker
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.NetworkConfig
import loop.core.sandbox.NetworkProxyEnv
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CheckProcess
import loop.core.verify.CoreCheckRunner
import loop.core.workflow.CheckConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * m5-33: a check `loop run` starts while its attempt's network proxy runs, through the env [checkEnvironment] builds and
 * the core check runner with a check sandbox, the path a real check takes. The sandbox here wraps nothing and keeps the
 * profile it is given, so the check is a plain `env` whose output is the environment it really got. The proxy is a real
 * one, started by the broker of `loop run` for the attempt.
 */
class CheckProxyEnvTest {
    @TempDir
    lateinit var root: Path

    private val attempt = AttemptId("attempt-1")
    private val profiles = CopyOnWriteArrayList<SandboxProfile>()

    private val broker =
        NetworkProxyBroker(
            delegate =
                object : AttemptBroker {
                    override fun grant(grant: AttemptGrant): Map<String, String> = emptyMap()

                    override fun revoke(attemptId: AttemptId) {}
                },
            sink =
                object : EventSink {
                    override suspend fun record(event: RecordedEvent): Result<Unit> = Result.success(Unit)
                },
            clock = Clock.System,
            redactor = Redactor { it },
            history = { Result.success(emptyList()) },
        )

    /** Starts the command as it is, keeping the profile it would run under. */
    private val unwrapped =
        object : Sandbox {
            override val kind = "probe"

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
            ): SandboxedCommand {
                profiles += profile
                return object : SandboxedCommand {
                    override val argv = command.argv
                    override val environment = command.environment

                    override fun denials(): List<SandboxDenial> = emptyList()
                }
            }
        }

    private lateinit var address: String
    private lateinit var secret: String

    @BeforeTest
    fun startProxy() {
        broker.grant(
            AttemptGrant(
                ProjectId("p"),
                RunId("r"),
                attempt,
                "default:t-1",
                "t-1",
                root.resolve("attempt"),
                listOf("review"),
                network = NetworkConfig(),
            ),
        )
        address = checkNotNull(broker.address(attempt))
        secret = checkNotNull(NetworkProxyEnv.secret(checkNotNull(broker.env(attempt))))
    }

    @AfterTest
    fun stopProxy() = broker.revoke(attempt)

    @Test
    fun `the check environment carries HTTPS_PROXY, HTTP_PROXY and http_proxy of the proxy, its profile reaching only loopback`() {
        val env = checkEnv()

        listOf("HTTPS_PROXY", "HTTP_PROXY", "http_proxy").forEach { name ->
            assertEquals("http://loop:$secret@$address", env[name], name)
        }
        assertEquals(SandboxNetwork.PROXY, profiles.single().network)
    }

    @Test
    fun `Gradle gets https proxyHost and https proxyPort of the proxy in GRADLE_OPTS, with the attempt's secret`() {
        val options = checkEnv()["GRADLE_OPTS"].orEmpty().split(' ')
        val port = address.substringAfterLast(':')

        assertTrue("-Dhttps.proxyHost=127.0.0.1" in options, "$options")
        assertTrue("-Dhttps.proxyPort=$port" in options, "$options")
        assertTrue("-Dhttp.proxyHost=127.0.0.1" in options && "-Dhttp.proxyPort=$port" in options, "$options")
        assertTrue("-Dhttps.proxyUser=loop" in options && "-Dhttps.proxyPassword=$secret" in options, "$options")
    }

    @Test
    fun `Loop adds no JAVA_TOOL_OPTIONS, and a check of an attempt with no proxy gets none of its variables and only loopback`() {
        assertFalse("JAVA_TOOL_OPTIONS" in checkEnv())

        val unproxied = checkEnv(AttemptId("attempt-2"))
        assertNull(unproxied["HTTPS_PROXY"])
        assertFalse(unproxied["GRADLE_OPTS"].orEmpty().contains("proxyHost"), "${unproxied["GRADLE_OPTS"]}")
        assertEquals(SandboxNetwork.CLOSED, profiles.last().network, "no proxy running, a merge check's, never open outbound")
    }

    /** What a command check of [of] printed with `env`: the environment it ran with. */
    private fun checkEnv(of: AttemptId = attempt): Map<String, String> {
        val home = root.resolve("home").createDirectories()
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val host = HostPaths(home, root.resolve("user-temp"), root.resolve("user-cache"), home.resolve("loop.keychain-db"), PATH)
        val checks =
            CheckSandbox(
                sandbox = unwrapped,
                config = SandboxConfig(kind = "probe"),
                deny = DenyList(),
                loopHome = home.resolve(".loop"),
                workspaceRoot = workspaceRoot,
                host = host,
                tempRoot = Files.createDirectories(root.resolve("tmp")),
            )
        val hostEnv = mapOf("HOME" to home.toString(), "PATH" to PATH)
        val env = checkEnvironment(mapOf("LOOP_ATTEMPT_ID" to of.value), emptySet(), hostEnv, broker::env)
        val result =
            runBlocking {
                CoreCheckRunner(sandbox = Result.success(checks))
                    .run(CheckConfig.Command("env", timeoutMs = 30_000), workspace, env, CheckProcess.CHECK)
            }
        assertEquals(0, result.exitCode, "${result.startError} ${result.output}")
        return result.output
            .lines()
            .filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
    }

    private companion object {
        const val PATH = "/usr/bin:/bin:/usr/sbin:/sbin"
    }
}
