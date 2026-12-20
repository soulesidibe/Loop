package loop.core.sandbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Loop-551: the JVM options of Gradle for the attempt's proxy. */
class NetworkProxyEnvTest {
    @Test
    fun `with a secret, Basic auth is turned back on for HTTPS tunnels, so the wrapper's HttpURLConnection answers the 407`() {
        val options = NetworkProxyEnv.gradleOptions(41234, "s3cr3t")

        assertEquals(1, options.count { it.startsWith("-Djdk.http.auth.tunneling.disabledSchemes") }, "$options")
        assertTrue("-Djdk.http.auth.tunneling.disabledSchemes=" in options, "$options")
        assertTrue("-Dhttps.proxyPassword=s3cr3t" in options && "-Dhttp.proxyPassword=s3cr3t" in options, "$options")
    }

    @Test
    fun `without a secret no auth option is set`() {
        val options = NetworkProxyEnv.gradleOptions(41234, null)

        assertFalse(options.any { it.startsWith("-Djdk.http.auth") || "proxyPassword" in it }, "$options")
    }
}
