# `seatbelt` sandbox provider profile

The `seatbelt` sandbox wraps a process in a macOS Seatbelt profile with `sandbox-exec`, under the profile the core builds (`loop.core.sandbox.Profiles`), and hands back what Seatbelt denied it. This page is its plugin profile. The implementation is `SeatbeltProvider` in `plugins/sandbox-seatbelt` (`loop.sandbox.seatbelt`), registered in `META-INF/services/loop.api.SandboxProvider`.

Written 2026-12-03 in issue m5-38. Terms follow [`CONTEXT.md`](../../CONTEXT.md); the decisions behind it are in [`spec-decisions.md`](../spec-decisions.md#the-seatbelt-provider-and-the-real-probe-extension-m5-38).

## Contents

1. [Configuration](#configuration)
2. [How it runs](#how-it-runs)
3. [Denials](#denials)
4. [Limits](#limits)

## Configuration

`sandbox.kind: seatbelt` in `WORKFLOW.md` selects it; the other keys of the `sandbox:` block (`writable`, `read_only`, `read_home`, `deny_read`) feed the profile the core builds, not the provider. No runner runs inside it before its own slice (m5-19, m5-21, m5-22), and Loop's own workflow names it from m5-25.

It needs macOS, `/usr/bin/sandbox-exec` and `/usr/bin/log`. Without `sandbox-exec` every wrap fails, and the start fails naming `seatbelt`.

## How it runs

For each process, the provider renders the profile in SBPL, writes it to a file mode 0600 in a `loop-seatbelt-*` folder of the host's temporary folder, which every profile of the core denies, and starts `sandbox-exec -f <file> <command>`. It refuses a profile under which that file would be writable. The file is deleted once the process's denials are read.

The render starts from `(allow default)`: writes are denied but under the writable paths, the home folder is unreadable but for its allow list, the secret paths are unreadable whatever allows them, the denied executables, the Apple Event, `open` and `launchctl submit` operations are refused, every mach lookup is denied but the runner's list, and signals and process information reach only processes of the same sandbox. Outbound network stays open until the proxy (m5-33), loopback always allowed.

## Denials

Every deny rule carries a random tag of its wrap. Seatbelt writes each denial to the unified log with that tag, and the provider reads them with `log stream`, started before the process and stopped after its end, between two marker denials that prove the stream saw the whole run. Each marker shows in about half a second on an idle Mac. The provider waits up to 30 seconds for the start marker, for a machine a simulator boot keeps busy, and up to 3 minutes for the end marker, for a `log stream` that lags behind a loaded machine, marking again until it shows, less and less often. Each comes back through the seam as a `SandboxDenial`: the operation as Seatbelt names it (`file-read-data`, `process-exec*`, `mach-lookup`, `signal`) and its target, the path, the executable, the service or the process, empty for an operation with none. When the stream misses a marker, the denials are reported unknown, never as none, and the message says how many marks were tried and how many lines `log stream` printed.

## Limits

- `sandbox-exec` cannot run inside another Seatbelt profile (`sandbox_apply: Operation not permitted`), so a tool that wraps its own commands in a profile fails under this one.
- Seatbelt matches the real path of an executable: a link to a launcher of another name, a version manager's `gh` shim for example, is not stopped by the literal of the link.
- Apple marks `sandbox-exec` deprecated; the spec accepts that as a risk (open question 10).
