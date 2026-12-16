# Loop in the Claude Code status line

`loop status --line` prints one short line about a project: what runs, what waits for you and what the project spent today. It is made for the status line of Claude Code, so you see Loop while you work, on your machine or over SSH.

Written 2026-12-15 in issue op-06 (#257). Terms follow [`CONTEXT.md`](../CONTEXT.md). The decisions are in the parent spec, [`.loop/specs/loop-op.md`](../.loop/specs/loop-op.md).

## Contents

1. [The line](#the-line)
2. [How fast it is](#how-fast-it-is)
3. [Claude Code config](#claude-code-config)
4. [Over SSH](#over-ssh)

## The line

```sh
$ loop status --line /Users/me/projects/app/WORKFLOW.md
Loop: 1 running, 2 waiting for you, $0.50 of $20.00 today
```

- **Running** is the number of attempts the live run runs now, counted as `loop status` counts them. With no live run the line says `no run`: waits still wait without a run.
- **Waiting for you** counts the waits for an approval not yet decided, the questions not yet answered and the pending mid-run approval requests, a request denied at its deadline or one a guard still checks left out, as `waiting_for_you` of the operator's MCP server does. `loop status` and the `waits` tool of [`loop operator mcp`](operator-mcp.md) say which ones.
- **Spend today** is what the project's finished attempts spent in the last 24 hours, in dollars, followed by `of` and `budgets.per_day_usd` when the workflow sets it. A running attempt counts once it ends, as in `spend_today`.

It only reads, like `loop operator mcp`. It opens the store read only, so it creates and migrates nothing: a missing store, or one of an older schema that only `loop run` migrates, fails with exit 3 and a line on stderr. It reads no tracker and needs no credential. Like `loop status`, and unlike `loop operator mcp`, it has no attempt guard: it shows nothing an agent cannot already read with `loop status`.

The line goes through the project's redactor, as everything `loop status` prints does. Exit codes: 0 the line was printed, 1 the workflow does not load, 2 a usage error (`--line` takes no `--full-ids` and no `--live-runs`), 3 the store or the run file cannot be read.

## How fast it is

Measured on 2026-12-15 on an Apple silicon Mac, seven runs each, through the installed launcher:

| Store | `loop status --line` | `loop status` |
|---|---|---|
| Empty, a live run | 2.6 s to 3.3 s | 2.8 s to 3.0 s |
| 1,000,003 events, 5,000 ledger rows (272 MB), a live run with 3 running attempts, 10 waits | 2.9 s to 3.9 s | 7.4 s to 9.3 s |

The limit: **under 5 seconds** on a store of a million events. Reading the store adds about 0.7 s on that store: the line reads only the starts and ends of attempts, never the turns and usage that make most of a store. The rest is the startup that every command which opens the store pays, mostly loading SQLite's native library. Over SSH, add the time of the connection.

A status line should print at once, so the config below prints the line saved by the last run and refreshes it in the background when it is older than 30 seconds. The line is then at most about half a minute late, and Claude Code never waits on Loop.

## Claude Code config

Save this script as `~/.claude/loop-status-line.sh` and make it executable (`chmod +x ~/.claude/loop-status-line.sh`). Set `WORKFLOW` to the absolute path of the project's `WORKFLOW.md`, and `LOOP` to the full path of the launcher when Claude Code does not find `loop` on its `PATH` (`~/.local/bin/loop` after the one line installer).

```sh
#!/bin/sh
# Prints the last Loop status line at once, and refreshes it in the background when it is older than 30 seconds.
WORKFLOW=/Users/me/projects/app/WORKFLOW.md
LOOP=loop
cat > /dev/null # Claude Code sends the session as JSON on stdin; the line does not use it.
# One cache per workflow, named by a short hash of its path, so two projects never share a line.
cache="${TMPDIR:-/tmp}/loop-status-line-$(printf '%s' "$WORKFLOW" | shasum | cut -c1-12).txt"
# older FILE SECONDS exits 0 when FILE is missing or was last changed more than SECONDS ago.
older() { perl -e 'exit(-f $ARGV[0] && time - (stat _)[9] <= $ARGV[1] ? 1 : 0)' "$1" "$2"; }
# The try file marks the last refresh started, so at most one starts every 30 seconds. Only a refresh that succeeds
# replaces the line, through a temporary file of this process, so the line's age is when Loop last answered.
if older "$cache" 30 && older "$cache.try" 30; then
  touch "$cache.try"
  (
    if "$LOOP" status --line "$WORKFLOW" > "$cache.new.$$"; then
      mv -f "$cache.new.$$" "$cache"
    else
      rm -f "$cache.new.$$"
    fi
  ) < /dev/null > /dev/null 2>&1 &
fi
# The background refresh holds none of the script's output, so Claude Code reads the line without waiting for it.
if [ -f "$cache" ]; then
  line=$(cat "$cache")
  # A line no refresh replaced for 2 minutes says so, so a refresh that keeps failing shows.
  if older "$cache" 120; then line="$line (stale)"; fi
  printf '%s\n' "$line"
fi
```

Then point the status line of Claude Code at it, in `~/.claude/settings.json` for every session or in a project's `.claude/settings.json`:

```json
{
  "statusLine": {
    "type": "command",
    "command": "~/.claude/loop-status-line.sh"
  }
}
```

The first time, the line is empty until the first refresh ends. To check the script, run it by hand twice, a few seconds apart. When the line ends with `(stale)`, the refreshes of the last 2 minutes failed: run `loop status --line` with the script's `WORKFLOW` by hand to see why.

When you want the line with no cache, the command can be `loop status --line /Users/me/projects/app/WORKFLOW.md` itself: it is right at each update, and takes the time measured above.

## Over SSH

When Loop runs on another machine, run the line there through `ssh`, with the launcher's full path, since a non-interactive SSH session may not read the shell profile that puts `~/.local/bin` on the `PATH`. In the script above:

```sh
REMOTE_LOOP=/Users/me/.local/bin/loop
# ssh joins its words into one command line that the remote shell splits again, so each path is quoted for that shell.
quote() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"; }
# and in place of the "$LOOP" status --line "$WORKFLOW" command:
    if ssh -n -o BatchMode=yes loop-mac "$(quote "$REMOTE_LOOP") status --line $(quote "$WORKFLOW")" > "$cache.new.$$"; then
```

`WORKFLOW` is then the path on that machine, and a path with spaces or quotes reaches it as one word. `-n` keeps `ssh` off the script's stdin, and `BatchMode=yes` makes it fail instead of asking for a password, so use a key that logs in without a prompt, as for [`loop operator mcp` over SSH](operator-mcp.md#over-ssh). The cache stays on your machine, named by the remote path. The line reads the store of the Loop home of the SSH session, `~/.loop` unless `LOOP_HOME` is set there; when `loop run` uses another one, set it on the command: `"env LOOP_HOME=$(quote /Users/me/loop-home) $(quote "$REMOTE_LOOP") status --line $(quote "$WORKFLOW")"`.

Check the connection first with `ssh -n loop-mac /Users/me/.local/bin/loop status --line /Users/me/projects/app/WORKFLOW.md`.
