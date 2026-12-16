package loop.core.secrets

import java.io.IOException
import java.io.InputStream
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.Path
import kotlin.io.path.createDirectories

/**
 * m5-13: a secret value of `WORKFLOW.md` written `keychain:<service>`, beside `$NAME`. Loop reads the generic password
 * of that service from the Keychain itself, host side, see [KeychainSecrets].
 */
object KeychainReference {
    const val PREFIX: String = "keychain:"

    /** The service [value] references when it is exactly `keychain:<service>` once trimmed, null otherwise. */
    fun serviceOf(value: String): String? {
        val written = value.trim()
        if (!written.startsWith(PREFIX)) return null
        return written.removePrefix(PREFIX).takeIf(::isService)
    }

    /** Whether [name] is a service a reference can name. */
    fun isService(name: String): Boolean = SERVICE.matches(name)

    /** A service name: no whitespace and no control character, so it is one argument of `security` as written. */
    private val SERVICE = Regex("""[^\s\p{Cntrl}]+""")
}

/**
 * m5-13: reads the value of a [KeychainReference] by running [security] `find-generic-password -s <service> -w <file>`,
 * host side. #196: the item is read from [file], Loop's own keychain file, by its path, never from the keychain search
 * list, which that file is never on. Loop-207: the file is checked first ([fileProblem]), so a relative path, a missing
 * file, a folder and an unreadable file each fail naming the file before `security` runs, then unlocked with the empty
 * password, `unlock-keychain -p "" <file>`, so no read ever waits on a dialog, and a file that is not a keychain or keeps
 * a password of its own fails naming the file. The value stays in memory: it is never put in Loop's environment, a file,
 * an argument or a child's environment.
 * [security] runs with the few basic names of [env] only ([SECURITY_ENV]), never the host's other variables, which can
 * hold `$NAME` secrets. A value read is kept for the life of this object, so a preflight on every tick runs `security`
 * once per item, and an item changed in the Keychain is read again only by a new process. A failure is not kept, so the
 * next read tries again, but for a `security` that did not answer within [timeoutSeconds]: that failure is kept for
 * [TIMED_OUT_KEPT] (Loop-161), so a hung Keychain costs the timeout once in that time, not on every tick. [security] must
 * be an absolute path, never a name looked up on `PATH`. Loop-207: [create] and [store] make the file and store an item
 * for `loop keychain init` and `loop keychain set`. Loop-240: [services] and [remove] list and delete the items for
 * `loop keychain list` and `loop keychain remove`.
 */
