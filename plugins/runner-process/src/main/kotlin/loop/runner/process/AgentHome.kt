package loop.runner.process

import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists

/**
 * A runtime's agent home of Loop's (m5-19, the spec's open question 12, decided 2026-12-03): a folder in `LOOP_HOME`,
 * outside every workspace, that the runtime runs with as its `HOME` under a sandbox, so its login lands in the agent
 * keychain of that `HOME` ([agentKeychain]) and never in the owner's login keychain, which no profile reads. Claude
 * Code's is `claude-code-home` (m5-19), agy's `agy-home` (m5-22b).
 *
 * The home is shared by every attempt and the merge risk reviewer, so what the runtime loads there as config,
 * instructions or code ([config]) is written by Loop ([writeConfig]) and unwritable in every profile; only the state the
 * runtime must write is writable, the keychain folder among it.
 */
interface AgentHome {
    /** The agent home, absolute: the `HOME` the runtime runs with. */
    val root: Path

    /** The agent keychain of [root], the default and only user keychain of that `HOME`. */
    val agentKeychain: AgentKeychain

    /** What the runtime loads as config, instructions or code in the agent home: written by Loop, never writable. */
    val config: List<Path>

    /** The runtime's name in a sentence, `Claude Code` or `agy`. */
    val runtime: String

    /** The command that makes the agent home and its keychain and signs the runtime in there, `loop sign-in <runtime>`. */
    val signInCommand: String

    /** The runtime's login item in a sentence, the service it is stored under in the agent keychain (Loop-300). */
    val loginItem: String

    /** Makes the agent home's folders, mode 0700, and rewrites what the runtime loads as config there. */
    fun writeConfig()

    /**
     * What the last [writeConfig] could not clean up but did not stop for, a sentence each, which the start and the sign
     * in report (Loop-300): Claude Code's lock entries an agent put there and Loop moved aside but could not delete, for
     * example. None by default.
     */
    val configNotes: List<String> get() = emptyList()

    /** What the runtime's sign in needs: the agent home readable, its login's state writable, its config never. */
    fun signInNeeds(): SandboxNeeds

    /** Whether the agent keychain holds the runtime's login item, read by the item's attributes, never its value. */
    fun hasLogin(security: SecurityCommand): Result<Boolean>

    /**
     * When the runtime's login item was last saved, read from the item's attributes, never its value, null when the agent
     * keychain holds none (Loop-300): the sign in requires a save that is not older than its login.
     */
    fun loginSavedAt(security: SecurityCommand): Result<Instant?>

    /**
     * The locks the runtime takes in the agent home before it saves its login, named when the sign in finds no login it
     * saved (Loop-300); none by default.
     */
    val loginLocks: List<Path> get() = emptyList()

    /**
     * Whether the runtime's login may end well and keep a login that still works without saving it again (Loop-300), as
     * `agy` may: its binary holds "Already authenticated.", unconfirmed for `agy acp --login`. The sign in then takes an
     * item it found before the login, unchanged, as the login, and says so. False by default: the login must save.
     */
    val loginMayBeKept: Boolean get() = false

    /**
     * What `security` needs to unlock the agent keychain and look its login item up ([unlock], [hasLogin]), which Loop
     * runs inside a profile of the agent home, since an agent can write the keychain folder: of the home folder only the
     * agent home readable, so a keychain file an agent replaced with a link to the owner's login keychain is denied, only
     * the keychain folder writable (`security` makes a lock file there), its config never, and the mach services of
     * [AgentKeychain.MACH_SERVICES].
     */
    fun keychainNeeds(): SandboxNeeds =
        SandboxNeeds(
            home = root,
            stateFolders = listOf(agentKeychain.keychains),
            config = config,
            machServices = AgentKeychain.MACH_SERVICES,
        )

    /**
     * What the setup of the keychain needs ([createKeychain]): the agent home readable and writable whole, its
     * preferences included, where `security` keeps the search list and the default keychain of that `HOME`, and the
     * mach services of [AgentKeychain.MACH_SERVICES], `com.apple.SecurityServer` among them.
     */
    fun setupNeeds(): SandboxNeeds = SandboxNeeds(home = root, stateFolders = listOf(root), machServices = AgentKeychain.MACH_SERVICES)

    /** Makes the agent keychain, see [AgentKeychain.create]. */
    fun createKeychain(security: SecurityCommand): Result<Unit> = agentKeychain.create(security)

    /** Unlocks the agent keychain with its empty password, since a restart locks it, see [AgentKeychain.unlock]. */
    fun unlock(security: SecurityCommand): Result<Unit> = agentKeychain.unlock(security)

    /** Excludes the agent home from Time Machine backups, see [AgentKeychain.excludeFromBackup]. */
    fun excludeFromBackup(): Result<Unit> = agentKeychain.excludeFromBackup()

