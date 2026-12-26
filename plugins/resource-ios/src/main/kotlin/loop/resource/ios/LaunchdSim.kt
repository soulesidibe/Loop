package loop.resource.ios

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** Finds `launchd_sim`, the first process of a booted simulator, whose profile every process of the simulator inherits. */
internal object LaunchdSim {
    private const val PS_TIMEOUT_SECONDS = 5L
    private const val NAME = "launchd_sim"

    /** The `launchd_sim` processes of the simulator [udid] this user runs: one when it is booted, none when it is not. */
    fun running(udid: String): List<ProcessHandle> {
        // `-x` with no `-a` lists only this user's processes. ProcessHandle.allProcesses takes many seconds to read them.
        val command = listOf("/bin/ps", "-xww", "-o", "pid=,command=")
        // To a file, for a read of its pipe would wait for a hanging ps with no limit.
        val listed = Files.createTempFile("loop-ps-", ".txt")
        try {
            val ps = ProcessBuilder(command).redirectOutput(listed.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                val ended = ps.waitFor(PS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                if (!ended || ps.exitValue() != 0) throw IOException("ps could not list the processes")
            } finally {
                ps.destroyForcibly()
            }
            // Leniently decoded: another process may have arguments that are not UTF-8.
            return pids(String(Files.readAllBytes(listed)), udid).mapNotNull { ProcessHandle.of(it).orElse(null) }
        } finally {
            Files.deleteIfExists(listed)
        }
    }

    /** The pids of the `launchd_sim` lines of [ps], each a pid and a command, whose boot file is that of [udid]. */
    fun pids(
        ps: String,
        udid: String,
    ): List<Long> =
        // Plain searches: agent code chooses the arguments of its processes, and a pattern can take minutes on a long line.
        ps.lines().map { it.trim() }.mapNotNull { line ->
            val command = line.substringAfter(' ').trimStart()
            // The path of the program can hold a space, as that of a runtime such as `iOS 26.5.simruntime` does.
            val program = command.substringBefore(" /")
            line.substringBefore(' ').toLongOrNull()?.takeIf {
                (program == NAME || (program.startsWith("/") && program.endsWith("/$NAME"))) &&
                    command.endsWith("/Devices/$udid/data/var/run/launchd_bootstrap.plist")
            }
        }
}
