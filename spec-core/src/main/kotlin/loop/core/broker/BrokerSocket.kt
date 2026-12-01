package loop.core.broker

import jdk.net.ExtendedSocketOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The broker's Unix socket (m5-15), created by `loop run` at its start and removed at its end ([close]).
 *
 * It sits at a short path, `<base>/loop/<8 characters>.sock`, since macOS caps a socket path at 104 bytes, its
 * terminating NUL included: the length is checked at start, and a base whose path is too long falls back to
 * `/tmp/loop-<user>`. The folder is the user's own, mode 0700, never a symlink; the socket is mode 0600. Next to it,
 * `<name>.pid` holds the pid of its `loop run`. At start every socket of the folder whose process is gone, left by a
 * run that died, is removed; a live one, another project's `loop run`, stays. A connect probe alone cannot tell: it is
 * refused between a bind and its listen, and on macOS when the listen queue is full. So it only judges a socket
 * without a pid file. The sweep and the bind with its pid file hold the folder's `.lock`.
 *
 * One connection carries one request line, of at most [MAX_REQUEST_BYTES] and read within [READ_TIMEOUT], and gets
 * one reply line from [serve]. A peer that runs as another user is refused: a sanity check only, since the agent runs
 * as the operator, the token is what scopes a request.
 */
