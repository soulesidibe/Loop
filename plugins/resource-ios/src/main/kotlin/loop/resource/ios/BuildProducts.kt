package loop.resource.ios

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.name
import kotlin.io.path.setPosixFilePermissions
import kotlin.time.Duration

/**
 * Takes files out of [folder], the products of a build, and deletes some there. The agent can still write this folder during
 * its turn and turn any folder on the way into a link, after any check of Loop's. So `cp` and `rm` run in a sandbox of
 * their own that opens and deletes files only below [folder] itself, whatever a link says by then.
 */
internal class BuildProducts(
    private val folder: Path,
    private val sandboxExec: Path,
    private val timeout: () -> Duration,
) {
    /**
     * Copies [sources], files and folders below [folder], into [target], a folder of Loop. A link below a source is copied as a
     * link. Fails on a source that became a link itself, and on a pipe or a device, which would block its next reader.
     */
    fun copy(
        sources: List<Path>,
        target: Path,
    ) {
        target.createDirectories()
        val real = target.toRealPath()
        for (some in sources.chunked(MAX_ARGUMENTS)) {
            // With no attribute but the mode: an access list or a flag of the agent could keep Loop from deleting the copy.
            confined(listOf("/bin/cp", "-RPX") + some.map(Path::toString) + "$real", writable = real, "copy the products of the build")
        }
        // The steps after the copy skip links, so nothing would audit or confine what such a one leads to.
        sources.firstOrNull { Files.isSymbolicLink(real.resolve(it.name)) }?.let { throw IOException("${it.name} is a link") }
        requirePlain(real)
    }

    /** Deletes the files [files] of [folder]. */
    fun delete(files: List<Path>) {
        for (some in files.chunked(MAX_ARGUMENTS)) {
            confined(listOf("/bin/rm", "-f") + some.map(Path::toString), writable = folder, "delete the products of an earlier build")
        }
    }

    private fun confined(
        command: List<String>,
        writable: Path,
        purpose: String,
    ) {
        val argv = listOf("$sandboxExec", "-D", "FROM=$folder", "-D", "TO=$writable", "-p", PROFILE) + command
        val ended = HostCommand.run(argv, timeout = timeout())
        if (ended.exitCode != 0) {
            throw IOException("cannot $purpose: ${ended.reason.lineSequence().first().ifEmpty { "exit code ${ended.exitCode}" }}")
        }
    }

    /** Also makes each folder below [root] writable, since `cp` keeps the modes and Loop deletes the copy. */
    private fun requirePlain(root: Path) {
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    dir.setPosixFilePermissions(dir.getPosixFilePermissions() + OWNER)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (attrs.isOther) throw IOException("the products of the build hold ${file.name}, which is no file, folder or link")
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    companion object {
        val SANDBOX_EXEC: Path = Path.of("/usr/bin/sandbox-exec")

        /** The most files of one command, far below the length limit of its arguments. */
        private const val MAX_ARGUMENTS = 100

        private val OWNER = PosixFilePermissions.fromString("rwx------")

        /** The kernel checks the place that a path leads to, so no link gets past these rules. */
        private val PROFILE =
            """
            (version 1)
            (allow default)
            (deny network*)
            (deny process-exec*)
            (allow process-exec* (literal "/bin/cp") (literal "/bin/rm"))
            (deny file-read*)
            (allow file-read-metadata)
            (allow file-read*
              (literal "/") (literal "/bin/cp") (literal "/bin/rm") (literal "/dev/null")
              (subpath "/usr/lib") (subpath "/usr/share") (subpath "/System")
              (subpath (param "FROM")) (subpath (param "TO")))
            (deny file-write*)
            (allow file-write* (literal "/dev/null") (subpath (param "TO")))
            """.trimIndent()
    }
}
