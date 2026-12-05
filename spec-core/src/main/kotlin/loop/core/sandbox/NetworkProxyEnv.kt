package loop.core.sandbox

/**
 * How an attempt's processes learn of its network proxy (m5-33): the environment [of] the proxy's address, which `loop
 * run` adds to the agent's environment with the broker's and to every check's. [PROXY] is Loop's own name for it, which
 * the agent's and the checks' profiles read ([port]) as they read the broker socket, and the rest are the names the
 * tools read: `HTTPS_PROXY` and `HTTP_PROXY`, read by git, SwiftPM, `xcodebuild`, Claude Code, Codex and `agy` (m5-05,
 * finding 4), the lower case `https_proxy` and `http_proxy`, since curl reads only the lower case `http_proxy` for an
 * `http://` address, and `NO_PROXY` and `no_proxy` for the loopback interface, where the build's own servers listen and
 * which every profile reaches directly. The JVM reads none of them: Gradle gets the proxy as system properties in
 * `GRADLE_OPTS` ([gradleOptions], added by [Profiles.environment]), never through `JAVA_TOOL_OPTIONS`, which makes every
 * JVM print `Picked up JAVA_TOOL_OPTIONS` on its standard error.
 */
object NetworkProxyEnv {
    /** Loop's own name for the proxy's address, `127.0.0.1:<port>`. */
    const val PROXY = "LOOP_NETWORK_PROXY"

    /** The proxy variables the tools read, beside [PROXY]. */
    val PROXY_NAMES: List<String> = listOf("HTTPS_PROXY", "HTTP_PROXY", "https_proxy", "http_proxy")

    /** The variables that keep the loopback interface off the proxy. */
    val NO_PROXY_NAMES: List<String> = listOf("NO_PROXY", "no_proxy")

    /** The hosts of [NO_PROXY_NAMES]: the loopback interface, by name and by address. */
    const val NO_PROXY = "localhost,127.0.0.1,::1"

    /** The environment that sends a process's connections through the proxy at [address], `127.0.0.1:<port>`. */
    fun of(address: String): Map<String, String> =
        mapOf(PROXY to address) +
            PROXY_NAMES.associateWith { "http://$address" } +
            NO_PROXY_NAMES.associateWith { NO_PROXY }

    /** The port of the proxy [env] names under [PROXY], null when it names none. */
    fun port(env: Map<String, String>): Int? =
        env[PROXY]
            ?.substringAfterLast(':')
            ?.toIntOrNull()
            ?.takeIf { it in 1..MAX_PORT }

    /**
     * The JVM system properties that send Gradle's connections, its client's and its daemon's, through the proxy at
     * [port]. In `GRADLE_OPTS`, the client's JVM gets them, and Gradle copies the client's system properties into the
     * daemon for each build, a daemon started earlier included (checked with Gradle 9.7 on 2026-12-05), so neither
     * `org.gradle.jvmargs`, which would replace a project's own, nor a `gradle.properties` in a Gradle user home of the
     * attempt is needed. The JVM keeps the loopback interface off the proxy by default (`http.nonProxyHosts`).
     */
    fun gradleOptions(port: Int): List<String> {
        val host = NetworkProxy.LOOPBACK.hostAddress
        return listOf("https", "http").flatMap { scheme -> listOf("-D$scheme.proxyHost=$host", "-D$scheme.proxyPort=$port") }
    }

    private const val MAX_PORT = 65535
}
