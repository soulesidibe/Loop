# Loop

Loop is an issue execution harness written in Kotlin. It takes issues that are ready for an agent from one or more trackers, runs one coding agent per issue in its own workspace, checks the result with checks the agent did not write, and delivers it only when the evidence holds.

Loop is not a coding agent. It drives agents such as Claude Code, Codex, and Gemini (via the Antigravity CLI, `agy`), and never does the work of an issue itself.

The terms used below (issue, attempt, kind, verdict, parked, waiting, handoff state) are defined in [`CONTEXT.md`](CONTEXT.md).

Loop builds itself. Since the end of its first milestone, Loop works its own `ready-for-agent` issues: an agent does the work, Loop verifies it, and Loop delivers it as a pull request. Its primary backlog lives on [GitHub issues](https://github.com/soulesidibe/Loop/issues), with remaining legacy backlog files in [`.loop/issues/`](.loop/issues/).

## How it works

1. **Poll.** Loop reads issues from one or more trackers and keeps those in an active state with the required labels, such as `ready-for-agent`, and whose blockers are done.
2. **Workspace.** Each issue gets its own workspace, a git clone on its own branch by default (`workspace.git: clone`), or a folder prepared by your hooks (`workspace.git: hooks`).
3. **Agent.** Loop runs an agent with a prompt rendered from your `WORKFLOW.md`, inside the macOS Seatbelt sandbox when configured. The agent comments, asks questions, requests approvals, or hands off through Loop's tools, never through the tracker directly.
4. **Verify.** When the agent hands off, Loop runs the checks you declared: the build, the issue's acceptance commands, a diff policy, guards against deleted tests, and optional holdout checks. Every attempt ends with a verdict: `verified`, `refuted`, or `unverified`.
5. **Deliver.** A verified result can wait for your approval, or be delivered as a pull request that Loop merges after a merge check on the current base branch, its CI, and a merge risk assessment.
6. **Record.** Every attempt, event, token, and dollar is kept in a local SQLite store, so `loop trace`, `loop show`, `loop report`, and `loop query` can explain what happened and why.

Loop implements the [Symphony service specification](docs/symphony/README.md) and aims for its core conformance. Verification, delivery, budgets, context limits, sandboxing, and multiple trackers are Loop's own additions, described in [`docs/spec-decisions.md`](docs/spec-decisions.md).

## Status

Loop is pre 1.0 and changes quickly. Its first five milestones (the Symphony core, verification and delivery, plugins and context control, parallel production on real projects, and permissions hardening) are done. R1, ready to install builds, is in progress. The plan is in [`docs/PLAN.md`](docs/PLAN.md).

What works today:

- **Trackers:** `files` (one Markdown file per issue in your repository) and `github` (GitHub issues and labels), single or multiple trackers at once (`trackers:`).
- **Runners:** `claude-code`, `codex-app-server`, `acp` (Agent Client Protocol, including `preset: agy` for Gemini via the Antigravity CLI), and `command` for any program.
- **Sandboxing and auth (macOS):** `seatbelt` profiles for agents, checks, holdout checks, and workspace hooks; isolated per-runtime agent homes (`loop sign-in`); Loop's own unreadable Keychain file for tokens (`loop keychain`); a per-attempt network allow-list proxy; mid-run approval requests; and post-attempt audits. On Linux, or when opting out, use `sandbox.kind: none`.
- **Kinds and verification:** `code`, `content`, and `research` kinds; command checks, acceptance commands read from the issue, diff policies, guards against deleted tests, holdout checks, and file checks.
- **Delivery and reactions:** human approval, or pull requests with a merge check, CI wait, merge risk assessment, conditional auto merge, and reactions on pull request updates.
- **Resources, limits, and observability:** iOS simulator and Android resource providers, turn and retry limits, token and dollar spend budgets, context rotation before a session grows past a share of the model's window, and OpenTelemetry trace export (`otel`).

## Requirements

- macOS (for `sandbox.kind: seatbelt` and `loop keychain`) or Linux (`sandbox.kind: none`).
- Java 21 or later, only to build from source or to run the platform independent archive. The one line installer brings its own Java runtime. `bin/loop` uses `runtime/bin/java` inside the install when there is one, then `JAVA_HOME`, then `java` on the `PATH`, and never sets `JAVA_HOME` for your agents. It stops with a message naming the Java it found when that Java is older than 21.
- git.
- At least one agent CLI: [Claude Code](https://docs.anthropic.com/en/docs/claude-code) (`claude`), Codex (`codex`), or the Antigravity CLI (`agy`) for Gemini via the `acp` runner.

Agents run unattended with their permission prompts off. On macOS, `sandbox.kind: seatbelt` isolates agents, checks, holdout checks, and workspace hooks with per-runtime agent homes, an unreadable token keychain, and a network allow-list proxy (see [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md) and [`SECURITY.md`](SECURITY.md)). Under `sandbox.kind: none` (required on Linux or with the `command` runner), agents run unsandboxed with your user's access.

## Install

On macOS or Linux, arm64 or x64:

```sh
curl -fsSL https://raw.githubusercontent.com/soulesidibe/Loop/main/install.sh | sh
```

The installer downloads the archive of your platform from the latest release, with its own Java runtime, checks it against the release's `SHA256SUMS` (and its build provenance attestation when `gh` is installed and signed in), and installs it in `~/.loop/releases/<version>/`. It points `~/.loop/current` at that release, links `~/.local/bin/loop` to it, and adds `~/.local/bin` to your shell profile when it is not on your `PATH`. Run it again to upgrade. It keeps older releases, and refuses to upgrade while a run is live: stop it with `loop stop` first.

Settings, all optional: `LOOP_VERSION` installs a given release, such as `0.5.2`; `LOOP_HOME` replaces `~/.loop`; `LOOP_RELEASE_BASE_URL` replaces the GitHub release URL (a mirror, or a `file://` folder), and then needs `LOOP_VERSION`. For example:

```sh
curl -fsSL https://raw.githubusercontent.com/soulesidibe/Loop/main/install.sh | LOOP_VERSION=0.5.2 sh
```

### From source

```sh
git clone https://github.com/soulesidibe/loop.git
cd loop
./gradlew installLoop
```

Clone with git rather than downloading a zip: the build records its version from git, the release tag such as `0.1.0` or, between releases, a label such as `0.1.0-5-g3f2a9c1d7e4b` (the tag, the commits since, and the commit, not a semver to compare). This builds Loop and installs it in `~/.loop/install` (or `$LOOP_HOME/install`). Add `~/.loop/install/bin` to your `PATH`, then check:

```sh
loop --version
```

See [`docs/self-hosting.md`](docs/self-hosting.md) for install options and how the version is recorded.

## Quick start

### 1. Sign in an agent (macOS with Seatbelt)

Under `sandbox.kind: seatbelt`, each runtime uses an isolated agent home under `~/.loop` instead of your personal login. Sign in once and verify status:

```sh
loop sign-in claude-code
loop sign-in claude-code --status
```

Open the URL printed by `loop sign-in` in your browser by hand to complete authentication. (For Codex or Gemini, run `loop sign-in codex` or `loop sign-in agy` instead. On Linux, or if you plan to use `sandbox.kind: none`, skip this step and use your normal CLI login.)

### 2. Add `WORKFLOW.md` to a git repository

In a git repository with at least one commit, write a `WORKFLOW.md`. Its front matter configures Loop, and its body is the prompt:

```markdown
---
tracker:
  kind: files
  provider:
    dir: .loop/issues
  active_states: [todo]
  terminal_states: [done, canceled]
  required_labels: [ready-for-agent]
workspace:
  root: ../my-project-workspaces
  git: clone
sandbox:
  kind: seatbelt
  # Include your CLI install folders if claude lives under $HOME (for example ~/.local/bin/claude):
  read_home:
    - ~/.local/bin
    - ~/.local/share/claude
agent:
  max_concurrent_agents: 1
  max_turns: 10
runner:
  kind: claude-code
runners:
  claude-code:
    command: claude
---
You are working on issue {{ issue.identifier }}: {{ issue.title }}.

{{ issue.description }}

Do the work in the current directory, then move the issue to review with the `mcp__loop__move` tool.
```

The `sandbox:` block is required: `loop run` refuses a workflow without one.

- On macOS, `kind: seatbelt` runs Claude Code, Codex, and `acp` (`agy`) in Seatbelt profiles and requires `workspace.git: clone` (the default on git repositories). If your agent CLI is installed outside `$HOME` (for example `/opt/homebrew/bin/codex`), you can omit `read_home`.
- On Linux, or to try Loop unsandboxed, replace the `sandbox:` block with `kind: none` (and remove `read_home`). `loop status` warns when `kind: none` is active.

### 3. Add a sample issue and run one tick

Create `.loop/issues/demo-1-hello.md`:

```markdown
---
id: demo-1
title: "Add a hello file"
state: todo
priority: 2
labels: [ready-for-agent]
blocked_by: []
---

## What

Create `hello.txt` with one line of text.
```

The workspace root sits next to your repository, not inside it, so an agent never works inside your checkout. Loop keeps its own store in `~/.loop`.

Run one tick and inspect the trace:

```sh
loop run --once
loop trace demo-1
```

The agent works in `../my-project-workspaces/demo-1/`, creates `hello.txt`, and moves `demo-1` to `review`. Under `kind: seatbelt`, the post-attempt audit also records any sandbox denial or refused outbound connection (for example agent telemetry hosts not in `sandbox.network.allow`) in `loop trace demo-1`.

This minimal workflow runs no verification checks. For real projects, add `kinds:` with checks, guards, and pull request delivery, store GitHub tokens with `loop keychain`, and configure `sandbox.network.allow` and `sandbox.env`. See [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md) for sandbox and token setup, and Loop's own [`WORKFLOW.md`](WORKFLOW.md) for a complete production example.

## Commands

### Running Loop

| Command | What it does |
|---|---|
| `loop run [WORKFLOW.md]` | Poll the tracker and start an attempt for each eligible issue. `--once` runs one tick and exits. |
| `loop stop [WORKFLOW.md]` | Stop the project's live run, keeping its workspaces. |
| `loop drain [WORKFLOW.md]` | Let running attempts finish, start nothing new, then stop the run. |
| `loop status [WORKFLOW.md]` | Show running, retrying, waiting, and parked issues, sandbox mode, and branch protection status. `--full-ids` prints full ids. `--live-runs` only checks every project under `LOOP_HOME` and exits 2 while a run is live. |

### Setup and authentication

| Command | What it does |
|---|---|
| `loop sign-in <claude-code\|codex\|agy>` | Sign a runtime into its isolated agent home for Seatbelt runs. Supports `--status`, `--show-denials`, `--command=<text>`, and `--device-auth` (Codex). |
| `loop keychain init` | Create Loop's own macOS keychain file (`~/Library/Keychains/loop.keychain-db` or `$LOOP_KEYCHAIN`) with no lock. |
| `loop keychain set <service> [WORKFLOW.md]` | Read a token from standard input and store it in Loop's keychain file for `keychain:<service>` references in `WORKFLOW.md`. At a terminal it first says which fine grained GitHub token to make, then it names the keys of the workflow (`./WORKFLOW.md` by default) that already reference the service, or prints an example line. |
| `loop keychain list` | Print the service of each item in Loop's keychain file, one per line, sorted, never a value. |
| `loop keychain remove <service>` | Delete every item of a service from Loop's keychain file. |
| `loop doctor [WORKFLOW.md]` | Check Loop and its Java, `git` and `gh`, the `keychain:` and `$NAME` secrets, the workflow (the startup checks of `loop run` and one read only request per tracker), the free disk and `caffeinate`, printing `ok`, `warn` or `fail` per check with the fix. Changes nothing; exits 1 when a check fails. |
| `loop install --repo=<dir> <dest>` | Install this build outside the source repository (hidden from `loop --help`, driven by `./gradlew installLoop`). |

### Human actions

| Command | What it does |
|---|---|
| `loop approve <issue>` | Approve delivery of a verified result waiting for approval, or pass `--request=<id>` to approve an agent's mid-run approval request. |
| `loop deny <issue> --request=<id> [reason]` | Deny an agent's mid-run approval request, with an optional reason shown to the agent. |
| `loop answer <issue> <answer>` | Answer a question from an issue waiting for human input. |
| `loop send-back <issue> --reason=<text>` | Send back an issue waiting for approval with feedback for the next attempt. |
| `loop resume <issue>` | Make a parked issue dispatchable again. `--accept-commands=<digest>` accepts changed acceptance commands. |

### Inspection and reporting

| Command | What it does |
|---|---|
| `loop trace <issue>` | Print the recorded attempts and events of an issue. `--full-ids` prints full ids. |
| `loop show <attempt>` | Print one recorded attempt in depth (`--prompt`, `--events`, `--cost`, or `--evidence` with optional `--check=<int>`). |
| `loop log [WORKFLOW.md]` | Print the project's human log (`--follow` streams new lines). |
| `loop report` | Print what the project delivered and spent over a window (`--since=<duration>`, default `7d`). |
| `loop query [<sql>]` | Run one read-only SQL statement over the machine store (`--tables`, `--format=table\|json`, `--limit=<n>`). |
| `loop replay <attempt>` | Replay a recorded attempt with the current config (`--prompt` diffs the rendered prompt, `--verify` reruns checks). |

`loop tool` (`move`, `comment`, `mcp`) is used internally by agent processes inside attempts. Run `loop <command> --help` for all options of any command.

## Documentation

### Using Loop

- [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md): setting up Seatbelt sandboxing, `loop sign-in`, `loop keychain`, network allow lists, and mid-run approvals.
- [`docs/plugins/`](docs/plugins/README.md): index and configuration profiles for every tracker, runner, sandbox provider, resource provider, and exporter.
- [`docs/workspaces.md`](docs/workspaces.md): clone workspaces, worktree hooks, and per-issue base branches.
- [`docs/gemini-skills.md`](docs/gemini-skills.md): sharing skills and project instructions with Gemini through the Antigravity CLI (`agy`).
- [`docs/self-hosting.md`](docs/self-hosting.md): installing Loop, running it on its own issues, Keychain and sandbox runbooks, and the GitHub playground.

### Reference and architecture

- [`CONTEXT.md`](CONTEXT.md): the glossary of terms used across Loop.
- [`docs/PLAN.md`](docs/PLAN.md): what Loop is for, its principles, and its milestones.
- [`docs/spec-decisions.md`](docs/spec-decisions.md): how Loop reads the Symphony spec, and every extension.
- [`docs/adr/`](docs/adr/): architecture decision records.

## Contributing

Loop is a solo project for now, and outside pull requests are not accepted yet. Issues and ideas are welcome on GitHub. See [`CONTRIBUTING.md`](CONTRIBUTING.md).

## License

Apache License 2.0, see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). The Symphony specification in [`docs/symphony/`](docs/symphony/) is Copyright 2025 OpenAI, also under Apache 2.0.
