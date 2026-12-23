package loop.core.sandbox

import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a sandboxed process gets for Maven, through [Profiles.environment]. */
class MavenEnvTest {
    @TempDir
    lateinit var root: Path

    private val temp: Path by lazy { root.resolve("temp").createDirectories() }
    private val workspace: Path by lazy { root.resolve("workspaces/Loop-1").createDirectories() }
    private val proxy = NetworkProxyEnv.of("127.0.0.1:41234", "s3cr3t")
    private val jvm =
        "-Daether.remoteRepositoryFilter.prefixes.resolvePrefixFiles=false " +
            NetworkProxyEnv.jvmOptions(41234, "s3cr3t").joinToString(" ")

    private fun environment(
        env: Map<String, String> = emptyMap(),
        vararg sandboxEnv: Pair<String, String>,
    ) = Profiles.environment(SandboxConfig("seatbelt", env = mapOf(*sandboxEnv)), env, workspace, temp)

    @Test
    fun `a MAVEN_USER_HOME of sandbox env holds the local repository too, with a proxy or none`() {
        assertEquals("-Dmaven.repo.local=/Users/me/.m2-loop/repository", environment(emptyMap(), HOME)["MAVEN_OPTS"])
        assertEquals("-Dmaven.repo.local=/Users/me/.m2-loop/repository $jvm", environment(proxy, HOME)["MAVEN_OPTS"])
    }

    @Test
    fun `a repository the workflow names, a relative Maven folder and one with a space are left alone`() {
        assertEquals(
            "-Xmx1g -Dmaven.repo.local=/opt/m2",
            environment(emptyMap(), HOME, "MAVEN_OPTS" to "-Xmx1g -Dmaven.repo.local=/opt/m2")["MAVEN_OPTS"],
        )
        assertEquals(
            "-Xmx1g -Dmaven.repo.local=/Users/me/.m2-loop/repository",
            environment(emptyMap(), HOME, "MAVEN_OPTS" to "-Xmx1g")["MAVEN_OPTS"],
        )
        assertFalse("MAVEN_OPTS" in environment(emptyMap(), "MAVEN_USER_HOME" to ".m2"))
        // The mvn script splits MAVEN_OPTS at each space and knows no quotes.
        assertFalse("MAVEN_OPTS" in environment(emptyMap(), "MAVEN_USER_HOME" to "/Users/my name/.m2-loop"))
    }

    @Test
    fun `with the attempt's proxy, Maven gets it in a settings file that holds no secret`() {
        val env = environment(proxy, HOME)

        val file = settings()
        assertEquals("-gs $file", env["MAVEN_ARGS"])
        assertEquals("-gs $file", env["MAVEN_CONFIG"], "the wrapper of an older project reads this one")
        val text = file.readText()
        assertFalse("s3cr3t" in text, text)
        val xml =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(file.toFile())
                .documentElement
        val proxies = xml.getElementsByTagName("proxy").let { list -> (0 until list.length).map { list.item(it) as Element } }
        assertEquals(listOf("https", "http"), proxies.map { it.child("protocol") })
        proxies.forEach {
            assertEquals("::1", it.child("host"))
            assertEquals("41234", it.child("port"))
            assertEquals("loop", it.child("username"))
            // Maven fills it in from the system property in MAVEN_OPTS.
            assertEquals("\${https.proxyPassword}", it.child("password"))
        }
        // The file takes the place of Maven's own global settings, whose one entry blocks http repositories.
        assertEquals("true", (xml.getElementsByTagName("mirror").item(0) as Element).child("blocked"))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertFalse("JAVA_TOOL_OPTIONS" in env)
    }

    @Test
    fun `the arguments that are there stay, after Loop's, since Maven takes the first settings file it reads`() {
        val env = environment(proxy + ("MAVEN_CONFIG" to "-gs /Users/me/own.xml"), HOME, "MAVEN_ARGS" to "-T 2 -gs own.xml")

        val file = settings()
        assertEquals("-gs $file -T 2 -gs own.xml", env["MAVEN_ARGS"])
        assertEquals("-gs $file -gs /Users/me/own.xml", env["MAVEN_CONFIG"])
    }

    @Test
    fun `a repository of the host's own MAVEN_OPTS does not win, since the sandbox closes its folder`() {
        val host = mapOf("MAVEN_OPTS" to "-Xmx1g -Dmaven.repo.local=/Users/me/.m2/repository")

        // The JVM takes the last value of a property.
        assertEquals("${host["MAVEN_OPTS"]} -Dmaven.repo.local=/Users/me/.m2-loop/repository", environment(host, HOME)["MAVEN_OPTS"])
    }

    @Test
    fun `a temporary folder with a space gets no settings file, since mvn would split its path`() {
        val spaced = root.resolve("my temp").createDirectories()

        val env = Profiles.environment(SandboxConfig("seatbelt", env = mapOf(HOME)), proxy, workspace, spaced)

        assertFalse("MAVEN_ARGS" in env || "MAVEN_CONFIG" in env, "$env")
        assertEquals("-Dmaven.repo.local=/Users/me/.m2-loop/repository $jvm", env["MAVEN_OPTS"])
        assertEquals(emptyList(), spaced.listDirectoryEntries())
    }

    @Test
    fun `a MAVEN_OPTS alone in sandbox env gets the proxy too`() {
        val env = environment(proxy, "MAVEN_OPTS" to "-Dmaven.repo.local=/opt/m2")

        assertEquals("-Dmaven.repo.local=/opt/m2 $jvm", env["MAVEN_OPTS"])
        assertEquals("-gs ${settings()}", env["MAVEN_ARGS"])
    }

    @Test
    fun `with no proxy there is no settings file, and with no Maven variable in sandbox env nothing for Maven`() {
        val offline = environment(emptyMap(), HOME)
        val other = environment(proxy + ("MAVEN_OPTS" to "-Xmx1g"))

        assertFalse("MAVEN_ARGS" in offline || "MAVEN_CONFIG" in offline, "$offline")
        assertEquals("-Xmx1g", other["MAVEN_OPTS"], "the host's own, unchanged")
        assertFalse("MAVEN_ARGS" in other || "MAVEN_CONFIG" in other, "$other")
        assertEquals(emptyList(), temp.listDirectoryEntries())
    }

    @Test
    fun `each process gets a settings file of its own, never through a link the last one left`() {
        val first = environment(proxy, HOME)["MAVEN_ARGS"]
        val second = environment(proxy, HOME)["MAVEN_ARGS"]
        assertTrue(first != second, "$first")

        val elsewhere = root.resolve("elsewhere").createDirectories()
        val linked = Files.createSymbolicLink(root.resolve("linked"), elsewhere)
        assertFailsWith<IllegalStateException> {
            Profiles.environment(SandboxConfig("seatbelt", env = mapOf(HOME)), proxy, workspace, linked)
        }
        assertEquals(emptyList(), elsewhere.listDirectoryEntries())
    }

    private fun settings(): Path = temp.listDirectoryEntries().single()

    private fun Element.child(name: String): String = getElementsByTagName(name).item(0).textContent

    private companion object {
        val HOME = "MAVEN_USER_HOME" to "/Users/me/.m2-loop"
    }
}
