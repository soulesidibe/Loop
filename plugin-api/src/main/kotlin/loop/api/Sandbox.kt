package loop.api

import java.nio.file.Path

/**
 * Wraps the start of a process in an OS sandbox, such as macOS Seatbelt, under a [SandboxProfile] the core builds
 * (m5-18, PLAN 11.2 layer 2, story 149). The core owns the profile (`loop.core.sandbox.Profiles`): a sandbox only
 * renders and applies it, so a container plugin reuses the same profile. Every runner process start goes through the
 * shared start of `runner-process`, which calls [wrap] when the attempt has a sandbox; the process's children inherit it.
 */
public interface Sandbox {
    /** The kind of the provider that made it, `seatbelt` for example. */
    public val kind: String

    /**
     * What to start in place of [command] so that it runs under [profile]: its argv and its environment, the working
     * folder unchanged. One call serves one process. Once that process ended, [SandboxedCommand.denials] gives what the
     * sandbox denied it. Throws [SandboxException] when the profile cannot be applied, which fails the start.
     */
    public fun wrap(
        command: SandboxCommand,
        profile: SandboxProfile,
    ): SandboxedCommand

    /**
     * Same as [wrap], letting callers opt out of denial collection when [recordDenials] is false (for internal helper
     * invocations that never call [SandboxedCommand.denials]). Providers that do not override this fall back to [wrap].
     *
     * Any decorator wrapping a [Sandbox] (especially one using `Sandbox by delegate`) must override both overloads, or
     * three-argument calls bypass the decorator and go straight to the delegate.
     */
    public fun wrap(
        command: SandboxCommand,
        profile: SandboxProfile,
        recordDenials: Boolean,
    ): SandboxedCommand = wrap(command, profile)
}

/**
 * Provides a [Sandbox] of one [kind], such as `seatbelt`, as a plugin found through `ServiceLoader` like
 * [ResourceProvider]: a module registers it with a `META-INF/services/loop.api.SandboxProvider` resource naming its
 * provider class, which needs a public no argument constructor. `sandbox.kind` in `WORKFLOW.md` selects it; a kind no
 * provider serves fails preflight with `invalid_config` naming the kind, and `none` needs no provider.
 * `SandboxProviderContract` in the test fixtures is the behavior every provider must show.
 */
public interface SandboxProvider {
    /** The `sandbox.kind` value it serves, never blank and never `none`. */
    public val kind: String

    /** A sandbox of [kind]; `loop run` makes one and wraps every process of its attempts with it. */
    public fun create(): Sandbox
}

/** A command as a runner would start it unsandboxed: [argv] run in [cwd] with exactly [environment]. */
public data class SandboxCommand(
    public val argv: List<String>,
    public val cwd: Path,
    public val environment: Map<String, String>,
)

/** The command a [Sandbox] wrapped: what to start, and after its end what the sandbox denied it. */
public interface SandboxedCommand {
    /** The argv to start in the command's working folder. */
    public val argv: List<String>

    /** The environment to start it with, nothing inherited. */
    public val environment: Map<String, String>

    /**
     * The denials the sandbox recorded for the process, in order, called once after the process ended and its group was
     * cleaned up. A silent denial of the profile ([SandboxProfile.silentRead], [SandboxProfile.silentWrite],
     * [SandboxProfile.silentMachServices]) is blocked but never recorded, so it is never among them. A provider that
     * reads them from a system log, such as Seatbelt, returns a best effort lower bound after a short settle window: its
     * markers bound the process in the log, but bursts can arrive late or be dropped by the kernel without a loss event,
     * so an empty or complete looking list is never proof that nothing was denied (m5-27). Throws
     * [IncompleteDenialsException] with those it read when it detects an incomplete read (for example a missing or failed
     * marker, an unreadable log, or denials past its cap).
     */
    public fun denials(): List<SandboxDenial>

    /**
     * Frees what the sandbox holds for the process, such as the reader of its denials (m5-38). Called once when the
     * starter is done with the command, after [denials] or in its place when the start failed or the run was cancelled.
     * Never throws; a no op by default.
     */
    public fun release() {}
}

/**
 * One operation the sandbox denied a process: its [operation] as the provider names it, `file-read-data` or
 * `process-exec` for example, and its [target], the path or the executable. The core records it as a `sandbox_denied`
 * event with the target redacted, which the audit (m5-27) reads whatever the provider.
 */
public data class SandboxDenial(
    public val operation: String,
    public val target: String,
)

/**
 * A path rule of a [SandboxProfile]: the real [path], symbolic links resolved (`/private/var`, not `/var`), since a
 * sandbox matches resolved paths, and how it [match]es.
 */
