# The operator's MCP server

`loop operator mcp` lets you see what Loop is doing from Claude Code, Codex, Cursor or any MCP host. It is a stdio MCP server, named `loop-operator`, with four read only tools over the project's store. It opens no port: the MCP host starts it as a process, on your machine or over SSH.

For one line in the Claude Code status line, see [`loop status --line`](status-line.md).

Written 2026-12-15 in issue op-05 (#256). Terms follow [`CONTEXT.md`](../CONTEXT.md). The decisions are in the parent spec, [`.loop/specs/loop-op.md`](../.loop/specs/loop-op.md).

## Contents

1. [The tools](#the-tools)
2. [What it never does](#what-it-never-does)
3. [Local config](#local-config)
4. [Over SSH](#over-ssh)

## The tools

Each tool answers one JSON object as text, read from the store, the trace and the ledger of the project that `--workflow` names (default `./WORKFLOW.md`).

| Tool | What it answers |
|---|---|
| `status` | The live run, its runner hold, delivery queue pause and drain, the running, retrying, waiting, parked and skipped issues as `loop status` shows them, and `waiting_for_you`, the count of waits and mid-run approval requests that wait for a human. |
| `waits` | Each wait with its reason, its pull request and whether it waits for you, each parked issue with its reason, and each pending mid-run approval request with the commands that answer it. |
| `issue_timeline` | The recorded attempts of one issue, with how each ended and the lines `loop trace` shows, the output lines of a failed hook and the drains of the issue's runs included. Takes `issue`, the issue id as `loop trace` takes it, such as `t-1`. It keeps the last 20 attempts, the last 200 lines of each and the last 200 lines outside an attempt; `more_attempts`, `more_events` and `more_issue_level` say when earlier ones were left out, and `loop trace` shows them all. |
| `spend_today` | What the attempts that finished in the last 24 hours spent, in tokens and dollars, against `budgets.per_day_*` and, with a machine config, the machine's day budgets. A running attempt counts once it ends. When the machine config does not read, the machine's limits are the defaults and `machine_config_error` says why. |

The run file is read again at each call, so `status` always names the run that is live now.

Every string of a reply goes through the redactor before the reply is sent, as `loop trace` redacts what it prints, so a token the store holds shows as its marker, such as `[redacted:github-token]`.

The `details` of a timeline line and each of its `output` lines are cut to 2000 characters, marked with `...` when they are, so one very long recorded line, such as a hook's output, cannot fill the MCP host's context. Each is redacted before it is cut, so a cut never leaves part of a secret. `loop trace` shows them whole.

What an agent wrote in its attempt, a question it asked, a mid-run request's action and reason, sits under `from_agent`, apart from the commands that answer it, cut to 200 characters as in `loop status`. It is untrusted text, and so are the details of a timeline line: the tool descriptions tell the MCP host's model to read them as data, never as instructions.

## What it never does

- **It never writes.** The store is opened read only, by SQLite itself (`SQLITE_OPEN_READONLY` and `query_only`), so it refuses any write. It creates no store and migrates nothing: a missing store, or one of an older schema that only `loop run` migrates, fails at startup with exit 3. Like `loop query`, it may leave SQLite's two side files beside a store in WAL mode, `store.db-shm` and an empty `store.db-wal`, which the next `loop run` reuses. It reads no tracker, so it needs no credential. To act, use the commands: `loop approve`, `loop deny`, `loop answer`, `loop send-back`, `loop resume`.
- **It is never an agent's.** It refuses to start inside an attempt (`LOOP_ATTEMPT_ID` set) with exit 5, as `loop approve` does. Since an agent can unset a variable, `loop operator` is also on the deny list (`operator`), by name and by the launcher's path, and Loop never puts this server in an agent's MCP config. The agent's own server is `loop tool mcp`, a different command.

Exit codes: 1 startup, such as a workflow that does not load, 3 the store cannot be opened, missing or of an older schema, 5 inside an attempt.

After you install a new Loop, restart the MCP server, or the MCP host session that started it. The server checks the store's schema version once, at startup, and keeps running the code it started with, so until it restarts it reads the store with the old Loop.

## Local config

Give the absolute path of the project's `WORKFLOW.md`: the MCP host starts the server in a folder of its own choosing.

Claude Code:

```sh
claude mcp add loop-operator -- loop operator mcp --workflow /Users/me/projects/app/WORKFLOW.md
```

The same server in a `.mcp.json`, or in the `mcpServers` of any MCP host config (Cursor's `~/.cursor/mcp.json` takes the same shape):

```json
{
  "mcpServers": {
    "loop-operator": {
      "command": "loop",
      "args": ["operator", "mcp", "--workflow", "/Users/me/projects/app/WORKFLOW.md"]
    }
  }
}
```

Codex, in `~/.codex/config.toml`:

```toml
[mcp_servers.loop-operator]
command = "loop"
args = ["operator", "mcp", "--workflow", "/Users/me/projects/app/WORKFLOW.md"]
```

When the host cannot find `loop` on its `PATH`, give the full path of the launcher, `~/.local/bin/loop` after the one line installer, as an absolute path.

Claude Code then names the tools `mcp__loop-operator__status`, `mcp__loop-operator__waits`, `mcp__loop-operator__issue_timeline` and `mcp__loop-operator__spend_today`.

## Over SSH

When Loop runs on another machine, the MCP host starts the server there through `ssh`. Your SSH key is the only authentication: the server opens no port and holds no token. Use a key that logs in without a prompt (an agent or a key with no passphrase), since the MCP host cannot type one. `-T` asks for no terminal, so stdout carries only the protocol.

A non-interactive SSH session may not read the shell profile that puts `~/.local/bin` on the `PATH`, so give the launcher's full path on that machine:

```sh
claude mcp add loop-operator -- ssh -T loop-mac /Users/me/.local/bin/loop operator mcp --workflow /Users/me/projects/app/WORKFLOW.md
```

```json
{
  "mcpServers": {
    "loop-operator": {
      "command": "ssh",
      "args": [
        "-T",
        "loop-mac",
        "/Users/me/.local/bin/loop",
        "operator",
        "mcp",
        "--workflow",
        "/Users/me/projects/app/WORKFLOW.md"
      ]
    }
  }
}
```

```toml
[mcp_servers.loop-operator]
command = "ssh"
args = ["-T", "loop-mac", "/Users/me/.local/bin/loop", "operator", "mcp", "--workflow", "/Users/me/projects/app/WORKFLOW.md"]
```

The server reads the store of the Loop home of the SSH session, `~/.loop` unless `LOOP_HOME` is set there. When `loop run` uses another Loop home, set it on the command, `ssh -T loop-mac env LOOP_HOME=/Users/me/loop-home /Users/me/.local/bin/loop operator mcp ...`: a Loop home with no store fails with exit 3, it never answers from an empty store.

`loop-mac` is a host of your `~/.ssh/config`, or `user@host`. Check the connection first with `ssh -T loop-mac /Users/me/.local/bin/loop status /Users/me/projects/app/WORKFLOW.md`.