    /**
     * Throws when a folder of the agent home that [needs] makes writable, the keychain folder among them, is a link, not
     * a folder or not where its name says ([AgentKeychain.checkFolder]). Run before and after each profile built from
     * [needs], as Loop-252 does: the core names such a folder by the real path of the folder that holds it and its own
     * name and pins its node, so no process swaps it after the check, and the check holds for the rest of the start.
     */
    fun checkStateFolders(needs: SandboxNeeds) =
        needs.stateFolders.filter { it != root && it.startsWith(root) }.forEach { AgentKeychain.checkFolder(it, root) }

    companion object {
        private val CONFIG_LOCKS = ConcurrentHashMap<Path, Any>()

        /**
         * Runs [block] holding the per-home config lock for [root], against other threads of this JVM (a monitor keyed
         * on the canonical lock path, since a second `FileChannel.lock` in one JVM throws
         * `OverlappingFileLockException`) and other `loop` processes (an exclusive file lock on
         * `<parent>/.<folder>.lock` in `LOOP_HOME`, outside the sandboxed agent home, opened with `NOFOLLOW_LINKS` and
         * mode 0600).
         */
        fun <T> withConfigLock(
            root: Path,
            block: () -> T,
        ): T {
            val normalized = root.toAbsolutePath().normalize()
            val parent = checkNotNull(normalized.parent) { "agent home $normalized has no parent folder" }
            parent.createDirectories()
            val lockFile = parent.toRealPath().resolve(".${normalized.fileName}.lock")
            val guard = CONFIG_LOCKS.computeIfAbsent(lockFile) { Any() }
            return synchronized(guard) {
                FileChannel
                    .open(
                        lockFile,
                        setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(AgentKeychain.FILE_MODE)),
                    ).use { channel -> channel.lock().use { block() } }
            }
        }
    }
}

/**
 * The keychain of an agent home [root] (m5-19, shared with agy's since m5-22b): `Library/Keychains/agent.keychain-db`,
 * the default and only user keychain of that `HOME`, holding only the runtime's login, which the agent may read anyway,
 * so its password is empty. Loop makes it ([create]) with `HOME` set to the agent home, through a [SecurityCommand] the
 * caller runs inside a profile that writes only the agent home, so a mistake never changes the owner's search list or
 * default keychain. Loop unlocks it before each start ([unlock]), since a restart locks it, and looks the login up by
 * the item's attributes ([hasItem]), never its value. The runtime stores its login with `/usr/bin/security`, which is
 * then on the item's access list, so `security` reads it with no dialog.
 */
