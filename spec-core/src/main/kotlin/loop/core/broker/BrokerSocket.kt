package loop.core.broker

import jdk.net.ExtendedSocketOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.time.Instant
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The broker's Unix socket (m5-15), created by `loop run` at its start and removed at its end ([close]).
 *
 * It sits at a short path, `<base>/loop/<8 characters>.sock`, since macOS caps a socket path at 104 bytes, its
 * terminating NUL included. When that path is too long, or `<base>/loop` is not a folder of the user (a `/tmp/loop` of
 * another user, with `TMPDIR` unset), it falls back to `/tmp/loop-<user>` (Loop-160), and a folder whose socket path
 * would not fit is never created. The folder is the user's own, mode 0700, never a symlink; the socket is mode 0600.
 * Next to it, `<name>.pid` holds the pid of its `loop run` and the start time of that process, so a reused pid does
 * not keep a dead socket. At start every socket of the folder whose process is gone, left by a run that died, is
 * removed; a live one, another project's `loop run`, stays. A connect probe alone cannot tell: it is refused between a
 * bind and its listen, and on macOS when the listen queue is full. So it only judges a socket without a pid file, and
 * never blocks. The sweep and the bind with its pid file hold the folder's `.lock`.
 *
 * One connection carries one request line, of at most [MAX_REQUEST_BYTES] and read within [READ_TIMEOUT], and gets
 * one reply line from [serve], within [SERVE_TIMEOUT], written within [WRITE_TIMEOUT]. A line over
 * [BrokerRules.SMALL_REQUEST_BYTES] is refused as soon as it passes that size unless it names a large tool right after
 * its token, so a small tool's cap holds before the line is read in full or parsed. A peer that runs as another user
 * is refused: a sanity check only, since the agent runs as the operator, the token is what scopes a request.
 *
 * Since Loop-160 no client can stall `loop run`: the connections run on a view of `Dispatchers.IO` limited to
 * [MAX_CONNECTIONS] threads at once (`limitedParallelism`). The view shares `Dispatchers.IO`'s thread pool, and is not
 * counted against its 64 threads, as kotlinx.coroutines documents for the views of `Dispatchers.IO`: the connections
 * never use more than [MAX_CONNECTIONS] threads, and `loop run`'s own work on `Dispatchers.IO` keeps its 64. At most
 * [MAX_CONNECTIONS] connections are open. When one more comes, the oldest connection still sending its request, or
 * whose input is dropped after its reply, is closed for it; a connection whose request line is complete never is
 * (Loop-178). When none can be closed, the new one is told the broker is busy, from threads of their own, and past
 * [MAX_REFUSALS] waiting refusals at once, without blocking. Once its request line is read, a connection counts
 * against its token as the broker reads it, the parsed one (Loop-178): one attempt has at most
 * [MAX_CONNECTIONS_PER_ATTEMPT] requests in flight, so slow calls of one attempt, `release_resource` calls whose check
 * takes long, leave room for the others. A line without a token counts against one shared share. A failing accept,
 * out of file descriptors for example, backs off and is logged once through [warn] until an accept works again.
 *
 * Every reply is written, then the output shut down and the client's input read and dropped, at most
 * [MAX_REQUEST_BYTES] within [DRAIN_TIMEOUT], before the close. A refusal comes before the request is read, for a peer
 * of another user, a busy broker or a request too large, and Linux turns the close of a connection with unread input
 * into a reset, which could reach the client before the reply.
 */
