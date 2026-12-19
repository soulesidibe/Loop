# Loop

Loop runs coding agents such as Claude Code, Codex, and Gemini on your GitHub issues, checks each result with checks the agent did not write, and delivers it only when the evidence holds, as a pull request or after your approval.

Loop is an issue execution harness written in Kotlin. It takes issues that are ready for an agent from one or more trackers (GitHub issues, or Markdown files in your repository), runs one agent per issue in its own workspace, and records every attempt, event, token, and dollar in a local store.

Loop is not a coding agent. It drives those agents (Gemini via the Antigravity CLI, `agy`), and never does the work of an issue itself.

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

Loop is pre 1.0 and changes quickly.

What works today:

- **Trackers:** `files` (one Markdown file per issue in your repository) and `github` (GitHub issues and labels), single or multiple trackers at once (`trackers:`).
- **Runners:** `claude-code`, `codex-app-server`, `acp` (Agent Client Protocol, including `preset: agy` for Gemini via the Antigravity CLI), and `command` for any program.
- **Sandboxing and auth (macOS):** `seatbelt` profiles for agents, checks, holdout checks, and workspace hooks; isolated per-runtime agent homes (`loop sign-in`); Loop's own unreadable Keychain file for tokens (`loop keychain`); a per-attempt network allow-list proxy; mid-run approval requests; and post-attempt audits. On Linux, or when opting out, use `sandbox.kind: none`.
- **Kinds and verification:** `code`, `content`, and `research` kinds; command checks, acceptance commands read from the issue, diff policies, guards against deleted tests, holdout checks, and file checks.
- **Delivery and reactions:** human approval, or pull requests with a merge check, CI wait, merge risk assessment, conditional auto merge, and reactions on pull request updates.
- **Resources, limits, and observability:** iOS simulator and Android resource providers, turn and retry limits, token and dollar spend budgets, context rotation before a session grows past a share of the model's window, and OpenTelemetry trace export (`otel`).

## Requirements

