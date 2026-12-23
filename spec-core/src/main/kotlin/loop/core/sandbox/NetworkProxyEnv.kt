package loop.core.sandbox

/**
 * How an attempt's processes learn of its network proxy (m5-33): the environment [of] the proxy's address and secret,
 * which `loop run` adds to the agent's environment with the broker's and to every check's. Every name holds the same
 * URL, `http://loop:<secret>@127.0.0.1:<port>`: [PROXY] is Loop's own name for it, which the agent's and the checks'
 * profiles read ([port]) as they read the broker socket, and the rest are the names the tools read: `HTTPS_PROXY` and
 * `HTTP_PROXY`, read by git, SwiftPM, `xcodebuild`, Claude Code, Codex and `agy` (m5-05, finding 4), the lower case
 * `https_proxy` and `http_proxy`, since curl reads only the lower case `http_proxy` for an `http://` address, and
 * `NO_PROXY` and `no_proxy` for the loopback interface, where the build's own servers listen and which every profile
 * reaches directly. The secret, a new one for each attempt, is what the proxy asks of each request as its
 * `Proxy-Authorization` (review round 1 of #277): the loopback interface is shared by every sandbox of the machine, so a
 * process of another attempt that finds the port still cannot use this attempt's allow list. The JVM reads none of the
 * variables: Gradle gets the proxy as system properties in `GRADLE_OPTS` ([jvmOptions], added by
 * [Profiles.environment]), never through `JAVA_TOOL_OPTIONS`, which makes every JVM print `Picked up JAVA_TOOL_OPTIONS`
 * on its standard error.
 */
object NetworkProxyEnv {
    /** Loop's own name for the proxy's URL. */
    const val PROXY = "LOOP_NETWORK_PROXY"

    /** The label of the secret for the redactor: no variable holds it alone. */
    const val SECRET_LABEL = "LOOP_NETWORK_PROXY_SECRET"

    /** The user name of the proxy's `Proxy-Authorization`, its password the secret. */
    const val USER = "loop"

    /** The proxy variables the tools read, beside [PROXY]. */
    val PROXY_NAMES: List<String> = listOf("HTTPS_PROXY", "HTTP_PROXY", "https_proxy", "http_proxy")

    /** The variables that keep the loopback interface off the proxy. */
    val NO_PROXY_NAMES: List<String> = listOf("NO_PROXY", "no_proxy")

    /** The hosts of [NO_PROXY_NAMES]: the loopback interface, by name and by address. */
    const val NO_PROXY = "localhost,127.0.0.1,::1"

    private const val SCHEME = "http://"

    /** The URL of the proxy at [address], `127.0.0.1:<port>`, with [secret]. */
    fun url(
        address: String,
        secret: String,
    ): String = "$SCHEME$USER:$secret@$address"

    /** The environment that sends a process's connections through the proxy at [address] with [secret]. */
    fun of(
        address: String,
        secret: String,
    ): Map<String, String> {
        val url = url(address, secret)
        return mapOf(PROXY to url) + PROXY_NAMES.associateWith { url } + NO_PROXY_NAMES.associateWith { NO_PROXY }
    }

    /** The port of the proxy [env] names under [PROXY], null when it names none. */
    fun port(env: Map<String, String>): Int? =
        env[PROXY]
            ?.substringAfterLast('@')
            ?.substringAfterLast(':')
            ?.toIntOrNull()
            ?.takeIf { it in 1..MAX_PORT }

    /** The secret of the proxy [env] names under [PROXY], null when it names none. */
    fun secret(env: Map<String, String>): String? =
        env[PROXY]
            ?.takeIf { it.startsWith("$SCHEME$USER:") && '@' in it }
            ?.removePrefix("$SCHEME$USER:")
            ?.substringBefore('@')
            ?.takeIf { it.isNotEmpty() }

    /**
     * The JVM system properties that send the connections of a build tool through the proxy at [port] with [secret], for
     * Maven ([MavenEnv]) and for Gradle's client and daemon. In `GRADLE_OPTS`, the client's JVM gets them, and Gradle copies the client's system
     * properties into the daemon for each build, a daemon started earlier included (checked with Gradle 9.7 on
     * 2026-12-05), so neither `org.gradle.jvmargs`, which would replace a project's own, nor a `gradle.properties` in a
     * Gradle user home of the attempt is needed. Gradle's own HTTP client answers the proxy's `407` with `proxyUser` and
     * `proxyPassword`, but that is for dependencies only: the wrapper downloads with `HttpURLConnection`, for which the
     * JDK turns Basic auth off on an HTTPS tunnel by default, so with a secret `jdk.http.auth.tunneling.disabledSchemes`
     * is set empty too (Loop-551). The JVM keeps the loopback interface off the proxy by default (`http.nonProxyHosts`).
     * The host is ::1, where the proxy listens too, never 127.0.0.1 (Loop-550): the JVM opens dual stack sockets, so it
     * connects to 127.0.0.1 as the IPv4 mapped ::ffff:127.0.0.1, which the profiles' `localhost` rule does not match on
     * macOS 26. Gradle's daemon is bound to ::1 for the same reason.
     */
    fun jvmOptions(
        port: Int,
        secret: String?,
    ): List<String> {
        val host = NetworkProxy.IPV6_LOOPBACK_HOST
        return listOf("https", "http").flatMap { scheme ->
            listOf("-D$scheme.proxyHost=$host", "-D$scheme.proxyPort=$port") +
                (secret?.let { listOf("-D$scheme.proxyUser=$USER", "-D$scheme.proxyPassword=$it") }.orEmpty())
        } + listOfNotNull(secret?.let { "-D$TUNNELING_DISABLED_SCHEMES=" })
    }

    private const val MAX_PORT = 65535

    /** The JDK's list of the auth schemes turned off for HTTPS tunnels, `Basic` by default. */
    private const val TUNNELING_DISABLED_SCHEMES = "jdk.http.auth.tunneling.disabledSchemes"
}