public data class SandboxPath(
    public val path: String,
    public val match: Match = Match.Subpath,
) {
    /** How a [SandboxPath] matches the paths a process uses. */
    public enum class Match {
        /** The path itself only. */
        Literal,

        /** The path and everything under it. */
        Subpath,

        /** Every path whose text starts with the path's text, entries made later included: `/tmp/loop` covers `/tmp/loop-push-x`. */
        Prefix,
    }
}

/**
 * The network rule of a [SandboxProfile]. [outbound] says where connections may go and [loopback] whether the build's
 * own servers on the loopback interface are reachable, always true so far. [audited] is false while outbound connections
 * are open: the audit then records network as not audited.
 */
public data class SandboxNetwork(
    public val outbound: Outbound,
    public val loopback: Boolean = true,
) {
    public val audited: Boolean get() = outbound != Outbound.Open

    /** Where outbound connections may go. */
    public enum class Outbound {
        /** Anywhere: a process outside any attempt, the sign in of a runner's agent home or a merge risk reviewer. */
        Open,

        /**
         * Only to the loopback interface (m5-33): every other outbound connection is denied. Behind the attempt's
         * network proxy, which listens there and allows the hosts of its allow list only, the proxy is the one way out;
         * with no proxy running, a check of a merge check or a hook after the attempt for example, there is none.
         * Needs [loopback], or nothing reaches the proxy.
         */
        Loopback,
    }

    public companion object {
        /** The rule of a process outside any attempt: outbound open, loopback allowed, not audited. */
        public val BEFORE_PROXY: SandboxNetwork = SandboxNetwork(Outbound.Open, loopback = true)

        /** The rule of a process behind the attempt's network proxy (m5-33): outbound only to loopback, audited. */
        public val PROXY: SandboxNetwork = SandboxNetwork(Outbound.Loopback, loopback = true)

        /**
         * The rule of a process of an attempt in the sandbox with no network proxy running (review round 1 of #277): the
         * same as [PROXY], outbound only to loopback, so no process of an attempt ever gets open outbound.
         */
        public val CLOSED: SandboxNetwork = PROXY
    }
}

/**
 * What a sandboxed process may do (m5-18), built in the core and only rendered and applied by a [Sandbox]. Every path is
 * a real path. The rules, in order of strength:
 *
 * - Reads are allowed but inside [closed] folders, the home folder, where only [writable], [readable], [readOnly] and
 *   [exceptions] are readable (the middle read rule decided on 2026-11-28). Every folder of [metadata], the ancestors of
 *   an allowed path, gives its metadata only, so `getcwd` and `realpath` work.
 * - Writes are allowed only under [writable], never under [readOnly] or [unwritable]. A path of [unwritable] is denied
 *   every write and opened to no read (Loop-252): a runner's config, which its own folder already makes readable, so a
 *   link at a config name never opens its target to reading.
 * - [denied] is unreadable and unwritable whatever allows it, but for the attempt's own [exceptions], which are readable
 *   again, and writable again when also under [writable] and not under [readOnly] (the attempt's settings file).
 * - [secrets] is unreadable and unwritable whatever any other rule says, the [exceptions] included.
 * - The [pinned] folders stay where they are whatever any other rule says (m5-23): nothing deletes, renames or makes
 *   the entry itself, so no process moves its workspace away and leaves a link in its place, while what they hold stays
 *   as the rules above say. Only literal paths.
 * - Of the writes on a path of [locks], a runtime's lock entry, only the making, removal, renaming and dates of the
 *   entry are allowed, never its mode, flags, ACL, owner, extended attributes or data (Loop-300): a process could set
 *   an ACL or a flag no rename or `rmdir` can pass, and keep the runtime from its lock.
 * - The [deniedExecutables] never run, the [deniedOperations] are always refused, and of the mach services only
 *   [machServices] can be looked up. Signals reach only processes of the same sandbox, and only theirs can be inspected.
 * - Of the Unix sockets only those of [unixSockets] can be connected to, by their literal path. [network] says the rest.
 * - The terminal devices, `/dev/ttys*`, are neither readable nor writable whatever allows them (#408), so no process
 *   reads what is typed in the owner's terminal windows. [pseudoTerminal] makes `/dev/ptmx` writable and lets the sandbox
 *   read and write only the `/dev/ttys*` pseudo terminals created inside it (under Seatbelt, those carrying the kernel's
 *   `com.apple.sandbox.pty` extension, #405), never the owner's terminal windows or another sandbox's pseudo terminals;
 *   the process still starts in a new session with no controlling terminal. A terminal the process inherits, as the
 *   owner's sign in does, keeps working.
 * - [otherProcesses] lets the process inspect and signal every process outside its sandbox too (m5-26): `xcodebuild
 *   test` watches the test host a simulator started, and stops it. Only a check that holds a resource whose provider
 *   asks for it gets it, an iOS simulator, whose checks already run host commands outside the profile (open question 11).
 * - [silentRead], [silentWrite] and [silentMachServices] are fixed system noise (gh:334): reads under a [closed] folder,
 *   writes and mach lookups the rules above deny anyway, which macOS frameworks, the JVM or a shell try on every run. A
 *   silent denial is blocked, never reported, so it never shows in [SandboxedCommand.denials]. A silent entry never
 *   opens or closes anything: a silent read applies only where a [closed] folder matches too (review of #338), it sits
 *   right after the broad deny it quiets, and every later rule still wins, so an
 *   allow opens it as before, and a path also in [secrets] or [denied], a `sandbox.deny_read` path for example, stays
 *   denied and reported. A provider may ignore the three fields: it then still denies those operations and reports them.
 */
