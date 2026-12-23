package loop.core.sandbox

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * The variables that make Maven work in a sandbox, for a workflow whose `sandbox.env` names Maven's: [USER_HOME], the
 * folder of the Maven wrapper's downloads, or [OPTS].
 *
 * - **The local repository** goes in the folder of [USER_HOME], since the default one, in the home folder, is closed. Maven
 *   has no variable for it, only a system property, whose whole path a workflow would have to spell out.
 * - **The proxy** of the attempt goes in a settings file. Maven 3.9 takes the address of a proxy from the JVM's system
 *   properties but never its password (seen in its resolver 1.9.27), so it cannot answer the proxy's `407`. The file has the
 *   address and the name of the property that holds the password, never the password. The properties are there all the same,
 *   for the wrapper's download and the plugins that use the JDK's client.
 *
 * The file is given as the global settings (`-gs`), so a settings file that the project names with `-s` still counts. `mvn`
 * reads [ARGS] since Maven 3.9, and the wrapper with a jar reads [CONFIG], whatever its Maven. An older `mvn` reads neither.
 * Maven takes the first `-gs` it reads, so Loop's goes before the arguments that are there.
 */
internal object MavenEnv {
    private const val USER_HOME = "MAVEN_USER_HOME"
    private const val OPTS = "MAVEN_OPTS"
    private const val ARGS = "MAVEN_ARGS"
    private const val CONFIG = "MAVEN_CONFIG"

    /**
     * Maven 4 asks each repository that a plugin's own POM names for the list of what it holds, the snapshot repositories of
     * other projects included. The proxy refuses those hosts, and the audit counts each refusal. This turns the lists off.
     */
    private const val NO_PREFIX_FILES = "-Daether.remoteRepositoryFilter.prefixes.resolvePrefixFiles=false"
    private const val REPOSITORY = "-Dmaven.repo.local="
    private val NEW_FILE = setOf<OpenOption>(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    private val OWNER_ONLY = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))

    /**
     * What to add to [given], the environment of a process with the variables [named] by `sandbox.env` in it. With a proxy in
     * [given], this makes a new settings file in [temp], the temporary folder of the process, unless `mvn` would split the
     * path of [temp] at a space.
     */
    fun of(
        named: Set<String>,
        given: Map<String, String>,
        temp: Path,
    ): Map<String, String> {
        if (USER_HOME !in named && OPTS !in named) return emptyMap()
        val port = NetworkProxyEnv.port(given)
        val secret = NetworkProxyEnv.secret(given)
        // Only a repository the workflow names wins: one in the host's own MAVEN_OPTS is in a folder the sandbox closes.
        val chosen = OPTS in named && REPOSITORY in given[OPTS].orEmpty()
        val repository = given[USER_HOME]?.takeIf { USER_HOME in named && !chosen }?.let(::repository)
        val proxy = port?.let { listOf(NO_PREFIX_FILES) + NetworkProxyEnv.jvmOptions(it, secret) }.orEmpty()
        val opts = listOfNotNull(repository) + proxy
        val added = if (opts.isEmpty()) emptyMap() else mapOf(OPTS to words(given[OPTS], opts.joinToString(" ")))
        if (port == null || "$temp".any(Char::isWhitespace)) return added
        val settings = "-gs ${settingsFile(temp, settings(port, secret != null))}"
        return added + listOf(ARGS, CONFIG).associateWith { words(settings, given[it]) }
    }

    /** The option for the repository in [userHome], or null for a relative folder or one that `mvn` would split at a space. */
    private fun repository(userHome: String): String? =
        "$REPOSITORY$userHome/repository".takeIf { userHome.startsWith("/") && userHome.none(Char::isWhitespace) }

    private fun words(vararg parts: String?): String = parts.mapNotNull { it?.trim() }.filter { it.isNotEmpty() }.joinToString(" ")

    /**
     * A new file in [temp] with [text], readable by its owner only. An earlier process of the attempt may have written in
     * [temp] and may still run, and Loop writes outside the sandbox. So the name is new each time, the file is made and
     * written through one open that follows no link, and a link in place of [temp] is refused.
     */
    private fun settingsFile(
        temp: Path,
        text: String,
    ): Path {
        check(!Files.isSymbolicLink(temp)) { "the temporary folder $temp is a link, so Loop writes no Maven settings there" }
        val file = temp.resolve("loop-maven-${UUID.randomUUID()}.xml")
        Files.newByteChannel(file, NEW_FILE, OWNER_ONLY).use { channel ->
            val bytes = ByteBuffer.wrap(text.toByteArray())
            while (bytes.hasRemaining()) channel.write(bytes)
        }
        return file
    }

    private fun settings(
        port: Int,
        secret: Boolean,
    ): String {
        val user = "<username>${NetworkProxyEnv.USER}</username><password>\${https.proxyPassword}</password>"
        val proxies =
            listOf("https", "http").joinToString("\n") { scheme ->
                "    <proxy><id>loop-$scheme</id><active>true</active><protocol>$scheme</protocol>" +
                    "<host>${NetworkProxy.IPV6_LOOPBACK_HOST}</host><port>$port</port>${if (secret) user else ""}" +
                    "<nonProxyHosts>localhost|127.0.0.1|::1</nonProxyHosts></proxy>"
            }
        // The mirror is the one entry of Maven's own global settings, which this file replaces.
        return """
            |<settings>
            |  <proxies>
            |$proxies
            |  </proxies>
            |  <mirrors>
            |    <mirror><id>maven-default-http-blocker</id><mirrorOf>external:http:*</mirrorOf><name>Blocks http repositories.</name><url>http://0.0.0.0/</url><blocked>true</blocked></mirror>
            |  </mirrors>
            |</settings>
            |
            """.trimMargin()
    }
}