class BrokerSocket private constructor(
    /** The socket's absolute path, its folder's real path. */
    val path: Path,
    private val server: ServerSocketChannel,
    private val owner: String,
    private val serve: suspend (String) -> String,
    private val options: Options,
) : AutoCloseable {
    /** The test seams of [open], and the limits of a connection. */
    internal data class Options(
        val maxConnections: Int = MAX_CONNECTIONS,
        val readTimeout: Duration = READ_TIMEOUT,
        val serveTimeout: Duration = SERVE_TIMEOUT,
        val writeTimeout: Duration = WRITE_TIMEOUT,
        val drainTimeout: Duration = DRAIN_TIMEOUT,
        val maxConnectionsPerAttempt: Int = MAX_CONNECTIONS_PER_ATTEMPT,
        /** The base of the fallback folder, `/tmp`. */
        val fallbackBase: Path = FALLBACK_BASE,
        /** The owner of a folder, by name. */
        val ownerOf: (Path) -> String = { Files.getOwner(it, LinkOption.NOFOLLOW_LINKS).name },
        /** The user a peer must run as, the user of `loop run` when null. */
        val peerUser: String? = null,
        val warn: (String) -> Unit = {},
        /** The most busy refusals waiting for their client at once. */
        val maxRefusals: Int = MAX_REFUSALS,
        /** A test seam, called once a connection's request line is read, before it is served. */
        val lineRead: suspend () -> Unit = {},
    )

    /**
     * One open connection, [evictable] while it sends its request and again once its reply is written, while its
     * input is dropped: closing it for another then loses no request in flight. Since Loop-178 it stops being
     * evictable as soon as its request line is complete ([hold]), and a connection [evicted] meanwhile is never served.
     * Both guarded by [connections].
     */
    private class Connection(
        val channel: SocketChannel,
    ) {
        var evictable: Boolean = true
        var evicted: Boolean = false
    }

    private val closed = AtomicBoolean(false)

    /** The open connections, oldest first. Guarded by itself. */
    private val connections = ArrayDeque<Connection>()

    /** The requests in flight of each token, the key of a line that does not start with one empty. Guarded by itself. */
    private val inFlight = HashMap<String, Int>()

    /** The connections' threads, at most [Options.maxConnections] of `Dispatchers.IO`'s pool at once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.IO.limitedParallelism(options.maxConnections)

    /** The busy refusals' threads, off the acceptor so a slow client never stops the accepts. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val refusals = Dispatchers.IO.limitedParallelism(REFUSAL_THREADS)

    /** The busy refusals not done yet; past [MAX_REFUSALS] a connection is closed with no reply. */
    private val refusing = AtomicInteger()

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val acceptor =
        thread(isDaemon = true, name = "loop-broker") {
            var failures = 0
            while (true) {
                val channel =
                    try {
                        server.accept()
                    } catch (e: ClosedChannelException) {
                        break
                    } catch (e: IOException) {
                        if (!server.isOpen) break
                        failures++
                        if (failures == 1) {
                            options.warn("the broker socket cannot accept a connection: ${e.message ?: e::class.simpleName}; retrying")
                        }
                        if (!backOff(failures)) break
                        continue
                    }
                failures = 0
                admit(channel)
            }
        }

    /** Keeps the socket and its pid file fresh for the cleaner of a temporary folder, such as macOS's of `TMPDIR`. */
    private val toucher =
        Timer("loop-broker-touch", true).apply {
            schedule(
                object : TimerTask() {
                    override fun run() = touch()
                },
                TOUCH_EVERY_MS,
                TOUCH_EVERY_MS,
            )
        }

    /** Sleeps before the next accept, longer after each failure; false when interrupted. */
    private fun backOff(failures: Int): Boolean =
        try {
            Thread.sleep(minOf(BACKOFF_MAX_MS, BACKOFF_FIRST_MS shl minOf(failures - 1, BACKOFF_DOUBLINGS)))
            true
        } catch (e: InterruptedException) {
            false
        }

    /** Opens a connection for [channel] within the cap, closing the oldest one still sending its request if needed. */
    private fun admit(channel: SocketChannel) {
        val connection = Connection(channel)
        val evicted =
            synchronized(connections) {
                val oldest =
                    if (connections.size >= options.maxConnections) {
                        connections.firstOrNull { it.evictable } ?: return busy(channel)
                    } else {
                        null
                    }
                oldest?.let {
                    it.evicted = true
                    connections.remove(it)
                }
                connections.addLast(connection)
                oldest
            }
        evicted?.let { closeQuietly(it.channel) }
        scope.launch {
            try {
                connection(connection)
            } finally {
                synchronized(connections) { connections.remove(connection) }
            }
        }
    }

    /**
     * Tells [channel] that every connection is busy with a request, then closes it, on the refusals' threads. Past
     * [Options.maxRefusals] waiting refusals (Loop-178), the reply is written at once without blocking, then the
     * connection closed: a client whose request is not read yet, or whose receive buffer is full, may still miss it.
     */
    private fun busy(channel: SocketChannel) {
        if (refusing.incrementAndGet() > options.maxRefusals) {
            refusing.decrementAndGet()
            try {
                channel.configureBlocking(false)
                channel.write(ByteBuffer.wrap("$BUSY_REPLY\n".toByteArray()))
            } catch (e: IOException) {
                // The client went away; closed below anyway.
            }
            closeQuietly(channel)
            return
        }
        scope.launch(refusals) {
            try {
                channel.use { reply(it, BUSY_REPLY) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The client went away.
            } finally {
                refusing.decrementAndGet()
            }
        }
    }

    /** Answers one connection; nothing it reads or fails at escapes, so no client can stop `loop run`. */
    private suspend fun connection(connection: Connection) {
        val channel = connection.channel
        try {
            channel.use {
                val reply =
                    if (!samePeer(channel)) {
                        encodeReply(BrokerReply.refused(OTHER_USER, BrokerReply.EXIT_NOT_LIVE))
                    } else {
                        val read =
                            withTimeoutOrNull(options.readTimeout) { runInterruptible { readLine(channel) { hold(connection) } } }
                        when (read) {
                            null, Read.End -> return
                            is Read.Refused -> {
                                if (!hold(connection)) return
                                encodeReply(BrokerReply.refused(read.message, BrokerReply.EXIT_REJECTED_ARGUMENT))
                            }
                            is Read.Line -> {
                                options.lineRead()
                                withinShare(read.text)
                            }
                        }
                    }
                reply(channel, reply) { synchronized(connections) { connection.evictable = true } }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A client that went away, or a reply that could not be written: nothing to answer any more.
        }
    }

    /**
     * Makes [connection] not evictable, once its request line is complete or refused: true, or false when it was
     * evicted before, so its request is never served (Loop-178).
     */
    private fun hold(connection: Connection): Boolean =
        synchronized(connections) {
            if (connection.evicted) return false
            connection.evictable = false
            true
        }

    /**
     * Writes [line] to [channel] within the write timeout, shuts its output down, then reads and drops what the client
     * still sends, at most [MAX_REQUEST_BYTES] within the drain timeout, so the close that follows never resets a
     * connection whose reply the client has not read yet. [draining] is called once the reply is written, before the
     * output is shut down: a client that calls again as soon as it reads the end of its reply finds the room already
     * made (Loop-271).
     */
    private suspend fun reply(
        channel: SocketChannel,
        line: String,
        draining: () -> Unit = {},
    ) {
        withTimeoutOrNull(options.writeTimeout) { runInterruptible { write(channel, line) } } ?: return
        draining()
        channel.shutdownOutput()
        withTimeoutOrNull(options.drainTimeout) { runInterruptible { drain(channel) } }
    }

    /**
     * The reply of [line] when its token has fewer than [Options.maxConnectionsPerAttempt] requests in flight, else the
     * refusal that the attempt has too many.
     */
    private suspend fun withinShare(line: String): String {
        val key = BrokerRules.tokenOf(line).orEmpty()
        val taken =
            synchronized(inFlight) {
                val count = inFlight[key] ?: 0
                (count < options.maxConnectionsPerAttempt).also { if (it) inFlight[key] = count + 1 }
            }
        if (!taken) {
            val message =
                "this attempt already has ${options.maxConnectionsPerAttempt} requests in flight: wait for their replies, " +
                    "then call again. Nothing queued."
            return encodeReply(BrokerReply.refused(message, BrokerReply.EXIT_FAILURE))
        }
        try {
            return served(line)
        } finally {
            synchronized(inFlight) {
                val left = (inFlight[key] ?: 1) - 1
                if (left == 0) inFlight.remove(key) else inFlight[key] = left
            }
        }
    }

    /**
     * The reply of [line] within the serve timeout. A request still handled then goes on to its end, so what it
     * queues is recorded and its request id settled, but the connection is freed and the client told it may be queued.
     */
    private suspend fun served(line: String): String {
        val handling = scope.async { serve(line) }
        return withTimeoutOrNull(options.serveTimeout) { handling.await() }
            ?: encodeReply(BrokerReply.refused(STILL_HANDLING, BrokerReply.EXIT_FAILURE))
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
        return peer.user().name == (options.peerUser ?: owner)
    }

    /** Stops accepting, drops the connections in flight and removes the socket. Idempotent: a second close does nothing. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            server.close()
        } catch (e: IOException) {
            // Closing anyway.
        }
        toucher.cancel()
        scope.cancel()
        synchronized(connections) { connections.toList() }.forEach { closeQuietly(it.channel) }
        acceptor.join(CLOSE_JOIN_MS)
        try {
            Files.deleteIfExists(path)
            Files.deleteIfExists(pidFile(path))
        } catch (e: IOException) {
            // A socket left behind is removed as stale by the next start.
        }
    }

    /** Sets the times of the socket and its pid file to now. */
    private fun touch() {
        val now = FileTime.from(Instant.now())
        listOf(path, pidFile(path)).forEach { file ->
            try {
                Files.getFileAttributeView(file, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS).setTimes(now, now, null)
            } catch (e: IOException) {
                // The next touch tries again; a socket removed meanwhile is the next start's to sweep.
            }
        }
    }

    /** The outcome of reading a request line. */
    private sealed interface Read {
        /** The client sent nothing, or closed before a line. */
        data object End : Read

        data class Line(
            val text: String,
        ) : Read

        /** Refused before the line was read in full, with [message]. */
        data class Refused(
            val message: String,
        ) : Read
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

        /** How long a request may take to be handled, above the longest wait of a client, a release's 120 s. */
        val SERVE_TIMEOUT: Duration = 150.seconds

        /** How long a client may take to read its reply. */
        val WRITE_TIMEOUT: Duration = 10.seconds

        /** How long the input a client still sends after its reply is read and dropped before the close. */
        val DRAIN_TIMEOUT: Duration = 2.seconds

        /** The most connections open at once, and the most threads they use. */
        const val MAX_CONNECTIONS = 32

        /** The most requests in flight of one token, an attempt, at once. */
        const val MAX_CONNECTIONS_PER_ATTEMPT = 8

        /** The folder under the base. */
        const val FOLDER = "loop"
        private const val NAME_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"
        private const val NAME_LENGTH = 8
        private const val SUFFIX = ".sock"
        private const val CLOSE_JOIN_MS = 2_000L
        private const val TOO_LARGE_MESSAGE = "the request is larger than ${MAX_REQUEST_BYTES shr 20} MiB. Nothing queued."
        private const val BUSY = "loop run is busy with other requests: wait a few seconds, then call again. Nothing queued."
        private val BUSY_REPLY = encodeReply(BrokerReply.refused(BUSY, BrokerReply.EXIT_FAILURE))
        private const val REFUSAL_THREADS = 2
        private const val MAX_REFUSALS = 64
        private const val STILL_HANDLING =
            "loop run is still handling the request, so it may have been queued. Calling again may apply it twice."
        private const val TOUCH_EVERY_MS = 6 * 60 * 60 * 1000L
        private const val BACKOFF_FIRST_MS = 10L
        private const val BACKOFF_MAX_MS = 1_000L
        private const val BACKOFF_DOUBLINGS = 7
        private const val OTHER_USER = "the peer runs as another user than loop run. Nothing queued."
        private val FALLBACK_BASE: Path = Path.of("/tmp")
        private val OWNER_ONLY_FOLDER = PosixFilePermissions.fromString("rwx------")
        private val OWNER_ONLY_FILE = PosixFilePermissions.fromString("rw-------")

        /**
         * Opens the broker's socket under [base], the `TMPDIR` of `loop run`, or under `/tmp/loop-<user>` when that path
         * would be too long or `<base>/loop` is not a folder of the user, and serves each request line with [serve]. An
         * accept that fails is told to [warn]. A failure says why, for `loop run` to stop.
         */
        fun open(
            base: Path,
            serve: suspend (String) -> String,
            random: SecureRandom = SecureRandom(),
            warn: (String) -> Unit = {},
        ): Result<BrokerSocket> = open(base, serve, random, Options(warn = warn))

        internal fun open(
            base: Path,
            serve: suspend (String) -> String,
            random: SecureRandom = SecureRandom(),
            options: Options,
        ): Result<BrokerSocket> =
            try {
                val user = System.getProperty("user.name").orEmpty()
                val candidates =
                    listOf(
                        { base.toRealPath().resolve(FOLDER) },
                        { options.fallbackBase.toRealPath().resolve("$FOLDER-${user.filter { it.isLetterOrDigit() }}") },
                    )
                val refusals = mutableListOf<String>()
                var socket: BrokerSocket? = null
                for (candidate in candidates) {
                    val folder =
                        try {
                            usableFolder(candidate(), user, options.ownerOf)
                        } catch (e: IOException) {
                            refusals += e.message ?: e::class.simpleName.orEmpty()
                            null
                        } catch (e: IllegalStateException) {
                            refusals += e.message.orEmpty()
                            null
                        } ?: continue
                    socket =
                        locked(folder) {
                            sweep(folder)
                            bind(folder, user, serve, random, options)
                        }
                    break
                }
                Result.success(socket ?: throw IllegalStateException(refusals.joinToString("; ")))
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: IllegalStateException) {
                Result.failure(e)
            }

        /** [folder] when a socket path in it fits and it is, or can be made, a folder of [user]; else a failure why. */
        private fun usableFolder(
            folder: Path,
            user: String,
            ownerOf: (Path) -> String,
        ): Path {
            check(fits(folder.resolve("x".repeat(NAME_LENGTH) + SUFFIX))) {
                "a socket path in $folder would be longer than $MAX_PATH_BYTES bytes"
            }
            return folder(folder, user, ownerOf)
        }

        /** True when [path] fits a socket address on macOS, at most [MAX_PATH_BYTES] bytes. */
        fun fits(path: Path): Boolean = path.toString().toByteArray().size <= MAX_PATH_BYTES

        /**
         * Removes every `*.sock` of [folder] whose `loop run` is gone, with its pid file: the process its pid file
         * names is not alive, or, without a pid file, a connect is refused. Returns the removed sockets.
         */
        fun removeStale(folder: Path): List<Path> = locked(folder) { sweep(folder) }

        /** [removeStale] with [startOf] reading a process's start, a test seam. */
        internal fun removeStale(
            folder: Path,
            startOf: (ProcessHandle) -> Long?,
        ): List<Path> = locked(folder) { sweep(folder, startOf) }

        private fun sweep(
            folder: Path,
            startOf: (ProcessHandle) -> Long? = ::startOf,
        ): List<Path> =
            folder
                .listDirectoryEntries("*$SUFFIX")
                .filter { isSocket(it) && !alive(it, startOf) }
                .filter { socket ->
                    runCatching {
                        Files.deleteIfExists(pidFile(socket))
                        Files.deleteIfExists(socket)
                    }.getOrDefault(false)
                }

        private fun pidFile(socket: Path): Path = socket.resolveSibling(socket.name.removeSuffix(SUFFIX) + PID_SUFFIX)

        /**
         * True while the `loop run` of [socket] runs: its pid file names a live process, started when the pid file says
         * when it says it (a pid file written before Loop-160 holds the pid only), or, without a pid file, it answers a
         * connect. A live process whose start cannot be read, one outside a Seatbelt sandbox Loop runs in, whose
         * `ProcessHandle.info()` throws `Operation not permitted`, counts as running: its socket stays.
         */
        private fun alive(
            socket: Path,
            startOf: (ProcessHandle) -> Long?,
        ): Boolean {
            val words =
                try {
                    Files.readString(pidFile(socket)).trim().split(' ')
                } catch (e: IOException) {
                    null
                }
            val pid = words?.firstOrNull()?.toLongOrNull() ?: return listening(socket)
            val started = words.getOrNull(1)?.toLongOrNull()
            val process = ProcessHandle.of(pid).filter { it.isAlive }.orElse(null) ?: return false
            if (started == null) return true
            val start =
                try {
                    startOf(process)
                } catch (e: RuntimeException) {
                    null
                }
            return start?.let { it == started } ?: true
        }

        /** The start of [process] in epoch milliseconds, null when the platform cannot say. */
        private fun startOf(process: ProcessHandle): Long? =
            process
                .info()
                .startInstant()
                .map { it.toEpochMilli() }
                .orElse(null)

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

        /**
         * True when [socket] takes a connect: a connect that completes or is pending. Non blocking, so a full listen
         * queue on Linux never blocks the sweep, which holds the folder's lock.
         */
        private fun listening(socket: Path): Boolean =
            try {
                SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                    channel.configureBlocking(false)
                    channel.connect(UnixDomainSocketAddress.of(socket))
                    true
                }
            } catch (e: IOException) {
                false
            }

        /** [folder], created mode 0700 when missing; an existing one must be a real folder of [user], set to 0700. */
        private fun folder(
            folder: Path,
            user: String,
            ownerOf: (Path) -> String,
        ): Path {
            try {
                Files.createDirectory(folder, PosixFilePermissions.asFileAttribute(OWNER_ONLY_FOLDER))
            } catch (e: FileAlreadyExistsException) {
                // Checked below.
            }
            check(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) { "the broker folder $folder is not a folder" }
            val owner = ownerOf(folder)
            check(owner == user) { "the broker folder $folder belongs to $owner, not to $user" }
            Files.setPosixFilePermissions(folder, OWNER_ONLY_FOLDER)
            return folder
        }

        private fun bind(
            folder: Path,
            user: String,
            serve: suspend (String) -> String,
            random: SecureRandom,
            options: Options,
        ): BrokerSocket {
            repeat(BIND_TRIES) {
                val name = (1..NAME_LENGTH).map { NAME_CHARS[random.nextInt(NAME_CHARS.length)] }.joinToString("")
                val path = folder.resolve(name + SUFFIX)
                check(fits(path)) { "the broker socket path $path is longer than $MAX_PATH_BYTES bytes" }
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@repeat
                val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                // Only what this bind created is removed when it fails, never a socket another run bound there.
                var bound = false
                try {
                    server.bind(UnixDomainSocketAddress.of(path), BACKLOG)
                    bound = true
                    Files.setPosixFilePermissions(path, OWNER_ONLY_FILE)
                    Files.deleteIfExists(pidFile(path))
                    val current = ProcessHandle.current()
                    Files.writeString(
                        Files.createFile(pidFile(path), PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE)),
                        listOfNotNull(current.pid(), startOf(current)).joinToString(" "),
                    )
                } catch (e: IOException) {
                    server.close()
                    if (bound) {
                        Files.deleteIfExists(path)
                        Files.deleteIfExists(pidFile(path))
                    }
                    throw e
                }
                return BrokerSocket(path, server, user, serve, options)
            }
            throw IllegalStateException("no free socket name in $folder")
        }

        private const val BIND_TRIES = 5

        /**
         * The listen queue, so a burst of clients finds room (Loop-178: 1024, was 128). Once it is full macOS refuses a
         * connect and Linux makes it wait. Linux caps it at `net.core.somaxconn` (4096 by default since 5.4), macOS at
         * `kern.ipc.somaxconn` (128 by default), so on macOS a flood still fills it past 128 waiting connects.
         */
        private const val BACKLOG = 1024
        private const val LOCK_FILE = ".lock"
        private const val PID_SUFFIX = ".pid"
        private val PROCESS_LOCK = Any()

        /**
         * One line of [channel], without its newline: [Read.End] at a clean end of input, [Read.Refused] past
         * [MAX_REQUEST_BYTES], or past [BrokerRules.SMALL_REQUEST_BYTES] unless it names a large tool right after its
         * token ([BrokerRules.largeRefusal]). [complete] is called as soon as the line is complete, before it is
         * decoded; when it gives false, the connection was evicted meanwhile and the line is dropped as [Read.End].
         */
        private fun readLine(
            channel: SocketChannel,
            complete: () -> Boolean,
        ): Read {
            val out = ByteArrayOutputStream()
            val buffer = ByteBuffer.allocate(READ_CHUNK)
            var large = false
            while (true) {
                buffer.clear()
                val read = channel.read(buffer)
                if (read < 0) break
                val bytes = buffer.array()
                val newline = (0 until read).firstOrNull { bytes[it] == '\n'.code.toByte() }
                out.write(bytes, 0, newline ?: read)
                if (!large && out.size() > BrokerRules.SMALL_REQUEST_BYTES) {
                    BrokerRules.largeRefusal(out.toByteArray())?.let { return Read.Refused(it) }
                    large = true
                }
                if (out.size() > MAX_REQUEST_BYTES) return Read.Refused(TOO_LARGE_MESSAGE)
                if (newline != null) break
            }
            if (out.size() == 0 || !complete()) return Read.End
            val line = out.toString(Charsets.UTF_8).trim()
            return if (line.isEmpty()) Read.End else Read.Line(line)
        }

        private fun closeQuietly(channel: SocketChannel) {
            try {
                channel.close()
            } catch (e: IOException) {
                // Closed anyway.
            }
        }

        /** Reads and drops the input of [channel] to its end, at most [MAX_REQUEST_BYTES]. */
        private fun drain(channel: SocketChannel) {
            val buffer = ByteBuffer.allocate(READ_CHUNK)
            var left = MAX_REQUEST_BYTES
            while (left > 0) {
                buffer.clear()
                val read = channel.read(buffer)
                if (read < 0) return
                left -= read
            }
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