public data class SandboxProfile(
    public val writable: List<SandboxPath> = emptyList(),
    public val readable: List<SandboxPath> = emptyList(),
    public val readOnly: List<SandboxPath> = emptyList(),
    public val closed: List<SandboxPath> = emptyList(),
    public val denied: List<SandboxPath> = emptyList(),
    public val exceptions: List<SandboxPath> = emptyList(),
    public val secrets: List<SandboxPath> = emptyList(),
    public val metadata: List<String> = emptyList(),
    public val deniedExecutables: List<SandboxPath> = emptyList(),
    public val deniedOperations: List<String> = emptyList(),
    public val machServices: List<String> = emptyList(),
    public val unixSockets: List<String> = emptyList(),
    public val network: SandboxNetwork = SandboxNetwork.BEFORE_PROXY,
    public val pseudoTerminal: Boolean = false,
    public val pinned: List<SandboxPath> = emptyList(),
    public val otherProcesses: Boolean = false,
    public val unwritable: List<SandboxPath> = emptyList(),
    public val locks: List<SandboxPath> = emptyList(),
    public val silentRead: List<SandboxPath> = emptyList(),
    public val silentWrite: List<SandboxPath> = emptyList(),
    public val silentMachServices: List<String> = emptyList(),
)

/**
 * What a runner's runtime needs inside the sandbox (m5-18), declared by the runner and read by the core when it builds
 * the agent's and the reviewer's profiles: its [stateFolders], writable, the files of its [login], readable, whether it
 * needs a [pseudoTerminal], and the [machServices] it looks up. No profile reads the login keychain, whatever a runner
 * needs (the spec's open question 12, decided 2026-12-03): a runtime that keeps its login in a keychain gets a
 * keychain of its own in its agent home.
 *
 * A runtime with an agent home of Loop's (m5-19, Claude Code's) declares it as [home]: readable whole, also where Loop
 * denies the folder that holds it (`LOOP_HOME`), and writable only at its [stateFolders] and [stateFiles]. A state file
 * is writable by prefix, so the runtime can write it through a temporary file beside it (`.claude.json.tmp.<pid>.<id>`)
 * and rename it. Its [config], what the runtime loads as config, instructions or code, is never writable, whatever
 * else allows it, since the home is shared by every attempt and the reviewer.
 *
 * Its [stateLocks] are lock entries the runtime makes and removes beside its config (Loop-300): Claude Code takes a lock
 * with `mkdir` of a folder, `.storage-write.lock` before it saves its login. Each is writable by its literal path only,
 * the entry itself, never what it holds or a name beside it, and named by the real path of its folder and its own name
 * as written, so a link a process put at that name is named itself, never followed to its target.
 * Of the writes on the entry only its making, removal, renaming and dates are allowed ([SandboxProfile.locks]).
 *
 * The [hosts] are those the runtime reaches over the network, its model API and its login's token refresh, which the
 * attempt's network proxy allows for the runner's processes (m5-33). Each is a host name, or `*.` and a name for every
 * name under it.
 *
 * The [unixSockets] are the system's sockets the runtime connects to, beside the attempt's broker socket, which stays the
 * only socket of Loop's a profile reaches (m5-21): Codex resolves its model API's name through the DNS resolver's socket
 * `/private/var/run/mDNSResponder`. Each by its real path, connected to by that literal path.
 */