class AgentKeychain(
    root: Path,
) {
    /** The agent home, absolute. */
    val root: Path = root.toAbsolutePath().normalize()

    /** The keychain folder, writable where the login is: `security` makes a lock file there. */
    val keychains: Path = this.root.resolve(KEYCHAINS)

    /** The agent keychain, the default and only user keychain of the agent home. */
    val keychain: Path = keychains.resolve(KEYCHAIN)

    /** Where `security` keeps the agent home's search list and default keychain. */
    val preferences: Path = this.root.resolve(PREFERENCES)

    /**
     * Makes the agent keychain with its empty password, unless it exists, the default and only user keychain of the
     * agent home with no lock timeout, mode 0600, its folders mode 0700, through [security], which runs
     * `/usr/bin/security` with `HOME` set to the agent home inside a profile that writes only there. Fails naming the
     * command that failed.
     */
    fun create(security: SecurityCommand): Result<Unit> =
        runCatching {
            listOf(root, preferences).forEach(::ownFolder)
            ownKeychains()
            if (!keychain.exists()) security.require(listOf("create-keychain", "-p", "", keychain.toString()))
            security.require(listOf("list-keychains", "-d", "user", "-s", keychain.toString()))
            security.require(listOf("default-keychain", "-d", "user", "-s", keychain.toString()))
            security.require(listOf("set-keychain-settings", keychain.toString()))
            chmod(keychain, FILE_MODE)
        }

    /**
     * The keychain folder, made when missing, mode 0700. Every agent writes what it holds, so it may have been made a
     * link to the owner's files before its node was unreplaceable: its chmod never follows a link, and a link there
     * fails the step, naming it, for the owner to look at (Loop-246).
     */
    fun ownKeychains() {
        keychains.parent.createDirectories()
        if (!Files.exists(keychains, LinkOption.NOFOLLOW_LINKS)) {
            runCatching { Files.createDirectory(keychains) }.onFailure { if (!Files.exists(keychains, LinkOption.NOFOLLOW_LINKS)) throw it }
        }
        checkKeychains()
        chmod(keychains, FOLDER_MODE)
    }

    /**
     * Throws when the keychain folder is a link, not a folder, or anywhere but in the agent home's real path under its
     * name as written. Run before and after each profile that writes it is built: the profile names the folder by the real
     * path of the folder that holds it and its own name, never what a link there points to, and every such profile pins
     * its node (Loop-252), so a check after the build holds for the rest of the start (m5-22b, the review of PR #250).
     */
    fun checkKeychains() = checkFolder(keychains, root)

    /** Unlocks the agent keychain with its empty password, since a restart locks it. Fails naming why. */
    fun unlock(security: SecurityCommand): Result<Unit> =
        runCatching {
            if (!keychain.exists()) throw IllegalStateException("the agent keychain $keychain does not exist")
            security.require(listOf("unlock-keychain", "-p", "", keychain.toString()))
        }

    /**
     * Whether the agent keychain holds a generic password item of [service], and of [account] when given, read by its
     * attributes with `security find-generic-password` without `-g` or `-w`, so its value is never read. Fails when the
     * keychain is missing or `security` fails otherwise than finding no item.
     */
    fun hasItem(
        security: SecurityCommand,
        service: String,
        account: String? = null,
    ): Result<Boolean> =
        runCatching {
            if (!keychain.exists()) throw IllegalStateException("the agent keychain $keychain does not exist")
            val accountArgs = account?.let { listOf("-a", it) }.orEmpty()
            val result = security.run(listOf("find-generic-password", "-s", service) + accountArgs + listOf(keychain.toString()))
            when (result.exitCode) {
                0 -> true
                NOT_FOUND -> false
                else -> throw IllegalStateException("security find-generic-password failed, exit ${result.exitCode}: ${result.firstLine()}")
            }
        }

    /**
     * When the generic password item of [service], and of [account] when given, was last saved, read from its
     * modification date (`mdat`) with `security find-generic-password` without `-g` or `-w`, so its value is never read;
     * null when the agent keychain holds no such item (Loop-300). The date is to the second, in UTC. Fails when the
     * keychain is missing, `security` fails otherwise than finding no item, or the attributes carry no date.
     */
    fun itemSavedAt(
        security: SecurityCommand,
        service: String,
        account: String? = null,
    ): Result<Instant?> =
        runCatching {
            if (!keychain.exists()) throw IllegalStateException("the agent keychain $keychain does not exist")
            val accountArgs = account?.let { listOf("-a", it) }.orEmpty()
            val result = security.run(listOf("find-generic-password", "-s", service) + accountArgs + listOf(keychain.toString()))
            when (result.exitCode) {
                0 -> savedAt(result.output) ?: throw IllegalStateException("the item $service carries no modification date")
                NOT_FOUND -> null
                else -> throw IllegalStateException("security find-generic-password failed, exit ${result.exitCode}: ${result.firstLine()}")
            }
        }

    /**
     * Excludes the agent home from Time Machine backups, a sticky exclusion kept by the folder itself, so the agent
     * keychain and the session state never land in a backup. Fails naming why.
     */
    fun excludeFromBackup(): Result<Unit> = BackupExclusion.exclude(root)

    override fun toString(): String = "AgentKeychain($keychain)"

    companion object {
        /**
         * The mach services a runtime of an agent home and its tool calls look up: the keychain (`security` reads the
         * login through `com.apple.SecurityServer`), the user and group lookups, the per user folders, notifications, the
         * log, the certificate trust and file events. Every other lookup is denied.
         */
        val MACH_SERVICES: List<String> =
            listOf(
                "com.apple.SecurityServer",
                "com.apple.system.opendirectoryd.libinfo",
                "com.apple.system.opendirectoryd.membership",
                "com.apple.bsd.dirhelper",
                "com.apple.system.notification_center",
                "com.apple.logd",
                "com.apple.trustd",
                "com.apple.trustd.agent",
                "com.apple.FSEvents",
            )

        /**
         * The modification date of the item `security find-generic-password` printed in [attributes], its `mdat` line,
         * `"mdat"<timedate>=0x... "20261207163000Z\000"`; null when there is none. Only at the start of a line, so the text
         * of another attribute, the account an agent chose for an item it put there for example, is never taken for it.
         */
        fun savedAt(attributes: String): Instant? =
            MDAT.find(attributes)?.groupValues?.get(1)?.let {
                runCatching { LocalDateTime.parse(it, KEYCHAIN_DATE).toInstant(ZoneOffset.UTC) }.getOrNull()
            }

        private val MDAT = Regex("""(?m)^\s*"mdat"<timedate>=(?:0x[0-9A-Fa-f]+)?\s*"(\d{14})Z""")
        private val KEYCHAIN_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

        /** The mode of every folder of an agent home. */
        const val FOLDER_MODE = "rwx------"

        /** The mode of the agent keychain. */
        const val FILE_MODE = "rw-------"

        /** A folder of an agent home that no sandboxed process writes, made when missing, mode 0700. */
        fun ownFolder(folder: Path) {
            folder.createDirectories()
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(FOLDER_MODE))
        }

        /**
         * Throws when [folder], a folder of the agent home [root] that a profile writes, is a link, not a folder, or not
         * at the agent home's real path under its name as written: a link anywhere on the way would make Loop's next
         * step by path act on another folder.
         */
        fun checkFolder(
            folder: Path,
            root: Path,
        ) {
            check(!Files.isSymbolicLink(folder)) { "the agent home's folder $folder is a link, which Loop never follows" }
            check(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) { "the agent home's folder $folder is not a folder" }
            val expected = root.toRealPath().resolve(root.relativize(folder))
            val real = folder.toRealPath()
            check(real == expected) { "the agent home's folder $folder is $real, not $expected, which Loop never follows" }
        }

        /** Sets the mode of [path] itself, failing when it is a link (Loop-246). */
        fun chmod(
            path: Path,
            mode: String,
        ) {
            Files
                .getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                .setPermissions(PosixFilePermissions.fromString(mode))
        }

        private const val KEYCHAINS = "Library/Keychains"
        private const val KEYCHAIN = "agent.keychain-db"
        private const val PREFERENCES = "Library/Preferences"
        private const val NOT_FOUND = 44
    }
}