- macOS (for `sandbox.kind: seatbelt` and `loop keychain`) or Linux (`sandbox.kind: none`).
- No Java for the one line installer, Homebrew or a platform release archive: the archives carry their own Java runtime. Building from source needs a JDK 21 or later, and the platform independent archive needs Java 21 or later. `bin/loop` uses `runtime/bin/java` inside the install when there is one, then `JAVA_HOME`, then `java` on the `PATH`, and never sets `JAVA_HOME` for your agents. It stops with a message naming the Java it found when that Java is older than 21.
- git, 2.45 or later for clone workspaces (`workspace.git: clone`, the default on a git repository). `loop run` and `loop doctor` refuse an older git there, and `loop init` names it. Ubuntu 24.04 LTS ships git 2.43: get a newer one from the git-core PPA with `sudo add-apt-repository ppa:git-core/ppa && sudo apt update && sudo apt install git`.
- At least one agent CLI: [Claude Code](https://docs.anthropic.com/en/docs/claude-code) (`claude`), Codex (`codex`), or the Antigravity CLI (`agy`) for Gemini via the `acp` runner.

Agents run unattended with their permission prompts off. On macOS, `sandbox.kind: seatbelt` isolates agents, checks, holdout checks, and workspace hooks with per-runtime agent homes, an unreadable token keychain, and a network allow-list proxy (see [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md) and [`SECURITY.md`](SECURITY.md)). Under `sandbox.kind: none` (required on Linux or with the `command` runner), agents run unsandboxed with your user's access.

## Install

Four ways, the first one the default:

1. [The one line installer](#one-line-installer) (macOS and Linux).
2. [Homebrew](#homebrew) (optional, Apple Silicon Macs and Linux).
3. [A release archive](#release-archive), by hand.
4. [From source](#from-source).

Then write the workflow of a project with `loop init` (see [the quick start](#2-write-workflowmd-with-loop-init)), and run `loop doctor` when something is missing.

### One line installer

On macOS or Linux, arm64 or x64, with no Java, git or Homebrew needed:

```sh
curl -fsSL https://raw.githubusercontent.com/soulesidibe/Loop/main/install.sh | sh
```

The installer downloads the archive of your platform from the latest release, with its own Java runtime, checks it against the release's `SHA256SUMS` (and its build provenance attestation when `gh` is installed and signed in), and installs it in `~/.loop/releases/<version>/`. It points `~/.loop/current` at that release, links `~/.local/bin/loop` to it, and adds `~/.local/bin` to your shell profile when it is not on your `PATH`. Run it again to upgrade. It keeps older releases, and refuses to upgrade while a run is live: stop it with `loop stop` first.

Settings, all optional: `LOOP_VERSION` installs a given release, such as `0.5.2`; `LOOP_HOME` replaces `~/.loop`; `LOOP_RELEASE_BASE_URL` replaces the GitHub release URL (a mirror, or a `file://` folder), and then needs `LOOP_VERSION`. For example:

```sh
curl -fsSL https://raw.githubusercontent.com/soulesidibe/Loop/main/install.sh | LOOP_VERSION=0.5.2 sh
```

### Homebrew

On Apple Silicon Macs and Linux (Homebrew no longer supports Intel Macs, use the one line installer there):

```sh
brew install soulesidibe/tap/loop
```

The formula installs the same platform archive, with its own Java runtime. Always write the full name `soulesidibe/tap/loop`: Homebrew has a cask named `loop`. Stop your runs with `loop stop` before you upgrade:

```sh
brew upgrade soulesidibe/tap/loop
```

A run's agents call Loop through its versioned path in Homebrew's `Cellar`, which the upgrade deletes, and Homebrew cannot check for a live run as the installer does.

### Release archive

Download from the [latest release](https://github.com/soulesidibe/Loop/releases/latest) the archive of your platform, `loop-<version>-<os>-<arch>.tar.gz` where `<os>` is `macos` or `linux` and `<arch>` is `arm64` or `x64`, and `SHA256SUMS`. Check the archive against `SHA256SUMS` and its build provenance attestation (the second needs `gh`, signed in):

```sh
sha256sum -c SHA256SUMS --ignore-missing      # Linux
shasum -a 256 -c SHA256SUMS --ignore-missing  # macOS
gh attestation verify loop-<version>-<os>-<arch>.tar.gz -R soulesidibe/Loop
```

Then unpack it and put its `bin` folder on your `PATH`:

```sh
tar -xzf loop-<version>-<os>-<arch>.tar.gz
export PATH="$PWD/loop-<version>/bin:$PATH"
loop --version
```

The archive carries its own Java in `loop-<version>/runtime`. The release also has `loop-<version>.tar.gz` and `loop-<version>.zip`, the same build without a Java runtime, for platforms with no archive of their own: they need Java 21 or later.

### From source

With a JDK 21 or later and git:

```sh
git clone https://github.com/soulesidibe/Loop.git
cd Loop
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

### 2. Write `WORKFLOW.md` with `loop init`

In a git repository with at least one commit, run:

```sh
loop init
```

It asks four questions, each with a default read from the folder, and `--yes` takes every default:

- **The tracker:** `github`, the issues of the repository, when the git remote is on GitHub, else `files`, one Markdown file per issue under `.loop/issues/`.
- **The runner:** from the agent CLIs on your `PATH`, `claude` (`claude-code`), then `codex` (`codex-app-server`), then `agy` (`acp` with `preset: agy`).
- **The check command,** which Loop runs before it delivers a result: `./gradlew build` for Gradle, `npm test` for npm, `swift test` for a Swift package. For an Xcode project, or when it finds no build file, the check is a placeholder that fails with "set the check command" until you edit it, so a first run never passes by accident.
- **The delivery:** human approval (`delivery.policy: human`) by default, or a pull request after your approval when the remote is on GitHub. `loop init` never turns on auto merge.

It writes a commented `WORKFLOW.md`: its front matter configures Loop, and its body is the prompt. On macOS the `sandbox:` block is `kind: seatbelt` with `workspace.git: clone`, and the GitHub token is read from Loop's keychain file (`keychain:github-token`). On Linux it is `kind: none`, so the agents run unsandboxed with your user's access, and the token is read from `$GITHUB_TOKEN`. The workspaces go in `../<folder>-workspaces`, next to your repository, so an agent never works inside your checkout. `loop init` refuses to replace an existing `WORKFLOW.md` unless given `--force`.

It ends by running `loop doctor` on the new file, then prints what is left: on macOS `loop keychain set github-token` (after `loop keychain init` the first time) when the token is not stored yet, on Linux the variable to export, and the check command to set when the check is the placeholder.

With the `github` tracker, Loop needs a GitHub token. Make a fine grained token at <https://github.com/settings/personal-access-tokens/new>, limited to the repository, with Issues read and write. For pull request delivery, also give it Contents read and write, Pull requests read and write, and Actions read. Then store it on macOS:

```sh
loop keychain init        # the first time only
loop keychain set github-token
```

On Linux, export it in the shell that starts `loop run`: `export GITHUB_TOKEN=<token>`.

### 3. Add a sample issue and run one tick

If `loop init` wrote the placeholder check, replace it in `WORKFLOW.md` with the command that builds and tests your project before the first run, else the run ends in a failed check.

With the `github` tracker, a new repository has no `ready-for-agent` label yet, and Loop does not create it. Create it first, on the Labels page of the repository or with `gh label create ready-for-agent`, then open your first issue and put the label on it. `loop doctor` warns while a label of `tracker.required_labels` is missing on the repository.

With the `files` tracker, create `.loop/issues/demo-1-hello.md`:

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

Run one tick and inspect the trace:

```sh
loop run --once
loop trace demo-1
```

The agent works in `../<folder>-workspaces/demo-1/`, creates `hello.txt`, commits it and hands the issue off. Loop then runs the check command in the workspace. A verified result waits for your approval: `loop approve demo-1` moves the issue to `review`, or opens the pull request first under pull request delivery. Loop keeps its own store in `~/.loop`. Under `kind: seatbelt`, the post-attempt audit also records any sandbox denial or refused outbound connection (for example a registry not in `sandbox.network.allow`) in `loop trace demo-1`.

Under human delivery, the default, Loop pushes nothing. The approved result is a commit on the branch `loop/demo-1` of the workspace `../<folder>-workspaces/demo-1`, as `loop approve` and the verification comment on the issue say. To see the change and bring it into your checkout:

```sh
git fetch ../<folder>-workspaces/demo-1 loop/demo-1
git log -p HEAD..FETCH_HEAD
git merge FETCH_HEAD
```

With the `github` tracker the issue gets `needs-review`, but GitHub has no branch to look at until you push one, for example `git push origin FETCH_HEAD:refs/heads/loop/demo-1`.

For more, add guards and holdout checks to `kinds:`, list the hosts your build reaches in `sandbox.network.allow`, and see [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md) for sandbox and token setup, and Loop's own [`WORKFLOW.md`](WORKFLOW.md) for a complete production example.

## Commands

### Running Loop

| Command | What it does |
|---|---|
| `loop run [WORKFLOW.md]` | Poll the tracker and start an attempt for each eligible issue. `--once` runs one tick and exits. |
| `loop stop [WORKFLOW.md]` | Stop the project's live run, keeping its workspaces. |
| `loop drain [WORKFLOW.md]` | Let running attempts finish, start nothing new, then stop the run. |
| `loop status [WORKFLOW.md]` | Show running, retrying, waiting, and parked issues, sandbox mode, and branch protection status. `--full-ids` prints full ids. `--live-runs` only checks every project under `LOOP_HOME` and exits 2 while a run is live. `--line` prints one line, running, waiting for you and spend today, for the Claude Code status line, see [`docs/status-line.md`](docs/status-line.md). |

### Setup and authentication

| Command | What it does |
|---|---|
| `loop sign-in <claude-code\|codex\|agy>` | Sign a runtime into its isolated agent home for Seatbelt runs. Supports `--status`, `--show-denials`, `--command=<text>`, and `--device-auth` (Codex). |
| `loop keychain init` | Create Loop's own macOS keychain file (`~/Library/Keychains/loop.keychain-db` or `$LOOP_KEYCHAIN`) with no lock. |
| `loop keychain set <service> [WORKFLOW.md]` | Read a token from standard input and store it in Loop's keychain file for `keychain:<service>` references in `WORKFLOW.md`. At a terminal it first says which fine grained GitHub token to make, then it names the keys of the workflow (`./WORKFLOW.md` by default) that already reference the service, or prints an example line. |
| `loop keychain list` | Print the service of each item in Loop's keychain file, one per line, sorted, never a value. |
| `loop keychain remove <service>` | Delete every item of a service from Loop's keychain file. |
| `loop init [--yes] [--force]` | Write a commented starter `WORKFLOW.md` in the current folder, asking for the tracker, the runner, the check command and the delivery with defaults read from the folder (`--yes` takes them all), then run `loop doctor` on it. Never writes auto merge; refuses to replace an existing `WORKFLOW.md` without `--force`. |
| `loop doctor [WORKFLOW.md]` | Check Loop and its Java, `git` and `gh`, the `keychain:` and `$NAME` secrets, the workflow (the startup checks of `loop run` and one read only request per tracker, and for a `github` tracker that each label of its `required_labels` exists on the repository), the free disk and `caffeinate`, printing `ok`, `warn` or `fail` per check with the fix. Changes nothing; exits 1 when a check fails. |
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
| `loop operator mcp` | Serve a read only view of the project (status, waits, an issue's timeline, spend today) to Claude Code, Codex, Cursor or any MCP host on stdio, on the Mac that runs Loop. Refused inside an attempt. See [`docs/operator-mcp.md`](docs/operator-mcp.md). |

`loop tool` (`move`, `comment`, `mcp`) is used internally by agent processes inside attempts. Run `loop <command> --help` for all options of any command.

## Documentation

### Using Loop

- [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md): setting up Seatbelt sandboxing, `loop sign-in`, `loop keychain`, network allow lists, and mid-run approvals.
- [`docs/github-app.md`](docs/github-app.md): Loop posting as a GitHub App of your own, so GitHub notifies you of its comments and pull requests, made with `loop github-app create`.
- [`docs/plugins/`](docs/plugins/README.md): index and configuration profiles for every tracker, runner, sandbox provider, resource provider, and exporter.
- [`docs/operator-mcp.md`](docs/operator-mcp.md): seeing what Loop is doing from Claude Code, Codex or Cursor with `loop operator mcp`, on the Mac that runs Loop.
- [`docs/status-line.md`](docs/status-line.md): Loop in the Claude Code status line with `loop status --line`, on the Mac that runs Loop.
- [`docs/workspaces.md`](docs/workspaces.md): clone workspaces, worktree hooks, and per-issue base branches.
- [`docs/gemini-skills.md`](docs/gemini-skills.md): sharing skills and project instructions with Gemini through the Antigravity CLI (`agy`).
- [`docs/self-hosting.md`](docs/self-hosting.md): installing Loop, running it on its own issues, Keychain and sandbox runbooks, and the GitHub playground.

### Reference and architecture

- [`CONTEXT.md`](CONTEXT.md): the glossary of terms used across Loop.
- [`docs/spec-decisions.md`](docs/spec-decisions.md): how Loop reads the Symphony spec, and every extension.
- [`docs/adr/`](docs/adr/): architecture decision records.

## Contributing

Loop is a solo project for now, and outside pull requests are not accepted yet. Issues and ideas are welcome on GitHub. See [`CONTRIBUTING.md`](CONTRIBUTING.md).

## License

Apache License 2.0, see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). The Symphony specification in [`docs/symphony/`](docs/symphony/) is Copyright 2025 OpenAI, also under Apache 2.0.
