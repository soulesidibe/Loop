package loop.cli

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * Gives this file [mode], so a test can start it at once. Linux refuses to start a file with "Text file busy" while a
 * process has it open for writing, and a process that another test starts at the same moment can still hold the handle this
 * JVM wrote it with. So `cp` writes a new file that replaces this one, and this JVM never has the new file open.
 */
internal fun Path.makeExecutable(mode: String = "rwxr-xr-x") {
    require(isRegularFile()) { "$this is not a file" }
    val copy = resolveSibling(".$name.copy")
    val cp = ProcessBuilder("cp", toString(), copy.toString()).redirectErrorStream(true).start()
    val output = cp.inputStream.bufferedReader().readText()
    check(cp.waitFor(20, TimeUnit.SECONDS) && cp.exitValue() == 0) { "cp of $this failed: $output" }
    Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString(mode))
    Files.move(copy, this, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