/** Runs `/usr/bin/security` with arguments and gives its exit code and output, for an [AgentKeychain]'s steps. */
fun interface SecurityCommand {
    fun run(args: List<String>): SecurityOutcome

    /** Runs [args] and fails naming the subcommand when it exits non zero. */
    fun require(args: List<String>) {
        val result = run(args)
        check(result.exitCode == 0) { "security ${args.first()} failed, exit ${result.exitCode}: ${result.firstLine()}" }
    }
}

/** What a `security` run gave: its [exitCode] and its [output], stdout and stderr together. */
data class SecurityOutcome(
    val exitCode: Int,
    val output: String,
) {
    fun firstLine(): String =
        output
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
            .trim()
            .take(LINE_MAX)

    private companion object {
        const val LINE_MAX = 300
    }
}

/**
 * Runs `/usr/bin/security` for the agent home [root] (m5-19): `HOME` set to the agent home, of the host's names only
 * `USER`, `LOGNAME` and a system `PATH`, in the agent home, and wrapped by [sandbox] under [profile] when both are given.
 * The setup of the keychain runs it inside a profile that writes only the agent home, so a mistake never changes the
 * owner's search list or default keychain. A run past [TIMEOUT_SECONDS] is killed and fails.
 */
class AgentHomeSecurity(
    root: Path,
    private val hostEnv: Map<String, String> = System.getenv(),
    private val sandbox: Sandbox? = null,
    private val profile: SandboxProfile? = null,
) : SecurityCommand {
    private val root: Path = root.toAbsolutePath().normalize()

    override fun run(args: List<String>): SecurityOutcome {
        val env =
            mapOf("HOME" to root.toString(), "PATH" to SYSTEM_PATH) +
                listOf("USER", "LOGNAME").mapNotNull { name -> hostEnv[name]?.let { name to it } }
        val command = SandboxCommand(listOf(SECURITY) + args, root, env)
        val wrapped = if (sandbox != null && profile != null) sandbox.wrap(command, profile, recordDenials = false) else null
        try {
            val builder = ProcessBuilder(wrapped?.argv ?: command.argv).directory(root.toFile()).redirectErrorStream(true)
            builder.environment().clear()
            builder.environment().putAll(wrapped?.environment ?: command.environment)
            val process = builder.redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
            val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IllegalStateException("security ${args.first()} did not end within $TIMEOUT_SECONDS seconds")
            }
            return SecurityOutcome(process.exitValue(), output.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        } finally {
            wrapped?.release()
        }
    }

    companion object {
        /**
         * The `security` of [home] that unlocks its keychain and looks its login item up, wrapped by the sandbox of
         * [runnerSandbox] inside the agent home's profile ([AgentHome.keychainNeeds]): an agent can write the keychain
         * folder, so `security` must never read that file with more reach than an agent. Throws when the profile cannot
         * be built, or when the keychain folder is not the agent home's own before or after the build
         * ([AgentHome.checkStateFolders]).
         */
        fun sandboxed(
            home: AgentHome,
            hostEnv: Map<String, String>,
            runnerSandbox: RunnerSandbox,
        ): AgentHomeSecurity {
            val needs = home.keychainNeeds()
            home.checkStateFolders(needs)
            val profile = runnerSandbox.agentHome(needs).also { home.checkStateFolders(needs) }
            return AgentHomeSecurity(home.root, hostEnv, runnerSandbox.sandbox, profile)
        }

        private const val SECURITY = "/usr/bin/security"
        private const val SYSTEM_PATH = "/usr/bin:/bin:/usr/sbin:/sbin"
        private const val TIMEOUT_SECONDS = 30L
    }
}
