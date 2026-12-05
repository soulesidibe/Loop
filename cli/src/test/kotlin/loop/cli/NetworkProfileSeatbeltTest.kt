package loop.cli

import loop.api.IncompleteDenialsException
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxNetwork
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.core.events.NetworkRefused
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkProxy
import loop.core.sandbox.NetworkProxyEnv
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.sandbox.Upstream
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * m5-33, story 156: probes under the agent profile behind the attempt's network proxy, through a real `sandbox-exec`.
 * The profile is the one `Profiles.agent` builds for an attempt whose proxy runs, wrapped by the Seatbelt provider found
 * through `ServiceLoader`, the path `loop run` takes, and the proxy is Loop's, its upstream a local fake. A probe reaches
 * a server on the loopback interface and the proxy, which tunnels to a host of its allow list only, while a direct
 * connection to an address off the loopback interface is denied by the sandbox. Skips with a reason off macOS and inside
 * an outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set, as in the macOS CI job. No case runs
 * `security` or touches a keychain.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class NetworkProfileSeatbeltTest {
    private lateinit var root: Path
    private lateinit var workspace: Path
    private lateinit var sandbox: Sandbox
    private lateinit var profile: SandboxProfile
    private lateinit var closedCheck: SandboxProfile
    private lateinit var env: Map<String, String>
    private lateinit var proxy: NetworkProxy
    private lateinit var logHold: RealSeatbelt.LogHold
    private val servers = CopyOnWriteArrayList<ServerSocket>()
    private val refused = CopyOnWriteArrayList<String>()
    private var loopbackPort = 0

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(NetworkProfileSeatbeltTest::class.java)
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "network-probe-").toRealPath()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        workspace = workspaceRoot.resolve("Probe-1").createDirectories()
        val attemptTemp = root.resolve("attempt-tmp").createDirectories()

        // The build's own server on the loopback interface, and the one host the proxy tunnels to, both answering HTTP.
        loopbackPort = httpServer(LOOPBACK_BODY)
        val upstreamPort = httpServer(UPSTREAM_BODY)
        proxy =
            NetworkProxy(
                allow = listOf(HostPattern(ALLOWED)),
                secret = SECRET,
                record = { _, data -> refused += data[NetworkRefused.HOST].orEmpty() },
                upstream = Upstream { _, _, _ -> Socket(InetAddress.getLoopbackAddress(), upstreamPort) },
            ).also { it.start() }

        val path = "/usr/bin:/bin:/usr/sbin:/sbin"
        val hostEnv = mapOf("HOME" to home.toString(), "PATH" to path)
        val host = hostPaths(hostEnv, home, home.resolve("Library/Keychains/loop.keychain-db")).getOrThrow()
        profile =
            Profiles
                .agent(
                    SandboxConfig(kind = "seatbelt"),
                    DenyList(),
                    SandboxNeeds.NONE,
                    AttemptPaths(workspace, workspaceRoot, attemptTemp, loopHome, networkProxy = true),
                    host,
                ).getOrThrow()
        assertEquals(SandboxNetwork.PROXY, profile.network)
        // A check of a merge check, after the attempt: its proxy stopped, the profile has no way out (review round 1 of #277).
        closedCheck =
            Profiles
                .check(
                    SandboxConfig(kind = "seatbelt"),
                    DenyList(),
                    AttemptPaths(workspace, workspaceRoot, attemptTemp, loopHome, networkProxy = false),
                    host,
                ).getOrThrow()
        assertEquals(SandboxNetwork.CLOSED, closedCheck.network)
        sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }.create()
        env = hostEnv + ("TMPDIR" to attemptTemp.toString()) + NetworkProxyEnv.of(proxy.address, SECRET)
    }

    @AfterAll
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        runCatching { if (::proxy.isInitialized) proxy.close() }.onFailure { failures.add(it) }
        servers.forEach { server -> runCatching { server.close() }.onFailure { failures.add(it) } }
        runCatching { if (::root.isInitialized) root.toFile().deleteRecursively() }.onFailure { failures.add(it) }
        runCatching { if (::logHold.isInitialized) logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    fun `a probe reaches a server on the loopback interface`() {
        val outcome = probe("curl -sS --noproxy '*' --max-time 10 http://127.0.0.1:$loopbackPort/")

        assertEquals(0, outcome.exit, outcome.describe())
        assertContains(outcome.output, LOOPBACK_BODY)
    }

    @Test
    fun `a probe reaches the proxy, which tunnels to a host of its allow list and refuses another`() {
        // curl reads http_proxy from the env, and -p asks the proxy for a CONNECT tunnel, as an HTTPS client does.
        val allowed = probe("curl -sS -p --max-time 10 http://$ALLOWED/")
        val other = probe("curl -sS -p --max-time 10 http://$OTHER/")

        assertEquals(0, allowed.exit, allowed.describe())
        assertContains(allowed.output, UPSTREAM_BODY)
        assertTrue(other.exit != 0, other.describe())
        assertContains(other.output, "403")
        assertEquals(listOf("$OTHER:80"), refused.toList())
    }

    @Test
    fun `a request to the proxy without the attempt's secret is answered 407`() {
        // Another attempt's process that found the port: the proxy's URL without the secret.
        val stranger = probe("curl -sS -p --max-time 10 --proxy http://${proxy.address} -o /dev/null -w '%{http_code}' http://$ALLOWED/")

        assertTrue(stranger.exit != 0, stranger.describe())
        assertContains(stranger.output, "407")
    }

    @Test
    fun `a check with no proxy running, a merge check's after the attempt, is denied a direct connection`() {
        val outcome =
            probe(
                "curl -sS --noproxy '*' --connect-timeout 5 http://$OFF_LOOPBACK/",
                closedCheck,
                env.filterKeys {
                    it !in
                        proxyNames
                },
            )
        val outbound = { denial: SandboxDenial -> denial.operation == "network-outbound" && denial.target.endsWith(":80") }
        val denied = outcome.withDenial(outbound)

        assertTrue(denied.exit != 0, denied.describe())
        assertTrue(denied.denials.any(outbound), denied.describe())
    }

    @Test
    fun `a direct connection to an address off the loopback interface is denied by the sandbox`() {
        // A documentation address (RFC 5737), never routed: without the sandbox the probe would only time out.
        val outcome = probe("curl -sS --noproxy '*' --connect-timeout 5 http://$OFF_LOOPBACK/")
        // Seatbelt logs the denial without the address, as `network-outbound remote:*:80`.
        val outbound = { denial: SandboxDenial -> denial.operation == "network-outbound" && denial.target.endsWith(":80") }
        val denied = outcome.withDenial(outbound)

        assertTrue(denied.exit != 0, denied.describe())
        assertTrue(denied.denials.any(outbound), denied.describe())
    }

    /** A server on the loopback interface answering every request with [body], closed at the end of the class; its port. */
    private fun httpServer(body: String): Int {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).also { servers += it }
        thread(isDaemon = true, name = "network-probe-$body") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        @Suppress("ControlFlowWithEmptyBody")
                        while (reader.readLine()?.isNotEmpty() == true) {}
                        it.getOutputStream().write(
                            "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray(),
                        )
                    }
                }
            }
        }
        return server.localPort
    }

    /** What a probe did: its exit code, its output and error merged, and what Seatbelt denied it. */
    private class Outcome(
        val exit: Int,
        val output: String,
        val denials: List<SandboxDenial>,
        private val again: () -> Outcome,
    ) {
        fun describe(): String =
            "exit $exit, output: ${output.take(MAX_SHOWN)}, denials: " +
                denials.distinct().take(MAX_SHOWN).joinToString("; ") { "${it.operation} ${it.target}" }

        /**
         * This outcome, or when the probe failed without a denial [expected] accepts, the same probe run again, at most
         * [DENIAL_RETRIES] more times: the denials are best effort (m5-38), a line can reach the stored log late.
         */
        fun withDenial(expected: (SandboxDenial) -> Boolean): Outcome {
            var outcome = this
            repeat(DENIAL_RETRIES) {
                if (outcome.exit == 0 || outcome.denials.any(expected)) return outcome
                println("probe: the expected denial is missing, the probe runs again\n  ${outcome.describe()}")
                outcome = outcome.again()
            }
            return outcome
        }
    }

    /**
     * Runs [script] with `/bin/sh` in the workspace, under the agent's profile behind the proxy and with its environment
     * unless [under] and [with] say otherwise.
     */
    private fun probe(
        script: String,
        under: SandboxProfile = profile,
        with: Map<String, String> = env,
    ): Outcome {
        val wrapped = sandbox.wrap(SandboxCommand(listOf("/bin/sh", "-c", script), workspace, with), under)
        try {
            val builder =
                ProcessBuilder(wrapped.argv)
                    .directory(workspace.toFile())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            builder.environment().clear()
            builder.environment().putAll(wrapped.environment)
            val started = System.nanoTime()
            val process = builder.start()
            val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
            if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                fail("the probe did not end within $PROBE_SECONDS seconds: $script")
            }
            val ran = (System.nanoTime() - started) / 1_000_000
            val printed = output.get(10, TimeUnit.SECONDS)
            val denials =
                try {
                    wrapped.denials()
                } catch (e: IncompleteDenialsException) {
                    e.denials
                }
            val outcome = Outcome(process.exitValue(), printed, denials) { probe(script, under, with) }
            // The report keeps what each probe did and how long it took, for a CI run's record.
            println("probe: $script\n  ran $ran ms\n  ${outcome.describe()}")
            return outcome
        } finally {
            wrapped.release()
        }
    }

    private companion object {
        const val ALLOWED = "registry.example.com"
        const val SECRET = "probe-secret"
        val proxyNames = NetworkProxyEnv.PROXY_NAMES + NetworkProxyEnv.PROXY
        const val OTHER = "exfil.example.org"
        const val OFF_LOOPBACK = "192.0.2.1"
        const val LOOPBACK_BODY = "loopback-server"
        const val UPSTREAM_BODY = "allowed-upstream"
        const val PROBE_SECONDS = 60L
        const val MAX_SHOWN = 2_000

        /** How many more times a probe whose expected denial is missing runs again, see `Outcome.withDenial`. */
        const val DENIAL_RETRIES = 2
    }
}
