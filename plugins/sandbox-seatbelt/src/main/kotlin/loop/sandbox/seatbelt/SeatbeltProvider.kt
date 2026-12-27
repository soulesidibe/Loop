package loop.sandbox.seatbelt

import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxException
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.api.SandboxedCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The macOS Seatbelt sandbox (m5-38, story 149), the kind `seatbelt`, registered through `ServiceLoader`. It renders the
 * profile the core built ([SeatbeltRender]), writes it to a file the profile cannot write, and starts the command under
 * `sandbox-exec -f <file>`. Its denials come from the unified log, see [UnifiedLog].
 */
public class SeatbeltProvider : SandboxProvider {
    override val kind: String = KIND

    override fun create(): Sandbox = SeatbeltSandbox()

    public companion object {
        /** The `sandbox.kind` of the Seatbelt sandbox. */
        public const val KIND: String = "seatbelt"
    }
}

/**
 * A Seatbelt sandbox: each [wrap] writes the rendered profile to a file of its own in [folder], made on the first wrap,
 * and opens a reader of the process's denials in [log], which reads them once the process ended. The default folder is a fresh
 * `loop-seatbelt-*` folder of the host's temporary folder, mode 0700, each file mode 0600: every profile the core builds denies the entries
 * of Loop there (the `loop` prefix rule), and [wrap] refuses a profile under which the file would be writable.
 */
internal class SeatbeltSandbox(
    private val folder: () -> Path = ::defaultFolder,
    private val log: DenialLog = UnifiedLog(),
    private val sandboxExec: Path = SANDBOX_EXEC,
    private val render: (SandboxProfile, String, Boolean) -> String = SeatbeltRender::render,
) : Sandbox {
    override val kind: String = SeatbeltProvider.KIND

    private val profiles: Path by lazy { folder().toRealPath() }
    private val made = AtomicInteger()

    override fun wrap(
        command: SandboxCommand,
        profile: SandboxProfile,
    ): SandboxedCommand = wrap(command, profile, recordDenials = true)

    override fun wrap(
        command: SandboxCommand,
        profile: SandboxProfile,
        recordDenials: Boolean,
    ): SandboxedCommand {
        if (!Files.isExecutable(sandboxExec)) {
            throw SandboxException("Seatbelt needs $sandboxExec, which only macOS ships")
        }
        val tag = newTag()
        val text = render(profile, tag, recordDenials)
        val file =
            runCatching { profiles }
                .getOrElse { throw SandboxException("cannot make the folder of its profiles: ${it.message}", it) }
                .resolve("profile-${made.incrementAndGet()}.sb")
        if (writableUnder(profile, file.toString())) {
            throw SandboxException("the profile would let the process write its own profile file $file")
        }
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            Files.writeString(file, text, StandardOpenOption.WRITE)
        } catch (e: Exception) {
            throw SandboxException("cannot write the profile file $file: ${e.message}", e)
        }
        // The log only notes the time and marks the start: nothing waits on it before the process starts.
        val reader = if (recordDenials) log.open(tag, file) else null
        return Wrapped(listOf(sandboxExec.toString(), "-f", file.toString()) + command.argv, command.environment, reader, file)
    }

    /** A command under `sandbox-exec`, whose [reader] collects its denials until [denials] or [release]. */
    private class Wrapped(
        override val argv: List<String>,
        override val environment: Map<String, String>,
        private val reader: DenialReader?,
        private val file: Path,
    ) : SandboxedCommand {
        private val released = AtomicBoolean()

        override fun denials(): List<SandboxDenial> {
            if (released.get()) throw SandboxException("the denials of this command were already read or released")
            return try {
                val active = reader ?: throw SandboxException("denials were not recorded for this command")
                active.finish()
            } finally {
                release()
            }
        }

        override fun release() {
            if (!released.compareAndSet(false, true)) return
            reader?.let { runCatching { it.close() } }
            runCatching { Files.deleteIfExists(file) }
        }
    }

    internal companion object {
        val SANDBOX_EXEC: Path = Path.of("/usr/bin/sandbox-exec")
        private val random = SecureRandom()

        /** A random tag of 128 bits, which the profile's deny rules carry into the unified log. */
        fun newTag(): String = "loop-" + HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))

        /**
         * A fresh `loop-seatbelt-*` folder of the host's temporary folder, readable and writable by its owner only, removed
         * when the JVM exits if empty by then.
         */
        fun defaultFolder(): Path =
            Files
                .createTempDirectory("loop-seatbelt-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                .also { it.toFile().deleteOnExit() }

        /**
         * Whether a process under [profile] may write [path], by the order of the rendered rules: a secret or read only
         * or unwritable path never, a denied one only when an exception and writable, any other when writable.
         */
        fun writableUnder(
            profile: SandboxProfile,
            path: String,
        ): Boolean {
            fun List<SandboxPath>.cover() = any { covers(it, path) }
            if (profile.secrets.cover() || profile.readOnly.cover() || profile.unwritable.cover()) return false
            val writable = profile.writable.cover()
            return if (profile.denied.cover()) writable && profile.exceptions.cover() else writable
        }

        private fun covers(
            rule: SandboxPath,
            path: String,
        ): Boolean =
            when (rule.match) {
                Match.Literal -> path == rule.path
                Match.Subpath -> path == rule.path || path.startsWith(rule.path.trimEnd('/') + "/")
                Match.Prefix -> path.startsWith(rule.path)
            }
    }
}
