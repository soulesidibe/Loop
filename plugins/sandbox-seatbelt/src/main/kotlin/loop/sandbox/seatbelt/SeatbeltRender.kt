package loop.sandbox.seatbelt

import loop.api.SandboxException
import loop.api.SandboxNetwork
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile

/**
 * A [SandboxProfile] in SBPL, the language of `sandbox-exec -f` (m5-38). The profile starts from `(allow default)` and
 * adds its rules in order, since in SBPL the last rule that matches an operation wins:
 *
 * 1. Every write denied, then the [SandboxProfile.silentWrite] paths denied silently, then writes allowed under
 *    [SandboxProfile.writable].
 * 2. The [SandboxProfile.closed] folders unreadable, then the [SandboxProfile.silentRead] paths that a closed folder
 *    also matches denied silently (`require-all`, so a silent read outside every closed folder, or with none closed,
 *    denies nothing), then their allow list readable again: the writable, readable and read only paths.
 * 3. The [SandboxProfile.denied] folders unreadable and unwritable, then the [SandboxProfile.exceptions] readable again,
 *    and writable again when also writable.
 * 4. The ancestors of the allowed paths give their metadata, so `getcwd` and `realpath` work.
 * 5. The terminal devices ([TERMINALS]) neither read nor written, whatever a rule above allows, so no process reads what
 *    is typed in a terminal window of the owner (#408); their metadata stays readable, which `ttyname` needs. Then, for a
 *    profile that needs a pseudo terminal (#405), `/dev/ptmx` writable, and the `/dev/ttys*` devices carrying the
 *    kernel's `com.apple.sandbox.pty` extension readable and writable: only those created inside its own sandbox. The
 *    extension alone does not win over the deny by name, and an allow of `file-read*` does not lift a deny of
 *    `file-read-data`, so both rules name the same operations. A closed pseudo terminal takes its extension with it: a
 *    terminal that gets its number later stays closed (checked with `sandbox-exec` on macOS 27, 2026-12-29).
 *    `/dev/tty`, the process's own controlling terminal, is unreadable too, silently where its write is silent, but for a
 *    profile that writes it or makes pseudo terminals: those processes run in a session of their own, where it is never
 *    the owner's.
 * 6. The [SandboxProfile.readOnly] and [SandboxProfile.unwritable] paths unwritable (only the read only ones are
 *    readable again in step 2), then the [SandboxProfile.secrets] unreadable and unwritable,
 *    whatever any rule above says, then the [SandboxProfile.pinned] entries neither deleted, renamed nor made
 *    (`file-write-unlink` and `file-write-create` on their literal path), so a writable workspace stays in its place,
 *    then of the [SandboxProfile.locks] only the making, removal, renaming and dates allowed (Loop-300).
 * 7. The denied executables, the denied operations, every mach lookup but the listed services (the
 *    [SandboxProfile.silentMachServices] denied silently in between), every signal but to
 *    the same sandbox, and the information of every process outside the same sandbox, so `lsof` lists no listener of
 *    the machine (#202). The arguments and environment of a process are a sysctl read (`KERN_PROCARGS2`), not a
 *    `process-info` one, so `kern.procargs` is denied too (review round 2 of #277): a process cannot read another
 *    sandbox's, another attempt's broker token or proxy secret for example, while it still reads its own and those of
 *    its own sandbox (checked with `sandbox-exec` on macOS 27, 2026-12-05). A profile with
 *    [SandboxProfile.otherProcesses] signals and inspects every process (m5-26).
 * 8. The network: outbound open, or only to loopback (m5-33), behind the attempt's network proxy or with none, every
 *    outbound connection to an IP address denied but to the loopback interface, where the proxy listens, an allow of
 *    `network-outbound` last; loopback allowed; and of the Unix sockets only the listed ones.
 *
 * Every reported deny rule carries `(with message "<tag>")`, which Seatbelt appends to each denial it writes to the
 * unified log, so the provider finds the denials of one wrapped process among those of every other sandbox of the
 * machine. A silent rule carries `(with no-report)` and no tag instead (gh:334): Seatbelt blocks the operation and writes
 * nothing to the log. Each sits right after the broad deny it quiets and before every allow, so a later allow or a later
 * reported deny, the secrets' for example, still wins (last rule wins, checked with `sandbox-exec` on macOS 27,
 * 2026-12-10). A rule with an empty list is left out: an SBPL rule with no filter applies to every path.
 */
