# The operator's MCP server

`loop operator mcp` lets you see what Loop is doing from Claude Code, Codex, Cursor or any MCP host. It is a stdio MCP server, named `loop-operator`, with four read only tools over the project's store. It opens no port: the MCP host starts it as a process, on your machine or over SSH.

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
| `issue_timeline` | The recorded attempts of one issue, with how each ended and the lines `loop trace` shows. Takes `issue`, the issue id as `loop trace` takes it, such as `t-1`. |
| `spend_today` | What the attempts that finished in the last 24 hours spent, in tokens and dollars, against `budgets.per_day_*` and, with a machine config, the machine's day budgets. A running attempt counts once it ends. |

The run file is read again at each call, so `status` always names the run that is live now.

## What it never does

- **It never writes.** The store is opened in SQLite's `query_only` mode, so SQLite itself refuses any write. It reads no tracker, so it needs no credential. To act, use the commands: `loop approve`, `loop deny`, `loop answer`, `loop send-back`, `loop resume`.
- **It is never an agent's.** It refuses to start inside an attempt (`LOOP_ATTEMPT_ID` set) with exit 5, as `loop approve` does. Since an agent can unset a variable, `loop operator` is also on the deny list (`operator`), by name and by the launcher's path, and Loop never puts this server in an agent's MCP config. The agent's own server is `loop tool mcp`, a different command.

Exit codes: 1 startup, such as a workflow that does not load, 3 the store cannot be opened, 5 inside an attempt.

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

`loop-mac` is a host of your `~/.ssh/config`, or `user@host`. Check the connection first with `ssh -T loop-mac /Users/me/.local/bin/loop status /Users/me/projects/app/WORKFLOW.md`.