class KeychainSecrets(
    private val security: Path = DEFAULT_SECURITY,
    private val env: Map<String, String> = System.getenv(),
    /** Loop's own keychain file, [fileOf] [env] by default: `LOOP_KEYCHAIN`, else `~/Library/Keychains/loop.keychain-db`. */
    val file: Path = fileOf(env),
    private val timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    /** The clock of [TIMED_OUT_KEPT], [System.nanoTime] but in tests. */
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val read = ConcurrentHashMap<String, String>()

    /** A read that timed out, by service, with the [nanoTime] it was made at. */
    private val timedOut = ConcurrentHashMap<String, Pair<Long, Result<String>>>()

    /** The value of the item of [service], or a [KeychainError] that names the service and never a value. */
    fun read(service: String): Result<String> {
        read[service]?.let { return Result.success(it) }
        timedOut[service]?.let { (at, result) -> if (nanoTime() - at < TIMED_OUT_KEPT.toNanos()) return result }
        val started = nanoTime()
        val result = fetch(service)
        result.onSuccess { read[service] = it }
        if ((result.exceptionOrNull() as? KeychainError)?.reason?.endsWith(timeoutReason()) == true) {
            timedOut[service] = started to result
        } else {
            timedOut.remove(service)
        }
        return result
    }

    /** The values read so far, by service, without running `security`: what a redactor learns after a failure. */
    fun values(): KeychainValues = KeychainValues(read.toMap())

    /**
     * Loop-207, `loop keychain init`: makes [file] with the empty password, `create-keychain -p ""`, unless it exists, then
     * turns off its lock on sleep and after a timeout, `set-keychain-settings` with no option, and gives it mode 0600.
     * An existing file is checked and unlocked with the empty password first, so a file of another kind or with a
     * password of its own fails naming the fix, and `security` never asks for a password. Gives true when it made the
     * file. `security` is only ever given [file] by its path: no search list, default keychain or login keychain is used.
     */
    fun create(): Result<Boolean> =
        runCatching {
            securityRefusal()?.let { throw IllegalStateException(it) }
            fileRefusal(file)?.let { throw IllegalStateException(it) }
            val made =
                if (missing()) {
                    file.parent?.createDirectories()
                    require(listOf("create-keychain", "-p", "", file.toString()))
                    true
                } else {
                    fileProblem()?.let { throw IllegalStateException(it) }
                    unlockProblem()?.let { throw IllegalStateException(it) }
                    false
                }
            require(listOf("set-keychain-settings", file.toString()))
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(FILE_MODE))
            made
        }

    /**
     * Loop-207: whether [store] can write [file]: it exists, is a keychain and unlocks with the empty password. `loop
     * keychain set` asks before it reads the value, so no one pastes a token only to learn the file is missing.
     */
    fun writable(): Result<Unit> =
        runCatching {
            securityRefusal()?.let { throw IllegalStateException(it) }
            fileRefusal(file)?.let { throw IllegalStateException(it) }
            if (missing()) throw IllegalStateException("${fileName()} does not exist, make it with loop keychain init")
            fileProblem()?.let { throw IllegalStateException(it) }
            unlockProblem()?.let { throw IllegalStateException(it) }
        }

    /**
     * Loop-207, `loop keychain set`: stores [value], trimmed, as the item of [service] in [file], with `/usr/bin/security`
     * on its access list (`-T`), so a read never asks for access. The value goes to `security -i` on its standard input,
     * so it is in no argument of any process. The item is added under an account no item of [service] uses yet, `loop`
     * or `loop-<n>`, and only once the add succeeded are the items of [service] under every other account deleted, so the
     * file keeps one per service and a failed add leaves the old item. An update in place (`-U`) is not used: changing
     * the access list of an existing item asks for the keychain password in a dialog. Refuses, before any `security`
     * runs, a value [read] would refuse, one that is not printable ASCII, which `security` reads back as hex, and a value
     * or command line too long for one line of `security -i` ([MAX_VALUE_BYTES], [MAX_LINE_BYTES]): a longer line is cut,
     * and its first part would add the item to the default keychain. A missing [file] is refused too, [create] makes it.
     */
    fun store(
        service: String,
        value: String,
    ): Result<Unit> =
        runCatching {
            if (!KeychainReference.isService(service)) {
                throw IllegalArgumentException("a service has no whitespace or control character, got \"$service\"")
            }
            val trimmed = value.trim()
            when {
                trimmed.isEmpty() -> throw IllegalArgumentException("the value of $service is empty")
                trimmed.startsWith("$") ->
                    throw IllegalArgumentException("the value of $service starts with \$, which Loop does not read as a variable")
                trimmed.any { it.isISOControl() } ->
                    throw IllegalArgumentException("the value of $service holds a line break or another control character")
                trimmed.any { it.code > ASCII_LAST } ->
                    throw IllegalArgumentException(
                        "the value of $service holds a character that is not ASCII, which security reads back as hex",
                    )
                trimmed.length > MAX_VALUE_BYTES ->
                    throw IllegalArgumentException("the value of $service is ${trimmed.length} bytes, over the limit of $MAX_VALUE_BYTES")
            }
            // Measured with the longest account an add can take, before any security runs.
            val lineBytes = addLine(service, trimmed, accountNumbered(MAX_DELETES)).toByteArray(Charsets.UTF_8).size
            if (lineBytes > MAX_LINE_BYTES) {
                throw IllegalArgumentException(
                    "the command that stores $service is $lineBytes bytes, over the limit of $MAX_LINE_BYTES that security -i reads safely",
                )
            }
            writable().getOrThrow()
            val old = accounts(service)
            val account =
                (0..MAX_DELETES).map(::accountNumbered).firstOrNull { it !in old }
                    ?: throw IllegalStateException("${fileName()} holds items of $service under too many accounts")
            val added = run(listOf("-i"), input = addLine(service, trimmed, account))
            // What security says of a failed add is never repeated: it could quote the command line, the value with it.
            if (added is SecurityRun.Exited && added.code != 0) {
                throw IllegalStateException("security add-generic-password exited with ${added.code}, the item $service is unchanged")
            }
            added.orThrow("add-generic-password")
            old.forEach { deleteAll(service, it) }
        }.onSuccess { read.remove(service) }

    /**
     * Loop-240, `loop keychain list`: the service of each generic password in [file], sorted and once each, read from
     * `dump-keychain`, which shows no secret. The file is checked and unlocked like [writable] first.
     */
    fun services(): Result<List<String>> =
        runCatching {
            writable().getOrThrow()
            genericPasswords()
                .mapNotNull { item -> attribute(item, SERVICE_ATTRIBUTE) }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
        }

    /**
     * Loop-240, `loop keychain remove`: deletes every item of [service] in [file], under any account, one per
     * `delete-generic-password` run, and gives how many it deleted. Fails naming the service, and deletes nothing, when
     * the file holds no item of it. Like [store], it never touches the search list, the default or the login keychain.
     */
    fun remove(service: String): Result<Int> =
        runCatching {
            if (!KeychainReference.isService(service)) {
                throw IllegalArgumentException("a service has no whitespace or control character, got \"$service\"")
            }
            writable().getOrThrow()
            var deleted = 0
            while (true) {
                val run = run(listOf("delete-generic-password", "-s", service, file.toString()))
                if (run is SecurityRun.Exited && run.code == ITEM_NOT_FOUND) break
                if (run is SecurityRun.Exited && run.code != 0) {
                    throw IllegalStateException(
                        "security delete-generic-password of $service exited with ${run.code}" + said(run.stderr) +
                            if (deleted > 0) ", after it deleted $deleted of its items" else "",
                    )
                }
                run.orThrow("delete-generic-password")
                if (++deleted > MAX_DELETES) {
                    throw IllegalStateException("${fileName()} still holds items of $service after $MAX_DELETES deletes")
                }
            }
            if (deleted == 0) throw IllegalStateException("${fileName()} holds no item of $service")
            deleted
        }.onSuccess { read.remove(service) }

    /**
     * op-07: true when a value of [valueBytes] printable ASCII bytes under [service] fits the line [store] sends: within
     * [MAX_VALUE_BYTES] and, with the longest account and this [file]'s path, within [MAX_LINE_BYTES]. `loop github-app
     * create` asks before it opens the browser, since GitHub gives an App's private key once.
     */
    fun fits(
        service: String,
        valueBytes: Int,
    ): Boolean =
        valueBytes in 1..MAX_VALUE_BYTES &&
            addLine(service, "A".repeat(valueBytes), accountNumbered(MAX_DELETES)).toByteArray(Charsets.UTF_8).size <= MAX_LINE_BYTES

    /** The `security -i` command that adds the item of [service] with [value] under [account] to [file], with its line ending. */
    private fun addLine(
        service: String,
        value: String,
        account: String,
    ): String =
        listOf(
            "add-generic-password",
            "-a",
            quoted(account),
            "-s",
            quoted(service),
            "-w",
            quoted(value),
            "-T",
            DEFAULT_SECURITY.toString(),
            quoted(file.toString()),
        ).joinToString(" ") + "\n"

    /** The account of an item [store] adds: [ACCOUNT] for 0, `loop-<n>` otherwise. */
    private fun accountNumbered(n: Int): String = if (n == 0) ACCOUNT else "$ACCOUNT-$n"

    /**
     * The accounts of the generic passwords of [service] in [file], read from `dump-keychain`, which shows no secret.
     * `security` shows an account as `"<text>"`, `<NULL>` for the empty one, or `0x<hex>` for one it does not print as
     * text.
     */
    private fun accounts(service: String): Set<String> =
        genericPasswords()
            .filter { item -> item.lines().any { it.trim() == "$SERVICE_ATTRIBUTE\"$service\"" } }
            .mapNotNullTo(linkedSetOf()) { item -> attribute(item, ACCOUNT_ATTRIBUTE) }

    /** The text `dump-keychain` shows for each generic password in [file], its attributes and never its secret. */
    private fun genericPasswords(): List<String> {
        val run = run(listOf("dump-keychain", file.toString()))
        if (run is SecurityRun.Exited && run.code != 0) {
            throw IllegalStateException("security dump-keychain exited with ${run.code}" + said(run.stderr))
        }
        run.orThrow("dump-keychain")
        val dump = String((run as SecurityRun.Exited).stdout, Charsets.UTF_8)
        return dump
            .split(Regex("""(?m)^keychain: """))
            .filter { item -> item.lines().any { it.trim() == "class: \"genp\"" } }
    }

    /** The value of the `dump-keychain` attribute [name] of [item], [blobOf] what it shows, or null when it has none. */
    private fun attribute(
        item: String,
        name: String,
    ): String? = item.lines().firstOrNull { it.trim().startsWith(name) }?.let { blobOf(it.trim().removePrefix(name)) }

    /** Deletes every item of [service] under [account] in [file], one per `security` run. */
    private fun deleteAll(
        service: String,
        account: String,
    ) {
        repeat(MAX_DELETES) {
            val deleted = run(listOf("delete-generic-password", "-a", account, "-s", service, file.toString()))
            if (deleted is SecurityRun.Exited && deleted.code == ITEM_NOT_FOUND) return
            if (deleted is SecurityRun.Exited && deleted.code != 0) {
                throw IllegalStateException(
                    "stored $service, but security delete-generic-password of its old item under the account \"$account\" exited with " +
                        "${deleted.code}" + said(deleted.stderr),
                )
            }
            deleted.orThrow("delete-generic-password")
        }
        throw IllegalStateException("${fileName()} still holds items of $service under the account \"$account\" after $MAX_DELETES deletes")
    }

    private fun fetch(service: String): Result<String> {
        securityRefusal()?.let { return failure(service, "could not be read, $it") }
        (fileRefusal(file) ?: fileProblem() ?: unlockProblem())?.let { return failure(service, "could not be read, $it") }
        return when (val run = run(listOf("find-generic-password", "-s", service, "-w", file.toString()))) {
            is SecurityRun.Failed -> failure(service, "could not be read, ${run.reason}")
            is SecurityRun.Exited ->
                when {
                    run.code == ITEM_NOT_FOUND -> failure(service, "is not in ${fileName()}", absent = true)
                    run.code != 0 -> failure(service, "could not be read, security exited with ${run.code}" + said(run.stderr))
                    else -> {
                        val value = withoutLineEnding(String(run.stdout, Charsets.UTF_8))
                        if (value.isBlank()) failure(service, "is empty", absent = true) else Result.success(value)
                    }
                }
        }
    }

    /** A bare name would be looked up on PATH, where any folder could stand in for security. */
    private fun securityRefusal(): String? = if (security.isAbsolute) null else "security must be an absolute path, got \"$security\""

    private fun fileName(): String = "Loop's keychain file $file"

    /** Whether [file] is missing, and only missing: a permission error on the way to it is not. */
    private fun missing(): Boolean =
        try {
            Files.readAttributes(file, BasicFileAttributes::class.java)
            false
        } catch (e: NoSuchFileException) {
            true
        } catch (e: IOException) {
            false
        }

    /**
     * Loop-207: why [file] cannot be what `security` reads, or null. `security` reports a missing file, a folder and an
     * unreadable file alike, as an item it cannot find, so each is named here. A permission error on a folder above it
     * is told from a missing file.
     */
    private fun fileProblem(): String? {
        val attributes =
            try {
                Files.readAttributes(file, BasicFileAttributes::class.java)
            } catch (e: NoSuchFileException) {
                return "${fileName()} does not exist"
            } catch (e: AccessDeniedException) {
                return "${fileName()} is not readable, permission denied"
            } catch (e: IOException) {
                return "${fileName()} cannot be checked: ${e.message ?: e.javaClass.simpleName}"
            }
        return when {
            attributes.isDirectory -> "${fileName()} is a folder, not a keychain file"
            !Files.isReadable(file) -> "${fileName()} is not readable, permission denied"
            else -> null
        }
    }

    /**
     * Loop-207: unlocks [file] with the empty password, which `loop keychain init` gives it, or says why it did not
     * unlock: a file that is not a keychain, or one that keeps a password of its own, with the fix.
     */
    private fun unlockProblem(): String? =
        when (val run = run(listOf("unlock-keychain", "-p", "", file.toString()))) {
            is SecurityRun.Failed -> "${fileName()} did not unlock, ${run.reason}"
            is SecurityRun.Exited ->
                when (run.code) {
                    0 -> null
                    NOT_A_KEYCHAIN -> "${fileName()} is not a keychain file"
                    WRONG_PASSWORD ->
                        "${fileName()} does not unlock with the empty password, " +
                            "give it the empty password with security set-keychain-password \"$file\""
                    else -> "${fileName()} did not unlock, security exited with ${run.code}" + said(run.stderr)
                }
        }

    /** Runs `security` with [args], and fails naming its first argument and why unless it exits 0. */
    private fun require(args: List<String>) {
        val run = run(args)
        if (run is SecurityRun.Exited && run.code != 0) {
            throw IllegalStateException("security ${args.first()} exited with ${run.code}" + said(run.stderr))
        }
        run.orThrow(args.first())
    }

    private fun SecurityRun.orThrow(step: String) {
        if (this is SecurityRun.Failed) throw IllegalStateException("security $step failed, $reason")
    }

    /**
     * Runs [security] with [args], [input] on its standard input when given, over [SECURITY_ENV] of [env], and gives its
     * exit and output, or why it gave none: it could not start, did not answer within [timeoutSeconds], or the calling
     * thread was interrupted, whose flag is kept.
     */
    private fun run(
        args: List<String>,
        input: String? = null,
    ): SecurityRun {
        val process =
            try {
                ProcessBuilder(listOf(security.toString()) + args)
                    .apply {
                        environment().clear()
                        environment().putAll(env.filterKeys { it in SECURITY_ENV })
                    }.start()
            } catch (e: IOException) {
                return SecurityRun.Failed("$security cannot start: ${e.message.orEmpty()}")
            }
        return try {
            // Each stream is read on its own thread, so a security that hangs with its streams open never blocks the wait.
            val stdout = drain(process.inputStream)
            val stderr = drain(process.errorStream)
            try {
                process.outputStream.use { stream -> input?.let { stream.write(it.toByteArray(Charsets.UTF_8)) } }
            } catch (e: IOException) {
                // security exited before it read its input: its exit code says why.
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                stop(process)
                return SecurityRun.Failed(timeoutReason())
            }
            val out = collect(stdout) ?: return SecurityRun.Failed("the output of security did not close")
            SecurityRun.Exited(process.exitValue(), out, collect(stderr) ?: ByteArray(0))
        } catch (e: InterruptedException) {
            // The caller asked this thread to stop: keep its flag, and security is stopped below.
            Thread.currentThread().interrupt()
            SecurityRun.Failed("the read was interrupted")
        } finally {
            stop(process)
        }
    }

    /** All of [stream], read on a daemon thread, so a reader left behind never keeps Loop from exiting. */
    private fun drain(stream: InputStream): CompletableFuture<ByteArray> =
        CompletableFuture.supplyAsync({ stream.use { it.readBytes() } }) { task ->
            Thread(task, "loop-keychain-read").apply { isDaemon = true }.start()
        }

    /**
     * The bytes of [read] once `security` exited, or null when they could not be read. A child of `security` that
     * still holds the stream open is not waited for longer than [COLLECT_SECONDS].
     */
    private fun collect(read: CompletableFuture<ByteArray>): ByteArray? =
        try {
            read.get(COLLECT_SECONDS, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            null
        } catch (e: TimeoutException) {
            null
        }

    private fun timeoutReason(): String = "security did not answer within $timeoutSeconds seconds"

    /**
     * Kills [process] and every process it started, which closes the streams the readers wait on. Loop-161: a child
     * that left the tree, a detached grandchild whose parent already exited, is not among [Process.descendants], so a
     * grandchild that keeps the output open is not killed. Its reader then waits until it exits, on a daemon thread that
     * never keeps Loop from exiting, and the read fails after [COLLECT_SECONDS] with "the output of security did not
     * close". The JVM offers no kill of a process group, and `/usr/bin/security` starts no child, so this is left as is.
     */
    private fun stop(process: Process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }

    /** `: <first line of stderr>` without a final period, or nothing. `security` never prints the value there. */
    private fun said(stderr: ByteArray): String =
        String(stderr, Charsets.UTF_8)
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(MAX_SAID)
            ?.removeSuffix(".")
            ?.let { ": $it" }
            .orEmpty()

    /** [text] without one trailing line ending, `\n` or `\r\n`: the one `security -w` ends its output with. */
    private fun withoutLineEnding(text: String): String =
        when {
            text.endsWith("\r\n") -> text.dropLast(2)
            text.endsWith("\n") -> text.dropLast(1)
            else -> text
        }

    private fun failure(
        service: String,
        reason: String,
        absent: Boolean = false,
    ): Result<String> = Result.failure(KeychainError(service, reason, absent))

    companion object {
        /** The `security` of macOS, by absolute path, so no folder of `PATH` can stand in for it. */
        val DEFAULT_SECURITY: Path = Path("/usr/bin/security")

        /** The names of the host env `security` keeps: what it needs to find the user's Keychain. */
        val SECURITY_ENV: Set<String> = setOf("HOME", "USER", "LOGNAME", "TMPDIR", "LANG")

        /** #196: the host env variable that names Loop's own keychain file in place of [DEFAULT_FILE_NAME]. */
        const val FILE_ENV: String = "LOOP_KEYCHAIN"

        /** #196: the name of Loop's own keychain file in `~/Library/Keychains`, the folder of the login keychain. */
        const val DEFAULT_FILE_NAME: String = "loop.keychain-db"

        /**
         * #196: Loop's own keychain file for the host env [env]: [FILE_ENV] when set and not blank, else
         * [DEFAULT_FILE_NAME] in `Library/Keychains` of `HOME`, the JVM's user home when `HOME` is unset, as the host's
         * home. Normalized, like `LOOP_HOME`. Loop-207: a relative [FILE_ENV], `~/...` included since nothing expands
         * `~`, is kept as written and never made absolute against the working folder, which would make one setting name
         * another file in each folder: [fileRefusal] refuses it wherever the file is used.
         */
        fun fileOf(env: Map<String, String>): Path {
            env[FILE_ENV]?.takeIf { it.isNotBlank() }?.let { return Path(it).normalize() }
            val home = env["HOME"]?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home")
            return Path(home, "Library", "Keychains", DEFAULT_FILE_NAME).toAbsolutePath().normalize()
        }

        /**
         * Loop-207: why [file] cannot be Loop's keychain file, or null: it must be absolute, so it names one file from any
         * folder and the sandbox profiles deny one stable path. Only [FILE_ENV] can give a relative one.
         */
        fun fileRefusal(file: Path): String? = if (file.isAbsolute) null else "$FILE_ENV must be an absolute path, got \"$file\""

        /**
         * Loop-161: how long a read that timed out is kept before `security` runs again, a few preflight ticks of 30
         * seconds, so a hung read is tried again within about 2 minutes.
         */
        val TIMED_OUT_KEPT: Duration = Duration.ofSeconds(120)

        /** `errSecItemNotFound`, the exit code of `security` for an item that is not in the Keychain. */
        private const val ITEM_NOT_FOUND = 44

        /** `errSecInvalidKeychain`, the exit code of `security unlock-keychain` for a file that is not a keychain. */
        private const val NOT_A_KEYCHAIN = 49

        /** `errSecAuthFailed`, the exit code of `security unlock-keychain` for a wrong password. */
        private const val WRONG_PASSWORD = 51

        /** The account of an item [store] adds, alone or as `loop-<n>`. Loop reads an item by its service only. */
        private const val ACCOUNT = "loop"

        /** The `dump-keychain` attribute of an item's account, followed by its value. */
        private const val ACCOUNT_ATTRIBUTE = "\"acct\"<blob>="

        /** Loop-240: the `dump-keychain` attribute of an item's service, followed by its value. */
        private const val SERVICE_ATTRIBUTE = "\"svce\"<blob>="

        /** The last printable ASCII character: [store] refuses any above. */
        private const val ASCII_LAST = 0x7e

        /**
         * The longest value [store] takes, in bytes. `security -i` reads at most 4095 bytes per line and runs the rest as
         * another command, so the value and the whole line ([MAX_LINE_BYTES]) stay well under that. op-07: room for the
         * private key of a GitHub App on one line, about 1,600 bytes for GitHub's 2048 bit keys.
         */
        const val MAX_VALUE_BYTES: Int = 1800

        /** The longest `security -i` line [store] sends, in bytes, its service and file path included. */
        const val MAX_LINE_BYTES: Int = 2048

        /** How many items of one service and account [store] deletes at most, and the highest `<n>` of its account. */
        private const val MAX_DELETES = 100

        /** The mode of the file [create] makes, readable by its owner only, like the login keychain. */
        private const val FILE_MODE = "rw-------"

        private const val DEFAULT_TIMEOUT_SECONDS = 30L
        private const val MAX_SAID = 200

        /** How long the output of a `security` that exited may take to close. */
        private const val COLLECT_SECONDS = 5L

        /** [text] in double quotes for `security -i`, which reads `\"` and `\\` inside them as the characters. */
        private fun quoted(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        /**
         * The text a `dump-keychain` attribute value [shown] stands for, an account or a service: `"<text>"` is the text between the outer
         * quotes, with no escape, `<NULL>` the empty text, and `0x<hex>` the bytes of the hex as UTF-8.
         */
        private fun blobOf(shown: String): String =
            when {
                shown == "<NULL>" -> ""
                shown.startsWith("0x") ->
                    shown
                        .removePrefix("0x")
                        .substringBefore(' ')
                        .chunked(2)
                        .map { it.toInt(16).toByte() }
                        .toByteArray()
                        .toString(Charsets.UTF_8)
                shown.length >= 2 && shown.startsWith("\"") && shown.endsWith("\"") -> shown.substring(1, shown.length - 1)
                else -> throw IllegalStateException("security dump-keychain shows an attribute Loop cannot read: $shown")
            }
    }
}

/** What one run of `security` gave: its exit code and output, or why it gave none. */
private sealed interface SecurityRun {
    class Exited(
        val code: Int,
        val stdout: ByteArray,
        val stderr: ByteArray,
    ) : SecurityRun

    class Failed(
        val reason: String,
    ) : SecurityRun
}

/**
 * Why the Keychain item of [service] gave no value: its message names the service and never a value. [absent] when the
 * file was read and the item is not in it, or is empty (Loop-426), so storing it with `loop keychain set` is the fix.
 */
class KeychainError(
    val service: String,
    val reason: String,
    val absent: Boolean = false,
) : Exception("the Keychain item $service $reason")

/**
 * The values a load of `WORKFLOW.md` read from the Keychain, by service. Kept in memory only; [toString] names the
 * services and never shows a value.
 */
class KeychainValues(
    private val byService: Map<String, String> = emptyMap(),
) {
    /** The services read, in the order the load met them. */
    val services: Set<String> get() = byService.keys

    operator fun get(service: String): String? = byService[service]

    /** The values as the redactor learns them, by the reference as written, `keychain:<service>`. */
    fun asSecrets(): Map<String, String> = byService.mapKeys { (service, _) -> KeychainReference.PREFIX + service }

    override fun equals(other: Any?): Boolean = other is KeychainValues && other.byService == byService

    override fun hashCode(): Int = byService.hashCode()

    override fun toString(): String = "KeychainValues(${services.joinToString(", ")})"

    companion object {
        val NONE: KeychainValues = KeychainValues()
    }
}
