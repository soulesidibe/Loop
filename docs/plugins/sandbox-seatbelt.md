# `seatbelt` sandbox provider profile

The `seatbelt` sandbox wraps a process in a macOS Seatbelt profile with `sandbox-exec`, under the profile the core builds (`loop.core.sandbox.Profiles`), and hands back what Seatbelt denied it. This page is its plugin profile. The implementation is `SeatbeltProvider` in `plugins/sandbox-seatbelt` (`loop.sandbox.seatbelt`), registered in `META-INF/services/loop.api.SandboxProvider`.

Written 2026-12-03 in issue m5-38. Terms follow [`CONTEXT.md`](../../CONTEXT.md); the decisions behind it are in [`spec-decisions.md`](../spec-decisions.md#the-seatbelt-provider-and-the-real-probe-extension-m5-38).

## Contents

1. [Configuration](#configuration)
2. [How it runs](#how-it-runs)
3. [Denials](#denials)
4. [Limits](#limits)

## Configuration

`sandbox.kind: seatbelt` in `WORKFLOW.md` selects it; the other keys of the `sandbox:` block (`writable`, `read_only`, `read_home`, `deny_read`, `env`, `network`) feed the profile, environment, and network proxy the core builds, not the provider. Each folder of `writable` is pinned in every profile, as the workspace is: no sandboxed process deletes, renames or makes its own entry. A profile is refused while one of them is a symbolic link, so name its real path. One inside a folder the profile already writes, the workspace or the user temporary folder for example, gets no rule of its own. Claude Code (m5-19), Codex (m5-21) and the ACP runner run inside it; the `command` runner never does. So does the git Loop runs for itself in a workspace, in the git profile (Loop-302): a filter or merge driver of the clone's config runs there, never as the operator. Git in the project, in Loop's temporary repositories, and the import's fetch stay host side. Loop reads an exit of 65 (the profile cannot be read or parsed) or 71 (the exec failed) with a `sandbox-exec:` line on stderr as the wrapper's failure, never as git's answer. Loop's own workflow names it since m5-25.

It needs macOS, `/usr/bin/sandbox-exec` and `/usr/bin/log`. Without `sandbox-exec` every wrap fails, and the start fails naming `seatbelt`.

## How it runs

For each process, the provider renders the profile in SBPL, writes it to a file mode 0600 in a `loop-seatbelt-*` folder of the host's temporary folder, which every profile of the core denies, and starts `sandbox-exec -f <file> <command>`. It refuses a profile under which that file would be writable. The file is deleted once the process's denials are read.

The render starts from `(allow default)`: writes are denied but under the writable paths, the home folder is unreadable but for its allow list, the secret paths are unreadable whatever allows them, the denied executables, the Apple Event, `open` and `launchctl submit` operations are refused, every mach lookup is denied but the runner's list, and signals and process information reach only processes of the same sandbox, every process for a profile with `otherProcesses`, which only a check holding an iOS simulator gets (m5-26). No profile opens a terminal device by its name, to read or to write (#408): see [Terminal devices](#terminal-devices). Right after the broad deny of reads, of writes and of mach lookups, and before any allow of the same operation, come the profile's silent entries, see [Silent denials](#silent-denials). For attempts, checks, holdout checks, and hooks, outbound network is limited to loopback (m5-33): the agent and in-attempt checks, holdout checks, and approved commands reach allowed external hosts (`sandbox.network.allow` plus the runner's model API hosts) only through the per-attempt proxy on loopback, while workspace hooks and post-attempt merge-check checks run on loopback with no proxy; the merge risk reviewer and `loop sign-in` keep open outbound for their model API and login endpoints. Of the Unix sockets only those the profile lists connect, by their literal path, the attempt's broker socket for the agent. A check and a holdout check connect to none but the literal sockets a resource grants, not even one they bound in their own temporary folder (m5-40): Seatbelt matches a socket by its path at connect time and a rename keeps the listener, so any folder rule would let a check move an outside listener's socket, or a folder holding one, under it and connect. Their own temporary folder, a `loop-check-` folder of `/private/tmp`, is pinned like the workspace. Of the writes on a lock entry of the profile (`SandboxProfile.locks`, a runtime's lock folder writable by its literal path, Loop-300) only the making, removal, renaming and dates are allowed: `file-write-acl`, `file-write-flags`, `file-write-mode`, `file-write-owner`, `file-write-setugid`, `file-write-xattr` and `file-write-data` are denied on it, after every rule that allows a write, so no process sets a flag or an ACL there that an `rmdir` cannot pass. Tests that need to connect to a Unix socket cannot pass a check under this provider: Loop's own skip there and run in CI on Linux.

## Denials

Every reported deny rule carries a random tag of its wrap, and Seatbelt writes each denial to the unified log with that tag. A silent rule carries none, see [Silent denials](#silent-denials). Wrapping with `recordDenials = false` renders every deny rule with `(with no-report)` instead of a tag, keeping the same enforcement without writing to the unified log. The wrap waits on nothing: it notes the time, marks the start with a denial of its own, and the process starts at once. Once the process ended, the provider marks the end and reads the stored log with `log show --start`, from 5 seconds before the wrap, for the lines of the tag. It reads again until both markers show, less and less often, for up to 2 minutes (or at most 30 seconds after the end marker appears without the start marker, capped by the 2 minute timeout). It then performs a bounded settle re-read (1 second, doubling up to 4 seconds, strictly within 10 seconds and the read timeout) until two reads in a row agree on the denials, always returning the read with the most denials seen (and returning that best read if a settle re-read fails). Until #334 (2026-12-10) the settle ran only on a burst of 16 or more denials, a heuristic measured on one arm64 Mac where small reads were complete on the first read. Fixed noise pushed nearly every run past 16 then; once it became silent, a hook of 3 denials lost 2 of them on the macOS 26 CI runner, then an agent turn lost its one denial, which its first complete read did not show yet. So every read now settles, at about 1 to 2 seconds more per process, denials or not. Exact duplicate lines with the same timestamp, thread id and message are dropped along with `N duplicate reports` lines. Each denial comes back through the seam as a `SandboxDenial`: the operation as Seatbelt names it (`file-read-data`, `process-exec*`, `mach-lookup`, `signal`) and its target, the path, the executable, the service or the process, empty for an operation with none. The markers bound the process in the log, but they do not prove every denial between them reached the store: the returned list stays best effort and a lower bound (measured on macOS 27, a burst of denials can arrive tens of seconds after the end marker, and under heavy bursts the kernel drops lines for good with no `lossEvent`). For m5-27, an empty or complete looking Seatbelt list is never proof that nothing was denied. When the provider detects an incomplete read (either marker fails to run or never shows, `log` cannot run, or denials exceed the cap), it hands back the denials it read and they are recorded as incomplete, with the reason. When Loop stops waiting for a read, the provider hands back the denials it read until then in the same way. The log never fails the start of a process. A live `log stream` was tried first and lost lines on a loaded machine.

### Terminal devices

Each terminal window has a device, for example `/dev/ttys004`. Every profile denies `file-read-data` and `file-write*` on these devices, and on the old names `/dev/ttyp0` and `/dev/ptyp0` (#408). So a sandboxed process cannot read what you type in a terminal window, and cannot write to that window. The metadata of a device stays readable, because `ttyname` needs it.

A profile with `pseudoTerminal` can make a pseudo terminal through `/dev/ptmx`. It reads and writes only the devices that have the `com.apple.sandbox.pty` extension of the kernel (#405). The kernel gives this extension to a pseudo terminal that a process of the same sandbox made. A terminal of another sandbox stays closed.

`/dev/tty` names the controlling terminal of the process that opens it:

- **Check, holdout check and hook:** the profile opens `/dev/tty`. These processes run in a session of their own, so `/dev/tty` never names your terminal.
- **Profile with `pseudoTerminal`:** the process can read `/dev/tty`, for the same reason.
- **Every other profile:** `/dev/tty` is closed. The denial is [silent](#silent-denials). If you put `/dev/tty` in `sandbox.writable`, the process can also read it.

Two other devices stay readable, and neither is a terminal window: `/dev/console`, and `/dev/ptmx`, which makes a new pseudo terminal.

A process can use a terminal that it gets from the process that starts it. `loop sign-in` gives your terminal to the login program in this way. The program reads its standard input, but cannot open the terminal again by its name.

### Silent denials

A silent denial is blocked, never reported (#334, 2026-12-10). Every core profile (agent, reviewer, check, holdout check, hook, git and the agent home, so `loop sign-in` too) carries the same list of fixed macOS noise in `SandboxProfile.silentRead`, `silentWrite` and `silentMachServices`, and the provider renders each entry as `(deny <operation> <filters> (with no-report))`. The process still gets `Operation not permitted`, but the line never reaches the unified log, so the process's denial list, its `sandbox_denied` events, the cap of 1000 denials and `loop sign-in --show-denials` never see it. Why: macOS tools make these reads and lookups on every start and work without them, and their volume fills the cap and hides the denials worth reading. Measured on macOS 27 on 2026-12-10, a real agent run went from 118,051 reported denials to 4,494 (projected from that run's log); git reading `.CFUserTextEncoding` alone gave 96,205.

| Entry | Operation | What triggers it |
|---|---|---|
| `~/.CFUserTextEncoding` | read | git, java and `security` as they start |
| `~/Library/Preferences/.GlobalPreferences.plist`, `.GlobalPreferences_m.plist`, and the prefix `~/Library/Preferences/ByHost/.GlobalPreferences.` | read | `xcodebuild`, java, `simctl`, `git-remote-http` |
| `~/Library/Preferences/com.apple.dt.Xcode.plist`, `com.apple.dt.xcodebuild.plist` | read | `xcodebuild` |
| `~/Library/Internet Plug-Ins` | read | java |
| `/dev/tty` | write, and read where [the profile closes it](#terminal-devices) | `sh`, bash and zsh as they start |
| `com.apple.SystemConfiguration.configd` | mach lookup | java, `git-remote-http` |
| `com.apple.DiskArbitration.diskarbitrationd` | mach lookup | `simctl`, java, `java_home` |
| `com.apple.CoreServices.coreservicesd` | mach lookup | `simctl`, java |

The list holds only high volume entries, at least 100 in that run or in `CheckBuildSeatbeltTest`. The lookups every process makes about once, `com.apple.analyticsd`, `com.apple.system.notification_center` and `com.apple.system.opendirectoryd.libinfo`, stay reported.

A silent entry never opens or closes anything. A silent read applies only where a closed folder matches too, `(require-all (require-any <closed>) (require-any <silent reads>))`, and the profiles drop a silent read whose link leads out of the real home. Each silent rule sits right after the broad deny of its operation and before every allow of it, and in SBPL the last rule that matches wins, so every later rule still wins. A path of the holdout folder, a secret folder or file, Loop's keychain file, `~/Library/Keychains`, a denied folder or `sandbox.deny_read` stays a reported denial even where it covers a silent path, and no silent entry matches one of them (`ProfilesTest`). An allow still allows: the `/dev/tty` of a check or a hook, the `configd` and `coreservicesd` of Codex or of a check holding an iOS simulator. A provider may ignore the three fields: it then still denies them and reports them. The cost: a runtime that one day needs a silent entry fails with no denial to point at, in its `sandbox_denied` events or in `loop sign-in --show-denials`. When a runtime fails to start and no denial explains it, check this list first; the fix is an allow in its profile, which wins over the silent rule. Other noise stays reported, such as java's `file-read-metadata` of `~/Library/Keychains` and the CoreSimulator lookups of `simctl`.

## Limits

- `sandbox-exec` cannot run inside another Seatbelt profile (`sandbox_apply: Operation not permitted`), so a tool that wraps its own commands in a profile fails under this one.
- Seatbelt matches the real path of an executable: a link to a launcher of another name, a version manager's `gh` shim for example, is not stopped by the literal of the link.
- Apple marks `sandbox-exec` deprecated; the spec accepts that as a risk (open question 10).
- The checkout of a new clone runs in the git profile, which has no network and does not write the project's `.git/lfs`, so a git lfs smudge cannot fetch there: lfs files stay pointers until the agent fetches them.
