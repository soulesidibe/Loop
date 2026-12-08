# `seatbelt` sandbox provider profile

The `seatbelt` sandbox wraps a process in a macOS Seatbelt profile with `sandbox-exec`, under the profile the core builds (`loop.core.sandbox.Profiles`), and hands back what Seatbelt denied it. This page is its plugin profile. The implementation is `SeatbeltProvider` in `plugins/sandbox-seatbelt` (`loop.sandbox.seatbelt`), registered in `META-INF/services/loop.api.SandboxProvider`.

Written 2026-12-03 in issue m5-38. Terms follow [`CONTEXT.md`](../../CONTEXT.md); the decisions behind it are in [`spec-decisions.md`](../spec-decisions.md#the-seatbelt-provider-and-the-real-probe-extension-m5-38).

## Contents

1. [Configuration](#configuration)
2. [How it runs](#how-it-runs)
3. [Denials](#denials)
4. [Limits](#limits)

## Configuration

`sandbox.kind: seatbelt` in `WORKFLOW.md` selects it; the other keys of the `sandbox:` block (`writable`, `read_only`, `read_home`, `deny_read`, `env`, `network`) feed the profile, environment, and network proxy the core builds, not the provider. Each folder of `writable` is pinned in every profile, as the workspace is: no sandboxed process deletes, renames or makes its own entry. A profile is refused while one of them is a symbolic link, so name its real path. One inside a folder the profile already writes, the workspace or the user temporary folder for example, gets no rule of its own. Claude Code (m5-19), Codex (m5-21) and the ACP runner run inside it; the `command` runner never does. Loop's own workflow names it since m5-25.

It needs macOS, `/usr/bin/sandbox-exec` and `/usr/bin/log`. Without `sandbox-exec` every wrap fails, and the start fails naming `seatbelt`.

## How it runs

For each process, the provider renders the profile in SBPL, writes it to a file mode 0600 in a `loop-seatbelt-*` folder of the host's temporary folder, which every profile of the core denies, and starts `sandbox-exec -f <file> <command>`. It refuses a profile under which that file would be writable. The file is deleted once the process's denials are read.

The render starts from `(allow default)`: writes are denied but under the writable paths, the home folder is unreadable but for its allow list, the secret paths are unreadable whatever allows them, the denied executables, the Apple Event, `open` and `launchctl submit` operations are refused, every mach lookup is denied but the runner's list, and signals and process information reach only processes of the same sandbox, every process for a profile with `otherProcesses`, which only a check holding an iOS simulator gets (m5-26). For attempts, checks, holdout checks, and hooks, outbound network is limited to loopback (m5-33): the agent and in-attempt checks, holdout checks, and approved commands reach allowed external hosts (`sandbox.network.allow` plus the runner's model API hosts) only through the per-attempt proxy on loopback, while workspace hooks and post-attempt merge-check checks run on loopback with no proxy; the merge risk reviewer and `loop sign-in` keep open outbound for their model API and login endpoints. Of the Unix sockets only those the profile lists connect, by their literal path, the attempt's broker socket for the agent. A check and a holdout check connect to none but the literal sockets a resource grants, not even one they bound in their own temporary folder (m5-40): Seatbelt matches a socket by its path at connect time and a rename keeps the listener, so any folder rule would let a check move an outside listener's socket, or a folder holding one, under it and connect. Their own temporary folder, a `loop-check-` folder of `/private/tmp`, is pinned like the workspace. Of the writes on a lock entry of the profile (`SandboxProfile.locks`, a runtime's lock folder writable by its literal path, Loop-300) only the making, removal, renaming and dates are allowed: `file-write-acl`, `file-write-flags`, `file-write-mode`, `file-write-owner`, `file-write-setugid`, `file-write-xattr` and `file-write-data` are denied on it, after every rule that allows a write, so no process sets a flag or an ACL there that an `rmdir` cannot pass. Tests that need to connect to a Unix socket cannot pass a check under this provider: Loop's own skip there and run in CI on Linux.

## Denials

Every deny rule carries a random tag of its wrap, and Seatbelt writes each denial to the unified log with that tag. The wrap waits on nothing: it notes the time, marks the start with a denial of its own, and the process starts at once. Once the process ended, the provider marks the end and reads the stored log with `log show --start`, from 5 seconds before the wrap, for the lines of the tag. It reads again until both markers show, less and less often, for up to 2 minutes. On a burst of 16 or more denials (a heuristic measured on one arm64 Mac where small reads were complete on the first read and short first reads came from bursts of 30 or more), it then performs a bounded settle re-read (1 second, doubling up to 4 seconds, strictly within 10 seconds and the read timeout) until two reads in a row agree on the denials, always returning the read with the most denials seen (and returning that best read if a settle re-read fails). Exact duplicate lines with the same timestamp, thread id and message are dropped along with `N duplicate reports` lines. Each denial comes back through the seam as a `SandboxDenial`: the operation as Seatbelt names it (`file-read-data`, `process-exec*`, `mach-lookup`, `signal`) and its target, the path, the executable, the service or the process, empty for an operation with none. The markers bound the process in the log, but they do not prove every denial between them reached the store: the returned list stays best effort and a lower bound (measured on macOS 27, a burst of denials can arrive tens of seconds after the end marker, and under heavy bursts the kernel drops lines for good with no `lossEvent`). For m5-27, an empty or complete looking Seatbelt list is never proof that nothing was denied. When the provider detects an incomplete read (either marker fails to run or never shows, `log` cannot run, or denials exceed the cap), it hands back the denials it read and they are recorded as incomplete, with the reason. The log never fails the start of a process. A live `log stream` was tried first and lost lines on a loaded machine.

## Limits

- `sandbox-exec` cannot run inside another Seatbelt profile (`sandbox_apply: Operation not permitted`), so a tool that wraps its own commands in a profile fails under this one.
- Seatbelt matches the real path of an executable: a link to a launcher of another name, a version manager's `gh` shim for example, is not stopped by the literal of the link.
- Apple marks `sandbox-exec` deprecated; the spec accepts that as a risk (open question 10).