public data class SandboxNeeds(
    public val stateFolders: List<Path> = emptyList(),
    public val login: List<Path> = emptyList(),
    public val pseudoTerminal: Boolean = false,
    public val machServices: List<String> = emptyList(),
    public val home: Path? = null,
    public val stateFiles: List<Path> = emptyList(),
    public val config: List<Path> = emptyList(),
    public val hosts: List<String> = emptyList(),
    public val unixSockets: List<Path> = emptyList(),
    public val stateLocks: List<Path> = emptyList(),
) {
    public companion object {
        /** A runtime that needs nothing beyond the attempt's own paths. */
        public val NONE: SandboxNeeds = SandboxNeeds()
    }
}

/**
 * The sandbox of a runner's processes (m5-19), handed to the runner by the host when the workflow's `sandbox.kind` is
 * not `none` ([RunnerProvider.create]). The host builds every profile in the core, from the workflow's `sandbox:` block,
 * the deny list, the attempt and what the runner declares ([RunnerProcess]); the runner only starts its process wrapped
 * by [sandbox] under the profile it gets, and reports the denials the sandbox hands back.
 */
public interface RunnerSandbox {
    /** The sandbox every process of the runner is wrapped by. */
    public val sandbox: Sandbox

    /**
     * `LOOP_HOME`, under which a runner keeps the agent home of its runtime, a folder of Loop's outside every workspace
     * (Claude Code's `claude-code-home`, m5-19).
     */
    public val loopHome: Path

    /**
     * The host's user temporary folder, `DARWIN_USER_TEMP_DIR` on macOS, which no profile can rename or replace (m5-21):
     * where a runner keeps the folders of its issues, Codex's `loop-codex-issue-` folders for example.
     */
    public val userTemp: Path

    /**
     * The environment of one sandboxed process of the attempt [ctx], from the [env] it would get: its own temporary
     * folder [temp] as `TMPDIR`, and what the sandbox needs of the build tools (Gradle's daemon registry under the
     * workspace's `.scratch/`, for example).
     */
    public fun environment(
        ctx: AttemptContext,
        env: Map<String, String>,
        temp: Path,
    ): Map<String, String>

    /**
     * The agent's profile for one process of the attempt [ctx]: its workspace, the broker socket of its env, what it
     * needs of `LOOP_HOME`, and the runner's [process]. Throws when the profile cannot be built, which fails the start.
     */
    public fun agent(
        ctx: AttemptContext,
        process: RunnerProcess,
    ): SandboxProfile

    /**
     * The read only profile of a merge risk reviewer's process in [workspace]: no writable path but the [process]'s
     * temporary folder and the state its runtime declares. Throws when the profile cannot be built.
     */
    public fun reviewer(
        workspace: Path,
        process: RunnerProcess,
    ): SandboxProfile

    /**
     * The profile of a process the runner starts in its runtime's agent home outside any attempt, `security` unlocking
     * or reading the agent keychain for example: of the home folder only the agent home of [needs] readable, writable
     * only the state of [needs], `~/Library/Keychains` denied, never more reach than an agent. Throws when the profile
     * cannot be built.
     */
    public fun agentHome(needs: SandboxNeeds): SandboxProfile

    /**
     * Whether the agent's profile reads [path] of the home folder because the workflow opens it, `sandbox.read_home`
     * listing it or a folder above it (Loop-534: `~/.gitconfig`). False by default: the home folder stays closed.
     */
    public fun readsHome(path: Path): Boolean = false
}

/**
 * What one process of a runner brings to its profile (m5-19): its own temporary folder [temp], writable (Claude Code's
 * `TMPDIR` and `CLAUDE_CODE_TMPDIR`), what its runtime [needs], and the [files] the runner generated for it outside the
 * workspace, its settings and its MCP config, readable and never writable.
 */
public data class RunnerProcess(
    public val temp: Path,
    public val needs: SandboxNeeds = SandboxNeeds.NONE,
    public val files: List<Path> = emptyList(),
)

/**
 * The sandbox detected that its denial read for a process is incomplete (m5-38), for example a missing or failed
 * marker, an unreadable log, or denials past its cap: [denials] are those it read, in order, and the message says why
 * the read is incomplete, never a secret value. [missingStartMarker] is true when the end marker appeared without the
 * start marker, so callers or tests can tell a dropped start marker from other incomplete reads without parsing the
 * message. Thrown by [SandboxedCommand.denials]; the shared start keeps [denials] and records the denials of the
 * process as incomplete. Returning normally without this exception does not guarantee a log backed provider saw every
 * kernel denial under load.
 */
public class IncompleteDenialsException(
    message: String,
    public val denials: List<SandboxDenial>,
    public val missingStartMarker: Boolean = false,
) : RuntimeException(message)

/** A sandbox that cannot apply its profile; the message names the kind and why, never a secret value. */
public class SandboxException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