internal object SeatbeltRender {
    private val OPERATION = Regex("[a-z][a-z0-9*-]*")
    private val TAG = Regex("[A-Za-z0-9:_-]+")
    private const val OWN_PTY = "(require-all (regex #\"^/dev/ttys[0-9]+$\") (extension \"com.apple.sandbox.pty\"))"

    /** The names of both ends of every terminal: `/dev/ttys004` of a window, `/dev/ttyp0` and `/dev/ptyp0` of the old BSD pairs. */
    private const val TERMINALS = "(regex #\"^/dev/[pt]ty[p-w][0-9a-f]+$\")"

    /** The controlling terminal of the process that opens it. */
    private const val OWN_TERMINAL = "/dev/tty"
    private const val LOOPBACK = "\"localhost:*\""

    /** What a lock entry's rule refuses (Loop-300): all of a write but `mkdir`, `rmdir`, a rename and `utimes`. */
    private const val LOCK_DENIED =
        "file-write-acl file-write-flags file-write-mode file-write-owner file-write-setugid file-write-xattr file-write-data"

    /**
     * [profile] in SBPL, each deny rule tagged with [tag] when [report] is true, or carrying `(with no-report)` when
     * [report] is false so Seatbelt enforces the exact same denials without writing to the unified log. Throws
     * [SandboxException] on a text SBPL cannot hold.
     */
    fun render(
        profile: SandboxProfile,
        tag: String,
        report: Boolean = true,
    ): String {
        if (report && !TAG.matches(tag)) throw SandboxException("the seatbelt sandbox cannot tag its rules with \"$tag\"")
        val with = if (report) "(with message ${string(tag)})" else "(with no-report)"
        val writable = filters(profile.writable)
        val rules =
            mutableListOf(
                "(version 1)",
                ";; Loop's Seatbelt profile for one process (m5-38), rendered from the core's profile.",
                "(allow default)",
            )

        fun allow(
            operations: String,
            filters: String,
        ) {
            if (filters.isNotEmpty()) rules += "(allow $operations $filters)"
        }

        fun deny(
            operations: String,
            filters: String,
        ) {
            if (filters.isNotEmpty()) rules += "(deny $operations $filters $with)"
        }

        fun silent(
            operations: String,
            filters: String,
        ) {
            if (filters.isNotEmpty()) rules += "(deny $operations $filters (with no-report))"
        }

        rules += "(deny file-write* $with)"
        silent("file-write*", filters(profile.silentWrite))
        allow("file-write*", writable)

        val closed = filters(profile.closed)
        deny("file-read*", closed)
        val silentRead = filters(profile.silentRead)
        if (closed.isNotEmpty() &&
            silentRead.isNotEmpty()
        ) {
            silent("file-read*", "(require-all (require-any $closed) (require-any $silentRead))")
        }
        allow("file-read*", filters(profile.writable + profile.readable + profile.readOnly))

        deny("file-read* file-write*", filters(profile.denied))
        val exceptions = filters(profile.exceptions)
        allow("file-read*", exceptions)
        if (exceptions.isNotEmpty() && writable.isNotEmpty()) {
            rules += "(allow file-write* (require-all (require-any $exceptions) (require-any $writable)))"
        }

        allow("file-read-metadata", profile.metadata.joinToString(" ") { "(literal ${string(it)})" })
        deny("file-read-data file-write*", TERMINALS)
        if (profile.pseudoTerminal) {
            allow("file-write*", "(literal \"/dev/ptmx\")")
            allow("file-read-data file-write*", OWN_PTY)
        } else if (profile.writable.none { it.path == OWN_TERMINAL }) {
            val terminal = "(literal ${string(OWN_TERMINAL)})"
            val quiet = profile.silentWrite.any { it.path == OWN_TERMINAL }
            if (quiet) silent("file-read-data", terminal) else deny("file-read-data", terminal)
        }

        deny("file-write*", filters(profile.readOnly + profile.unwritable))
        deny("file-read* file-write*", filters(profile.secrets))
        deny("file-write-unlink file-write-create", filters(profile.pinned))
        deny(LOCK_DENIED, filters(profile.locks))

        deny("process-exec*", filters(profile.deniedExecutables))
        if (profile.deniedOperations.isNotEmpty()) rules += "(deny ${profile.deniedOperations.joinToString(" ") { operation(it) }} $with)"
        rules += "(deny mach-lookup $with)"
        silent("mach-lookup", globalNames(profile.silentMachServices))
        allow("mach-lookup", globalNames(profile.machServices))
        rules += "(deny signal $with)"
        rules += "(allow signal (target same-sandbox))"
        rules += "(deny process-info* $with)"
        rules += "(allow process-info* (target same-sandbox))"
        if (!profile.otherProcesses) rules += "(deny sysctl-read (sysctl-name-prefix \"kern.procargs\") $with)"
        if (profile.otherProcesses) {
            rules += "(allow signal (target others))"
            rules += "(allow process-info*)"
        }

        when (profile.network.outbound) {
            SandboxNetwork.Outbound.Open -> rules += "(allow network-outbound (remote ip))"
            SandboxNetwork.Outbound.Loopback -> rules += "(deny network-outbound (remote ip) $with)"
        }
        if (profile.network.loopback) {
            rules += "(allow network* (remote ip $LOOPBACK))"
            rules += "(allow network* (local ip $LOOPBACK))"
        } else {
            rules += "(deny network* (remote ip $LOOPBACK) $with)"
        }
        rules += "(deny network-outbound (remote unix-socket) $with)"
        allow("network-outbound", profile.unixSockets.joinToString(" ") { "(remote unix-socket (path-literal ${string(it)}))" })
        if (profile.network.outbound == SandboxNetwork.Outbound.Loopback && profile.network.loopback) {
            // Only to loopback, the loopback interface, where the proxy listens, needs an allow of network-outbound itself, last:
            // with sandbox-exec on macOS 27, an allow of network* never lifts the deny of network-outbound above, and a
            // later deny of network-outbound, the unix sockets' above, denies loopback again (checked 2026-12-05).
            rules += "(allow network-outbound (remote ip $LOOPBACK))"
        }
        return rules.joinToString("\n", postfix = "\n")
    }

    /** The SBPL filters of [paths], in order, separated by a space; empty for no path. */
    private fun filters(paths: List<SandboxPath>): String =
        paths.joinToString(" ") { path ->
            val kind =
                when (path.match) {
                    Match.Literal -> "literal"
                    Match.Subpath -> "subpath"
                    Match.Prefix -> "prefix"
                }
            "($kind ${string(path.path)})"
        }

    /** The SBPL filters of the mach services [names], in order, separated by a space; empty for none. */
    private fun globalNames(names: List<String>): String = names.joinToString(" ") { "(global-name ${string(it)})" }

    /** [text] as an SBPL string: a quote and a backslash escaped, a control character refused. */
    fun string(text: String): String {
        if (text.any { it < ' ' || it == '\u007f' }) {
            throw SandboxException(
                "the seatbelt sandbox cannot write a control character in a rule: ${text.replace(Regex("\\p{Cntrl}"), "?")}",
            )
        }
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    /** [name] as an SBPL operation, refused unless it is one word such as `lsopen` or `file-read*`. */
    private fun operation(name: String): String {
        if (!OPERATION.matches(
                name,
            )
        ) {
            throw SandboxException("the seatbelt sandbox cannot deny the operation \"$name\", which is not one word")
        }
        return name
    }
}
