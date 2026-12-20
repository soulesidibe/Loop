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
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Why the JVM probe's `direct` outcome does not show the sandbox refusing the connect, or null when it does: a non zero
 * exit, no `direct connected`, and the connect failed with `Operation not permitted`, the sandbox's EPERM.
 */
internal fun directRefusalProblem(
    exit: Int,
    output: String,
): String? =
    when {
        exit == 0 -> "the direct probe exited 0"
        "direct connected" in output -> "the direct probe printed direct connected"
        "direct failed:" !in output || "Operation not permitted" !in output ->
            "the direct connect did not fail with Operation not permitted"
        else -> null
    }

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
    private lateinit var proxiedCheck: SandboxProfile
    private lateinit var env: Map<String, String>
    private lateinit var proxy: NetworkProxy
    private lateinit var logHold: RealSeatbelt.LogHold
    private val servers = CopyOnWriteArrayList<ServerSocket>()
    private val refused = CopyOnWriteArrayList<String>()
    private var loopbackPort = 0
    private lateinit var python: Path
    private lateinit var procargsReader: Path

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
        // A check during the attempt, its proxy running.
        proxiedCheck =
            Profiles
                .check(
                    SandboxConfig(kind = "seatbelt"),
                    DenyList(),
                    AttemptPaths(workspace, workspaceRoot, attemptTemp, loopHome, networkProxy = true),
                    host,
                ).getOrThrow()
        assertEquals(SandboxNetwork.PROXY, proxiedCheck.network)
        sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }.create()
        // The developer tools' Python, a binary outside the system's, as the runners are, by its own path (no xcrun shim).
        python =
            runCatching { Path.of(hostOutput("xcrun", "-f", "python3").trim()).toRealPath() }.getOrNull()
                ?: fail("the developer tools name no python3 (`xcrun -f python3`), the arguments reader needs one")
        procargsReader = workspace.resolve("procargs.py").also { it.writeText(PROCARGS_READER) }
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
        assertEquals(listOf("$OTHER:80"), refused.filter { it.startsWith("$OTHER:") })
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

    @Test
    fun `a JVM with only Gradle's proxy options reaches the proxy at the IPv6 loopback address under the agent and check profiles`() {
        // Loop-550: on macOS 26 a dual stack JVM socket to 127.0.0.1 asks for ::ffff:127.0.0.1, which the profiles'
        // localhost rule does not match, so Gradle gets ::1. The probe picks the proxy as the JVM's own proxy selector does
        // from the system properties alone (no preferIPv4Stack), connects on a default socket and fetches the allowed host.
        // It asks the proxy for a host off the list too, answered 403, and connects directly to an address off loopback,
        // which the profile denies. On macOS 27 the JVM reaches 127.0.0.1 as well, so only a run on macOS 26, the seatbelt
        // CI job's on macos-26-intel, shows that ::1 is what makes the difference.
        val source = workspace.resolve("ProxyProbe.java").also { it.writeText(PROXY_PROBE) }
        val options = NetworkProxyEnv.gradleOptions(proxy.port, SECRET).joinToString(" ")
        val jvmEnv = env + ("JAVA_HOME" to System.getProperty("java.home"))
        val java = "\"${'$'}JAVA_HOME/bin/java\" $options '$source'"
        // The macOS 26 failure: a connection to the proxy's port denied. Another denial in the log (Loop-319) is not this one.
        val toProxy = { denial: SandboxDenial -> denial.operation == "network-outbound" && denial.target.endsWith(":${proxy.port}") }
        val direct = { denial: SandboxDenial -> denial.operation == "network-outbound" && denial.target.endsWith(":80") }

        for ((name, under) in listOf("agent" to profile, "check" to proxiedCheck)) {
            val allowed = probe("$java proxy $ALLOWED", under, jvmEnv)
            val other = probe("$java proxy $JVM_OTHER", under, jvmEnv)
            val off = probe("$java direct $OFF_LOOPBACK", under, jvmEnv).withDenial(direct)

            assertEquals(0, allowed.exit, "$name: ${allowed.describe()}")
            assertContains(allowed.output, "proxy 0:0:0:0:0:0:0:1:${proxy.port}", message = name)
            assertContains(allowed.output, "HTTP/1.1 200", message = name)
            assertContains(allowed.output, UPSTREAM_BODY, message = name)
            assertTrue(allowed.denials.none(toProxy), "$name: ${allowed.describe()}")
            assertTrue(other.exit != 0, "$name: ${other.describe()}")
            assertContains(other.output, "proxy 0:0:0:0:0:0:0:1:${proxy.port}", message = name)
            assertContains(other.output, "HTTP/1.1 403", message = name)
            assertTrue(other.denials.none(toProxy), "$name: ${other.describe()}")
            // Loop-568: the probe's own EPERM is the evidence. Off the sandbox a connect to the never routed OFF_LOOPBACK
            // times out instead, while the denial log is best effort (m5-38) and can miss the line even after the retries.
            directRefusalProblem(off.exit, off.output)?.let { fail("$name: $it, ${off.describe()}") }
            if (off.denials.none(direct)) println("probe: $name: the direct connect's denial is not in the log")
        }
        assertEquals(listOf("$JVM_OTHER:443"), refused.filter { it.startsWith("$JVM_OTHER:") })
    }

    @Test
    fun `a process of another attempt cannot read this attempt's arguments and environment, while it reads its own`() {
        // Review round 2 of #277: attempt B, another sandbox under the same agent profile, carries the proxy's secret in its
        // environment and, as Gradle's JVM does, on its arguments. Its arguments and environment are a sysctl read
        // (KERN_PROCARGS2), denied as `sysctl-read kern.procargs2.<pid>`.
        val other =
            sandbox.wrap(
                SandboxCommand(
                    listOf(python.toString(), "-I", "-c", "import time; time.sleep(30)", "-Dhttps.proxyPassword=$ARGUMENT_MARK"),
                    workspace,
                    env + (MARK_NAME to ENVIRONMENT_MARK),
                ),
                profile,
            )
        val started =
            ProcessBuilder(other.argv)
                .directory(workspace.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .apply {
                    environment().clear()
                    environment().putAll(other.environment)
                }.start()
        try {
            // Outside any sandbox the reader sees both marks once B runs Python: a binary whose arguments the system shows.
            val seen = waitForMarks(started.pid())
            assertContains(seen, ARGUMENT_MARK)
            assertContains(seen, ENVIRONMENT_MARK)

            val procargs = { denial: SandboxDenial -> denial.operation == "sysctl-read" && denial.target.startsWith("kern.procargs") }
            val stranger = probe("'$python' -I '$procargsReader' ${started.pid()}").withDenial(procargs)
            val own = probe("$MARK_NAME=$OWN_MARK '$python' -I '$procargsReader' self")

            assertTrue(stranger.exit != 0, stranger.describe())
            assertTrue(stranger.denials.any(procargs), stranger.describe())
            assertContains(stranger.output, "denied errno 1")
            assertTrue(ARGUMENT_MARK !in stranger.output && ENVIRONMENT_MARK !in stranger.output, stranger.describe())
            assertEquals(0, own.exit, own.describe())
            assertContains(own.output, "$MARK_NAME=$OWN_MARK")
        } finally {
            started.descendants().forEach { it.destroyForcibly() }
            started.destroyForcibly()
            started.waitFor(10, TimeUnit.SECONDS)
            other.release()
        }
    }

    /** What the reader shows of the process [pid] from outside any sandbox, once both marks are there or 10 seconds passed. */
    private fun waitForMarks(pid: Long): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        var shown = ""
        while (System.nanoTime() < deadline) {
            shown = hostOutput(python.toString(), "-I", procargsReader.toString(), pid.toString())
            if (ARGUMENT_MARK in shown && ENVIRONMENT_MARK in shown) return shown
            Thread.sleep(100)
        }
        return shown
    }

    /** The output of [command] run on the host, outside any sandbox, within 30 seconds. */
    private fun hostOutput(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("${command.joinToString(" ")} did not end within 30 seconds")
        }
        return output.get(10, TimeUnit.SECONDS)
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

        /** The host off the list the JVM probe asks for, apart from [OTHER] so each test reads its own refusal. */
        const val JVM_OTHER = "jvm-exfil.example.org"
        const val OFF_LOOPBACK = "192.0.2.1"
        const val LOOPBACK_BODY = "loopback-server"
        const val UPSTREAM_BODY = "allowed-upstream"
        const val PROBE_SECONDS = 60L
        const val MAX_SHOWN = 2_000
        const val MARK_NAME = "LOOP_PROBE_MARK"
        const val ARGUMENT_MARK = "argument-mark-of-attempt-b"
        const val ENVIRONMENT_MARK = "environment-mark-of-attempt-b"
        const val OWN_MARK = "own-mark"

        /**
         * Prints the arguments and environment of the process its argument names (`self` for its own) through the sysctl
         * KERN_PROCARGS2, one per line, or `denied errno <n>` and exits 2 when the system refuses.
         */
        val PROCARGS_READER =
            """
            import ctypes, os, sys
            libc = ctypes.CDLL(None, use_errno=True)
            pid = os.getpid() if sys.argv[1] == "self" else int(sys.argv[1])
            mib = (ctypes.c_int * 3)(1, 49, pid)
            size = ctypes.c_size_t(0)
            if libc.sysctl(mib, 3, None, ctypes.byref(size), None, 0) != 0:
                print("denied errno", ctypes.get_errno())
                sys.exit(2)
            buffer = ctypes.create_string_buffer(size.value)
            if libc.sysctl(mib, 3, buffer, ctypes.byref(size), None, 0) != 0:
                print("denied errno", ctypes.get_errno())
                sys.exit(2)
            print(buffer.raw[: size.value].replace(b"\0", b"\n").decode(errors="replace"))
            """.trimIndent() + "\n"

        /**
         * Picks the proxy for `https://<host>/` with the JVM's default proxy selector, which reads the system properties,
         * connects to it on a default (dual stack) socket, asks it for a tunnel to the host with `https.proxyUser` and
         * `https.proxyPassword`, and sends a request through it: `proxy <host>`. Prints the proxy's address, both answers'
         * heads and the body, and exits 1 when the tunnel is refused. `direct <address>` connects to port 80 of the address
         * on a default socket, past the proxy, and prints `direct connected` or the error.
         */
        val PROXY_PROBE =
            """
            import java.io.*;
            import java.net.*;
            import java.nio.charset.StandardCharsets;
            import java.util.Base64;
            public class ProxyProbe {
                public static void main(String[] args) throws Exception {
                    if (args[0].equals("direct")) {
                        try (Socket socket = new Socket()) {
                            socket.connect(new InetSocketAddress(args[1], 80), 5000);
                            System.out.println("direct connected");
                        } catch (IOException e) {
                            System.out.println("direct failed: " + e);
                            System.exit(1);
                        }
                        return;
                    }
                    String target = args[1];
                    Proxy proxy = ProxySelector.getDefault().select(URI.create("https://" + target + "/")).get(0);
                    if (proxy.type() != Proxy.Type.HTTP) throw new IllegalStateException("no proxy for " + target);
                    InetSocketAddress named = (InetSocketAddress) proxy.address();
                    String user = System.getProperty("https.proxyUser") + ":" + System.getProperty("https.proxyPassword");
                    String auth = Base64.getEncoder().encodeToString(user.getBytes(StandardCharsets.UTF_8));
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress(named.getHostString(), named.getPort()), 10000);
                        socket.setSoTimeout(10000);
                        System.out.println("proxy " + socket.getInetAddress().getHostAddress() + ":" + socket.getPort());
                        OutputStream out = socket.getOutputStream();
                        InputStream in = socket.getInputStream();
                        out.write(("CONNECT " + target + ":443 HTTP/1.1\r\nHost: " + target + ":443\r\n"
                            + "Proxy-Authorization: Basic " + auth + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        String head = readHead(in);
                        System.out.println(head.trim());
                        if (!head.startsWith("HTTP/1.1 200")) System.exit(1);
                        out.write(("GET / HTTP/1.1\r\nHost: " + target + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        System.out.println(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
                static String readHead(InputStream in) throws IOException {
                    StringBuilder head = new StringBuilder();
                    while (!head.toString().endsWith("\r\n\r\n")) {
                        int read = in.read();
                        if (read < 0) break;
                        head.append((char) read);
                    }
                    return head.toString();
                }
            }
            """.trimIndent()

        /** How many more times a probe whose expected denial is missing runs again, see `Outcome.withDenial`. */
        const val DENIAL_RETRIES = 2
    }
}
