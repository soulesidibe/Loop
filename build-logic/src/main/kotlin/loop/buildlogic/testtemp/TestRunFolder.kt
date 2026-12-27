package loop.buildlogic.testtemp

import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap

/**
 * The temporary folder of one test run: every test JVM of the build, and what it starts, makes its files in [path], and
 * [close] deletes it whole. Free of the Gradle API, like [loop.buildlogic.version.GitVersion]: the cli test source set
 * compiles this folder too, so `TestRunFolderTest` checks it without a Gradle build.
 *
 * A build that is killed never closes it, so each run has a record, a file that holds the folder's path and that the run
 * keeps locked. The system drops the lock when the process ends, however it ends, so the next [open] knows the folders
 * nobody uses any more and deletes them. A record only names a folder: one that is not directly in the run's own base, or
 * whose name is not one [open] gives, is never deleted. Its lines are the folder, the folder of the records, so the copy a
 * copied checkout has deletes nothing, and the folder's key, which a later folder with the same name does not have.
 */
class TestRunFolder private constructor(
    val path: Path,
    private val record: Path,
    private val channel: FileChannel,
) : AutoCloseable {
    /** Deletes the folder and its record. What stays is left to the next [open], with its record, and thrown. */
    override fun close() {
        try {
            deleteTree(path)
            Files.deleteIfExists(record)
        } finally {
            // The lock goes with the channel.
            channel.close()
            held.remove(record)
        }
    }

    companion object {
        private const val PREFIX = "lt-"

        /** The name of a folder: short, for the socket paths of the tests, and never `loop*`, which Loop's sandbox denies. */
        private val NAME = Regex("$PREFIX[a-z0-9]{4}")
        private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"
        private const val RECORD_SUFFIX = ".run"
        private const val ATTEMPTS = 100
        private const val DELETE_TRIES = 5
        private const val DELETE_WAIT_MS = 200L

        /**
         * The records this JVM holds. Closing any channel of a file drops the locks its process has on it (POSIX), so the
         * sweep must not even open one of these.
         */
        private val held: MutableSet<Path> = ConcurrentHashMap.newKeySet()

        /**
         * The folder a run makes its own in: `/tmp` when a folder can be made there, else [tmpDir], the `TMPDIR` of the
         * build, else the JVM's. Not the user temporary folder of macOS: the paths of the sockets the tests bind would be
         * too long there, and Loop's sandbox lets an agent write all of it but the `loop*` entries directly in it, so a
         * test that makes a sandbox refuses a profile file in a folder of it. Inside Loop's own sandbox `/tmp` is closed,
         * and `TMPDIR` is the folder of the check.
         */
        fun base(
            tmpDir: String?,
            shared: Path = Path.of("/tmp"),
        ): Path {
            val own = tmpDir?.takeIf { it.isNotBlank() }?.let(Path::of)?.takeIf(Files::isDirectory)
            return try {
                Files.delete(Files.createTempDirectory(shared, PREFIX))
                shared
            } catch (e: IOException) {
                own ?: Path.of(System.getProperty("java.io.tmpdir"))
            }
        }

        /** Deletes what the runs before left, then makes a folder in [base] with its record in [records]. */
        @Synchronized
        fun open(
            base: Path,
            records: Path,
        ): TestRunFolder {
            val root = base.toRealPath()
            val home = Files.createDirectories(records).toRealPath()
            // One build at a time between the sweep and the lock of a new record, so no sweep takes a record not locked yet.
            FileChannel.open(records.resolve("lock"), CREATE, WRITE).use { gate ->
                gate.lock()
                sweep(root, home)
                return create(root, home)
            }
        }

        private fun create(
            root: Path,
            records: Path,
        ): TestRunFolder {
            repeat(ATTEMPTS) {
                val name = PREFIX + (1..4).map { ALPHABET.random() }.joinToString("")
                val folder = root.resolve(name)
                val record = records.resolve(name + RECORD_SUFFIX).toAbsolutePath().normalize()
                if (Files.exists(record, NOFOLLOW_LINKS) || Files.exists(folder, NOFOLLOW_LINKS)) return@repeat
                val channel = FileChannel.open(record, CREATE, WRITE)
                var made = false
                try {
                    channel.lock()
                    channel.write(Charsets.UTF_8.encode("$folder\n$records"))
                    Files.createDirectory(folder, PosixFilePermissions.asFileAttribute(OWNER_ONLY))
                    made = true
                    channel.write(Charsets.UTF_8.encode("\n${keyOf(folder)}"))
                } catch (e: FileAlreadyExistsException) {
                    // Another project's build took the name: not ours to delete.
                    Files.deleteIfExists(record)
                    channel.close()
                    return@repeat
                } catch (e: IOException) {
                    if (made) Files.deleteIfExists(folder)
                    Files.deleteIfExists(record)
                    channel.close()
                    throw e
                }
                held.add(record)
                return TestRunFolder(folder, record, channel)
            }
            throw IOException("no free folder name in $root")
        }

        /** Deletes each folder whose record nobody holds. A folder that cannot be deleted keeps its record for the next run. */
        private fun sweep(
            root: Path,
            records: Path,
        ) {
            val found = Files.newDirectoryStream(records, "*$RECORD_SUFFIX").use { it.toList() }
            for (record in found.map { it.toAbsolutePath().normalize() }) {
                if (record in held) continue
                try {
                    FileChannel.open(record, READ, WRITE).use { channel ->
                        if (channel.tryLock() == null) return@use
                        // Through the locked channel: closing another one would drop the lock.
                        val text = Channels.newInputStream(channel).readBytes().toString(Charsets.UTF_8)
                        val lines = text.split('\n')
                        val folder = Path.of(lines.first())
                        if (text.isEmpty()) {
                            // Killed before it made its folder.
                            Files.deleteIfExists(record)
                        } else if (folder.parent == root && NAME.matches(folder.fileName.toString())) {
                            if (lines.getOrNull(1) == records.toString()) deleteLeft(folder, lines.getOrNull(2))
                            Files.deleteIfExists(record)
                        } else if (Files.notExists(folder, NOFOLLOW_LINKS)) {
                            Files.deleteIfExists(record)
                        }
                    }
                } catch (e: IOException) {
                    continue
                } catch (e: OverlappingFileLockException) {
                    continue
                } catch (e: IllegalArgumentException) {
                    // Not a path: nothing to delete but the record.
                    Files.deleteIfExists(record)
                }
            }
        }

        /** Deletes the [folder] of a killed run when it has the [key] of its record; with no key, only an empty one. */
        private fun deleteLeft(
            folder: Path,
            key: String?,
        ) {
            if (key != null) {
                // Another folder with the same name, of another checkout for example, is not this record's.
                if (keyOf(folder) == key) deleteTree(folder)
                return
            }
            // Killed between the folder and its key, so before a test could write in it.
            try {
                Files.deleteIfExists(folder)
            } catch (e: DirectoryNotEmptyException) {
                // Not the folder that run made.
            }
        }

        /** What tells [folder] from a later one with its name, empty when it is gone. */
        private fun keyOf(folder: Path): String =
            try {
                Files.readAttributes(folder, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey().toString()
            } catch (e: NoSuchFileException) {
                ""
            }

        /** Deletes [folder] whole; again for a while when a process a test started still writes in it. */
        private fun deleteTree(folder: Path) {
            repeat(DELETE_TRIES - 1) {
                try {
                    return delete(folder)
                } catch (e: DirectoryNotEmptyException) {
                    Thread.sleep(DELETE_WAIT_MS)
                }
            }
            delete(folder)
        }

        /**
         * Deletes [path] and what it holds. A link goes, never what it leads to; a folder a test closed is opened first.
         * One entry that cannot be deleted keeps no other: the first failure is thrown at the end.
         */
        private fun delete(path: Path) {
            try {
                var failure: IOException? = null
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    if (!Files.isWritable(path) || !Files.isReadable(path) || !Files.isExecutable(path)) {
                        Files.setPosixFilePermissions(path, OWNER_ONLY)
                    }
                    for (entry in Files.newDirectoryStream(path).use { it.toList() }) {
                        try {
                            delete(entry)
                        } catch (e: IOException) {
                            failure = failure ?: e
                        }
                    }
                }
                failure?.let { throw it }
                Files.delete(path)
            } catch (e: NoSuchFileException) {
                // Gone meanwhile.
            } catch (e: DirectoryIteratorException) {
                throw e.cause ?: e
            }
        }

        private val OWNER_ONLY = PosixFilePermissions.fromString("rwx------")
    }
}
