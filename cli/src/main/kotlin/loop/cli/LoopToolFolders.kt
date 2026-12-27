package loop.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * The folders an agent reads to start Loop's own launcher, for `loop tool mcp` and the `loop tool` commands: the install
 * the launcher sits in and the Java Loop runs on, by their real paths. Only those in the home folder or in `LOOP_HOME`,
 * which the agent's profile closes; the rest of the disk is readable already.
 *
 * A folder that is not what it should be is left out, so an odd launcher or Java never opens more of the home than Loop
 * itself: an install holds `lib/cli.jar` and nothing but the launcher in `bin`, so a shared folder such as `~/.local` is
 * none, a Java holds `bin/java` and `lib/modules`, and neither holds the home folder or `LOOP_HOME`. `loop doctor` then
 * says that agents cannot start `loop`.
 */
internal fun loopToolFolders(host: Host): List<Path> {
    val home = realOf(host.home)
    val loopHome = realOf(host.loopHome)
    val install =
        host
            .launcher()
            .getOrNull()
            ?.let { realOf(it).parent?.parent }
            ?.takeIf(::isInstall)
    val java = realOf(host.javaHome).takeIf(::isJava)
    return listOfNotNull(install, java)
        .distinct()
        .filter { it.startsWith(home) || it.startsWith(loopHome) }
        .filterNot { home.startsWith(it) || loopHome.startsWith(it) }
}

private fun isInstall(folder: Path): Boolean = folder.resolve("lib/cli.jar").isRegularFile() && holdsOnlyLauncher(folder.resolve("bin"))

private fun holdsOnlyLauncher(bin: Path): Boolean =
    runCatching { Files.newDirectoryStream(bin).use { entries -> entries.all { it.name in LAUNCHERS || it.name.startsWith(".") } } }
        .getOrDefault(false)

private fun isJava(folder: Path): Boolean = folder.resolve("bin/java").isExecutable() && folder.resolve("lib/modules").exists()

private val LAUNCHERS = setOf("loop", "loop.bat")