class BrokerSocket private constructor(
    /** The socket's absolute path, its folder's real path. */
    val path: Path,
    private val server: ServerSocketChannel,
    private val owner: String,
    private val serve: suspend (String) -> String,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val acceptor =
        thread(isDaemon = true, name = "loop-broker") {
            while (true) {
                val channel =
                    try {
                        server.accept()
                    } catch (e: ClosedChannelException) {
                        break
                    } catch (e: IOException) {
                        if (!server.isOpen) break
                        continue
                    }
                scope.launch { connection(channel) }
            }
        }

    /** Answers one connection; nothing it reads or fails at escapes, so no client can stop `loop run`. */
    private suspend fun connection(channel: SocketChannel) {
        try {
            channel.use {
                val reply =
                    if (!samePeer(channel)) {
                        encodeReply(BrokerReply.refused(OTHER_USER, BrokerReply.EXIT_NOT_LIVE))
                    } else {
                        when (val line = withTimeoutOrNull(READ_TIMEOUT) { runInterruptible { readLine(channel) } }) {
                            null -> return
                            TOO_LARGE -> encodeReply(BrokerReply.refused(TOO_LARGE_MESSAGE, BrokerReply.EXIT_REJECTED_ARGUMENT))
                            "" -> return
                            else -> serve(line)
                        }
                    }
                runInterruptible { write(channel, reply) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A client that went away, or a reply that could not be written: nothing to answer any more.
        }
    }

    /** True when the peer runs as the socket's owner, or when the platform cannot say. */
    private fun samePeer(channel: SocketChannel): Boolean {
        val peer =
            try {
                channel.getOption(ExtendedSocketOptions.SO_PEERCRED)
            } catch (e: UnsupportedOperationException) {
                return true
            } catch (e: IOException) {
                return false
            }
        return peer.user().name == owner
    }

    /** Stops accepting, drops the connections in flight and removes the socket. Idempotent. */
    override fun close() {
        try {
            server.close()
        } catch (e: IOException) {
            // Closing anyway.
        }
        scope.cancel()
        acceptor.join(CLOSE_JOIN_MS)
        try {
            Files.deleteIfExists(path)
            Files.deleteIfExists(pidFile(path))
        } catch (e: IOException) {
            // A socket left behind is removed as stale by the next start.
        }
    }

    companion object {
        /**
         * The longest socket path, in bytes. macOS's `sun_path` holds 104 bytes with the terminating NUL, and the JDK
         * binds a path of at most 102 bytes there (one of 103 fails with `Unix domain path too long`).
         */
        const val MAX_PATH_BYTES = 102

        /** The largest request line: a result of 1 MiB, escaped in JSON. */
        const val MAX_REQUEST_BYTES = 4 shl 20

        /** How long a client may take to send its request. */
        val READ_TIMEOUT: Duration = 30.seconds

        /** The folder under the base. */
        const val FOLDER = "loop"
        private const val NAME_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"
        private const val NAME_LENGTH = 8
        private const val SUFFIX = ".sock"
        private const val CLOSE_JOIN_MS = 2_000L
        private const val TOO_LARGE = "\u0000too large"
        private const val TOO_LARGE_MESSAGE = "the request is larger than ${MAX_REQUEST_BYTES shr 20} MiB. Nothing queued."
        private const val OTHER_USER = "the peer runs as another user than loop run. Nothing queued."
        private val FALLBACK_BASE: Path = Path.of("/tmp")
        private val OWNER_ONLY_FOLDER = PosixFilePermissions.fromString("rwx------")
        private val OWNER_ONLY_FILE = PosixFilePermissions.fromString("rw-------")

        /**
         * Opens the broker's socket under [base], the `TMPDIR` of `loop run`, or under `/tmp/loop-<user>` when that path
         * would be too long, and serves each request line with [serve]. A failure says why, for `loop run` to stop.
         */
        fun open(
            base: Path,
            serve: suspend (String) -> String,
            random: SecureRandom = SecureRandom(),
        ): Result<BrokerSocket> =
            try {
                val user = System.getProperty("user.name").orEmpty()
                val first = folder(base.toRealPath().resolve(FOLDER), user)
                val folder =
                    if (fits(first.resolve("x".repeat(NAME_LENGTH) + SUFFIX))) {
                        first
                    } else {
                        folder(FALLBACK_BASE.toRealPath().resolve("$FOLDER-${user.filter { it.isLetterOrDigit() }}"), user)
                    }
                Result.success(
                    locked(folder) {
                        sweep(folder)
                        bind(folder, user, serve, random)
                    },
                )
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: IllegalStateException) {
                Result.failure(e)
            }

        /** True when [path] fits a socket address on macOS, at most [MAX_PATH_BYTES] bytes. */
        fun fits(path: Path): Boolean = path.toString().toByteArray().size <= MAX_PATH_BYTES

        /**
         * Removes every `*.sock` of [folder] whose `loop run` is gone, with its pid file: the process its pid file
         * names is not alive, or, without a pid file, a connect is refused. Returns the removed sockets.
         */
        fun removeStale(folder: Path): List<Path> = locked(folder) { sweep(folder) }

        private fun sweep(folder: Path): List<Path> =
            folder
                .listDirectoryEntries("*$SUFFIX")
                .filter { isSocket(it) && !alive(it) }
                .filter { socket ->
                    runCatching {
                        Files.deleteIfExists(pidFile(socket))
                        Files.deleteIfExists(socket)
                    }.getOrDefault(false)
                }

        private fun pidFile(socket: Path): Path = socket.resolveSibling(socket.name.removeSuffix(SUFFIX) + PID_SUFFIX)

        /** True while the `loop run` of [socket] runs: its pid file names a live process, or it answers a connect. */
        private fun alive(socket: Path): Boolean {
            val pid =
                try {
                    Files.readString(pidFile(socket)).trim().toLongOrNull()
                } catch (e: IOException) {
                    null
                } ?: return listening(socket)
            return ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        }

        /**
         * Runs [block] holding the lock of [folder], against the other runs (a file lock) and the other threads of this
         * process (a monitor, since a second file lock of one process fails).
         */
        private fun <T> locked(
            folder: Path,
            block: () -> T,
        ): T =
            synchronized(PROCESS_LOCK) {
                FileChannel
                    .open(
                        folder.resolve(LOCK_FILE),
                        setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                        PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE),
                    ).use { channel -> channel.lock().use { block() } }
            }

        private fun isSocket(path: Path): Boolean =
            try {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isOther
            } catch (e: IOException) {
                false
            }

        private fun listening(socket: Path): Boolean =
            try {
                SocketChannel.open(UnixDomainSocketAddress.of(socket)).close()
                true
            } catch (e: IOException) {
                false
            }

        /** [folder], created mode 0700 when missing; an existing one must be a real folder of [user], set to 0700. */
        private fun folder(
            folder: Path,
            user: String,
        ): Path {
            try {
                Files.createDirectory(folder, PosixFilePermissions.asFileAttribute(OWNER_ONLY_FOLDER))
            } catch (e: FileAlreadyExistsException) {
                // Checked below.
            }
            check(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) { "the broker folder $folder is not a folder" }
            val owner = Files.getOwner(folder, LinkOption.NOFOLLOW_LINKS).name
            check(owner == user) { "the broker folder $folder belongs to $owner, not to $user" }
            Files.setPosixFilePermissions(folder, OWNER_ONLY_FOLDER)
            return folder
        }

        private fun bind(
            folder: Path,
            user: String,
            serve: suspend (String) -> String,
            random: SecureRandom,
        ): BrokerSocket {
            repeat(BIND_TRIES) {
                val name = (1..NAME_LENGTH).map { NAME_CHARS[random.nextInt(NAME_CHARS.length)] }.joinToString("")
                val path = folder.resolve(name + SUFFIX)
                check(fits(path)) { "the broker socket path $path is longer than $MAX_PATH_BYTES bytes" }
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@repeat
                val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                try {
                    server.bind(UnixDomainSocketAddress.of(path))
                    Files.setPosixFilePermissions(path, OWNER_ONLY_FILE)
                    Files.deleteIfExists(pidFile(path))
                    Files.writeString(
                        Files.createFile(pidFile(path), PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE)),
                        ProcessHandle.current().pid().toString(),
                    )
                } catch (e: IOException) {
                    server.close()
                    Files.deleteIfExists(path)
                    Files.deleteIfExists(pidFile(path))
                    throw e
                }
                return BrokerSocket(path, server, user, serve)
            }
            throw IllegalStateException("no free socket name in $folder")
        }

        private const val BIND_TRIES = 5
        private const val LOCK_FILE = ".lock"
        private const val PID_SUFFIX = ".pid"
        private val PROCESS_LOCK = Any()

        /** One line of [channel], without its newline; "" at a clean end of input, [TOO_LARGE] past the cap. */
        private fun readLine(channel: SocketChannel): String {
            val out = ByteArrayOutputStream()
            val buffer = ByteBuffer.allocate(READ_CHUNK)
            while (true) {
                buffer.clear()
                val read = channel.read(buffer)
                if (read < 0) break
                val bytes = buffer.array()
                val newline = (0 until read).firstOrNull { bytes[it] == '\n'.code.toByte() }
                out.write(bytes, 0, newline ?: read)
                if (out.size() > MAX_REQUEST_BYTES) return TOO_LARGE
                if (newline != null) break
            }
            return out.toString(Charsets.UTF_8).trim()
        }

        private fun write(
            channel: SocketChannel,
            line: String,
        ) {
            val buffer = ByteBuffer.wrap((line + "\n").toByteArray())
            while (buffer.hasRemaining()) channel.write(buffer)
        }

        private const val READ_CHUNK = 64 * 1024
    }
}
