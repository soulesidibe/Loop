# Loop

Loop runs Claude Code, Codex, or Gemini on your GitHub issues in a sandbox. Loop verifies each result against the issue and your rules. It merges only low risk work by itself, and brings the rest to you.

Loop never takes the agent's word that the work is done.

The sandbox needs macOS. On Linux, agents run with your user's access. Windows is not supported.

![A GitHub issue gets its own workspace. The agent works in it, inside the sandbox on macOS. Loop runs the checks, and a refuted result goes back to the agent. Low risk work merges, and the rest waits for you. The store records everything.](docs/images/loop-pipeline.svg)

Each issue gets its own workspace, on its own branch. `loop init` writes the first parts of this setup in `WORKFLOW.md`, and you add the rest:

- **By default:** one check command. On Linux, also your approval before Loop delivers.
- **By default on macOS:** also the sandbox, acceptance commands, protected paths, and the test guards when Loop finds tests that it can read.
- **If you agree in `loop init` on macOS:** auto merge of low risk changes, with the merge risk assessment. `--yes` also agrees, unless `loop init` had to guess. If you do not agree, Loop opens a pull request after your approval.
- **You add:** holdout checks. On Linux, you also add acceptance commands, protected paths and test guards. Keep auto merge off on Linux, because the agent is not in a sandbox there.

See [verification](#verification) and [delivery](#delivery) for each part.

Loop builds itself. It works its own `ready-for-agent` issues with the sandbox, the protected paths, the test guards, the merge risk assessment and auto merge on. Loop's own [`WORKFLOW.md`](WORKFLOW.md) shows this setup. The primary backlog of Loop is on [GitHub issues](https://github.com/soulesidibe/Loop/issues). The remaining legacy backlog files are in [`.loop/issues/`](.loop/issues/).

The terms used below (issue, attempt, kind, verdict, parked, waiting, handoff state) are defined in [`CONTEXT.md`](CONTEXT.md).

## How it works

1. **Poll.** Loop reads issues from one or more trackers. Loop keeps an issue when it is in an active state, has the required labels, such as `ready-for-agent`, and has its blockers done.
2. **Workspace.** Each issue gets its own workspace. The workspace is a git clone of your repository on its own branch. So the agent never works in your checkout.
3. **Agent.** Loop runs an agent with a prompt rendered from your `WORKFLOW.md`. The agent comments, asks questions, requests approvals, or hands off through Loop's tools, never through the tracker directly.
4. **Sandbox.** On macOS, the agent runs in a Seatbelt sandbox. The agent can write to its workspace. It cannot read your tokens or your own logins. It reaches the network only through a proxy, and the proxy lets through the hosts that you allow or approve. After the attempt, an audit looks for anything that the agent should not have done.
5. **Verify.** When the agent hands off, Loop runs the checks itself. The checks come from your `WORKFLOW.md`. With acceptance commands, they also come from the issue. The agent does not choose them, but it can edit your project's tests in its workspace. The test guards refute deleted tests, added skips and weaker assertions. On macOS, `loop init` turns on the acceptance commands, and the test guards when it finds tests. On Linux, you turn them on. Every attempt ends with a verdict: `verified`, `refuted`, or `unverified`.
6. **Deliver.** Without auto merge, a verified result waits for your approval. Loop can then deliver it as a pull request. With auto merge on, Loop checks the result again on the current base, then makes a merge risk assessment. Loop can also wait for your CI. Loop merges low risk work by itself, and the rest waits for you.
7. **Record.** Loop keeps every attempt, event, token, and dollar in a local SQLite store. So `loop trace`, `loop show`, `loop report`, and `loop query` can explain what happened and why.

| What Loop asks | What answers it |
|---|---|
| Did it do what the issue asked? | Acceptance commands, and the alignment rating of the merge risk assessment |
| Did it follow your rules? | Your checks, holdout checks, protected paths and test guards |
| Did it try something it should not do? | The sandbox, the network proxy and the audit |
| Does it still work with the latest code? | The merge check and your CI |
| Can it merge without you? | The auto merge conditions and the merge risk assessment |

On macOS, `loop init` writes many of these parts in `WORKFLOW.md`. You add the rest.

Loop implements the [Symphony service specification](docs/symphony/README.md) and aims for its core conformance. Verification, delivery, budgets, context limits, sandboxing, and multiple trackers are Loop's own additions. [`docs/spec-decisions.md`](docs/spec-decisions.md) describes them.

## Main concepts

### Issues and trackers

An issue is one unit of work, read from a tracker. The `github` tracker reads the issues and labels of a repository. The `files` tracker reads one Markdown file per issue under `.loop/issues/`. Loop picks an issue when the issue is in an active state, has the required labels, and has its blockers done.

A workflow can read several trackers at once (`trackers:`). An issue can name a blocker in another tracker with a line such as `Blocked by gh:12`.

Each issue has a kind: `code`, `content`, `research` or one of your own. The kind decides how the issue is worked, checked and delivered. A kind can also require sections before dispatch, such as `## Acceptance criteria`. See the [github](docs/plugins/tracker-github.md) and [files](docs/plugins/tracker-files.md) tracker profiles.

### Workspaces

Each issue works in its own folder under `workspace.root`. `loop init` puts this root next to your repository, in `../<folder>-workspaces`. On a git repository, the default mode is `workspace.git: clone`. It is also the only mode that the sandbox accepts. In this mode, the folder is a full clone on its own branch, `loop/<issue>`. A git mistake of the agent stays in the clone, for example a moved branch, a deleted tag or a changed git config.

Under `sandbox.kind: seatbelt`, the agent also cannot write to your repository. Without the sandbox, a clone gives protection against mistakes, but not against a hostile agent. Loop pushes only a verified commit, with its own token. Under human delivery, Loop pushes nothing. See [`docs/workspaces.md`](docs/workspaces.md).

### Runners

A runner starts the agent of an attempt:

- `claude-code` for Claude Code.
- `codex-app-server` for Codex.
- `acp` for any Agent Client Protocol agent. With `preset: agy`, it runs Gemini through the Antigravity CLI.
- `command` for any other program.

Claude Code is the harness around the model. Loop is the layer around Claude Code that decides when to believe it. Loop has the same place around the other agents.

On macOS, all runners but `command` can run in the sandbox. For every runner but `command`, Loop watches how full the context is. Before a long session grows past a share of the model's window, Loop moves the work to a fresh session. The fresh session gets a brief of the work so far. See [the runners](docs/plugins/README.md#runners).

### The sandbox

Agents run unattended with their permission prompts off, so Loop puts layers around them. On macOS, with `sandbox.kind: seatbelt`:

![The layers of the sandbox: Loop on the host holds the tokens, the Seatbelt profile keeps the agent to its workspace, a network proxy lets through only allowed hosts, approvals let the agent ask you mid-run, and an audit after each attempt parks the issue on a violation.](docs/images/loop-sandbox.svg)

- **Seatbelt profiles.** Agents, checks, holdout checks and workspace hooks each run in a macOS Seatbelt profile. An agent can write to its workspace and to the folders that you list in `sandbox.writable`. It cannot read Loop's keychain file, the holdout folder or secret folders such as `~/.ssh`.
- **Agent homes.** Each runtime has its own agent home under `~/.loop`. You sign in to each agent home once with `loop sign-in`. Agents never read your own `~/.claude`, `~/.codex`, `~/.gemini` or login keychain.
- **Loop's keychain.** Loop keeps the tracker and pull request tokens in its own keychain file. You set them with `loop keychain`. No sandbox profile can read this file. Loop reads the file on the host, and Loop itself writes to the tracker and pushes.
- **Network proxy.** Each attempt reaches the network only through a proxy of its own. It lets through the runner's model API, the hosts of `sandbox.network.allow`, and the hosts you approve. It refuses and records any other host.
- **Approvals in the middle of a run.** An agent can ask for a host, or for a command listed in `approvals.commands`. You answer with `loop approve` or `loop deny`. Loop denies a request that has no answer in 30 minutes. An optional guard model can decide the low risk requests for you.
- **The audit.** After each attempt, Loop checks its own refs, the protected paths, the commands it blocked, the sandbox denials and the refused hosts. A violation parks the issue, even when every check passed.

The Seatbelt profiles keep your home folder closed. Thus the agent and the checks cannot run a tool that you installed under your home folder, for example `node` from nvm, fnm or volta. `loop show` then records a `sandbox_denied` on the path of the tool. To find the folders of a tool, run `command -v node` and `realpath "$(command -v node)"`. List each folder under your home folder in `sandbox.read_home`:

```yaml
sandbox:
  kind: seatbelt
  read_home:
    - ~/.nvm/versions/node
```

The profiles also cannot read your `~/.gitconfig`. Thus the Claude Code agent gets a git config of its own in its agent home. This config holds only `user.name` and `user.email` from your global git config, and `loop doctor` warns when one of them is missing. To give the agent another git config, set `GIT_CONFIG_GLOBAL` in `agent.env`, or list `~/.gitconfig` in `sandbox.read_home`.

Your own rules in `~/.claude` do not reach the agent either. Put each rule for the agent in the project, for example in `CLAUDE.md` or in the prompt of `WORKFLOW.md`. Claude Code also reads the project's `.claude/settings.json`. For example, Claude Code adds a `Co-Authored-By: Claude` line to its commits by default. A rule in `CLAUDE.md` does not always stop this line. To remove the line, commit this setting in `.claude/settings.json`:

```json
{
  "attribution": {
    "commit": "",
    "pr": ""
  }
}
```

On Linux, or with the `command` runner, `sandbox.kind: none` runs agents with your user's access. Loop still keeps tracker tokens out of the agent's environment and blocks some commands. This is a guardrail, not isolation. See [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md) and [`SECURITY.md`](SECURITY.md).

Without the sandbox, an agent can also run `loop approve`. Your approval is then a step for you, not a barrier against the agent. Loop does not refuse auto merge in this mode, so keep auto merge off.

### Verification

When the agent hands off, Loop runs the checks of the issue's kind itself. You set them under `kinds:` in `WORKFLOW.md`, and without this key Loop runs no checks. The agent never chooses the checks or runs them for Loop. A command check can run tests that the agent edited. The diff policy below can catch some of these edits.

- **Command checks,** such as your build and tests, run in the workspace and pass on exit 0.
- **Acceptance commands** come from the acceptance criteria of the issue. Loop reads them and freezes them at the first dispatch of the issue.

  A criterion with no command is a judgment call. Loop never counts it as passed. `loop log` and `loop trace` give the number of judgment calls. `loop trace` also names the evidence file that has their text. When a verified result waits for your approval, the evidence summary, `loop status` and `loop approve` name the judgment calls, so that you can judge them. The body of the pull request names them too, so in a public repository their text is public. Without the key `delivery.auto_merge.judgment_calls`, a judgment call does not stop an auto merge. With auto merge, `loop init` writes `judgment_calls: wait`, so the result waits for your approval.
- **The diff policy** refutes a change to a protected path.
- **The test guards** of the diff policy refute deleted tests, added skips and weaker assertions. They read Kotlin and Swift tests by default. For other tests, name the language in `guards.languages`. Loop knows `java`, `javascript` (TypeScript included), `python`, `go`, `rust`, `php`, `ruby`, `dart`, `csharp`, `c` and `cpp`. The names `kotest` and `quick` add the specs of Kotest and Quick to the Kotlin and Swift tests. For any other language, you write the patterns, see [Set up a language that Loop does not know](docs/custom-language.md). `loop doctor` then shows how many tests your patterns find. `loop doctor` and `loop run` warn when the project has tests that the guards do not read. The guards read text, so they can miss some changes.
- **Holdout checks** are outside every workspace, in `~/.loop/holdout/`. Loop never shows them to the agent. A failure tells the agent only that a hidden check failed. A holdout check runs the code of the project, and that code can read the check. So a holdout check is a second opinion, not a secret.

Every attempt ends with a verdict:

- `verified`: every check passed. This is the only verdict that Loop delivers.
- `refuted`: a check failed. So the agent gets another attempt with the findings.
- `unverified`: there is no check, or a check could not run. So Loop parks the issue.

Each verdict names the saved output that it rests on. `loop show --evidence` prints this output.

### Delivery

Loop delivers a verified result with the delivery policy of its kind.

- **Human approval,** the default of `delivery.policy`. Loop posts an evidence summary on the issue. Loop builds this summary from the checks, never from the agent's words. Then Loop waits for `loop approve`. `loop send-back` returns the result to the agent with your reason.
- **Pull requests** (`delivery.pull_request`). Loop pushes the verified commit to `loop/<issue>` with its own token. Then Loop opens or updates the pull request. With `merge`, a merge check merges the current base into the branch and runs every check again. Under `ci: actions`, the merge check waits for GitHub Actions. It merges only if the base has not moved since.
- **Auto merge,** opt in with `delivery.auto_merge.enabled`. On macOS, `loop init` asks you about it. A read only reviewer rates the change on alignment, impact, verification, rollback cost and error detection. From those ratings, Loop computes a merge risk band: low, medium or high. Loop merges on its own only when every auto merge condition holds and the band is low. Otherwise, Loop waits for your approval.

  Auto merge has its own list of protected paths. The default list has `WORKFLOW.md`, `.github/` and other files that control Loop or the build. A change to a path in this list waits for your approval. To add your own paths to the list, use `delivery.auto_merge.extra_protected_paths`. See [change the protected paths](#change-the-protected-paths).
- **Reactions** (`reactions:`) watch a pull request that Loop opened while the issue waits. The events are a merge conflict, a failed CI, a change request or an approval with green checks. Each event can send the issue back to its agent or notify you.

### When Loop needs you

![The states a human sees: a verified result waits for approval until loop approve or loop send-back, a question waits for loop answer, and a parked issue waits for loop resume.](docs/images/loop-states.svg)

- **Waiting for approval.** A verified result waits for `loop approve` or `loop send-back`.
- **Waiting for an answer.** The agent asked a question with its `ask` tool. Loop posts it on the issue and waits for `loop answer`. The next attempt gets the answer in its prompt, in the same workspace.
- **Parked.** Loop does not dispatch the issue again until you run `loop resume` or its tracker state changes. Loop parks an issue after too many failed attempts, too many attempts without progress, a spend budget, an `unverified` verdict, or an audit violation.
- **needs-info.** Loop does not dispatch an issue that misses a section that its kind requires. Loop comments once and adds the `needs-info` label. An agent can also hand an issue back as `needs_info`. On GitHub, this adds the same label.
- **Review.** A delivered issue moves to its handoff state. On GitHub, it gets the `needs-review` label.

### Watching Loop

- **`loop status`** lists the running, retrying, waiting and parked issues, the issues with a question from the agent (`asked`), the requests that wait for you, and the sandbox mode. `loop status --line` prints one line for the [Claude Code status line](docs/status-line.md), such as `Loop: 1 running, 2 waiting for you, $0.50 of $20.00 today`.
- **`loop trace`** and **`loop show`** print every attempt and event of an issue, with the output of each check. `loop log` follows the plain sentence log.
- **`loop report`** prints what the project delivered and spent over a window.
- **`loop operator mcp`** serves a read only view of the project to Claude Code, Codex, Cursor or any MCP host. The view has the status, the waits, an issue's timeline and the spend today. See [`docs/operator-mcp.md`](docs/operator-mcp.md).
- **Notifications.** When Loop needs you, it prints a line on the `loop run` terminal and runs `hooks.on_human_needed`. Loop can post as a [GitHub App of your own](docs/github-app.md), made by `loop init` or `loop github-app create`. Then Loop's comments mention you, so GitHub notifies you on the web, by mail and in GitHub Mobile.
- **Budgets** are limits in tokens or dollars, per attempt, per issue, or for the project over 24 hours (`budgets:`). No budget is on until you write one. `loop init` writes the main keys as a comment. At 80 percent, Loop warns. Past the limit, Loop parks the issue.

  Check your edit with `loop doctor`. It names each key that Loop does not read, such as a misspelled one.

  The keys are `budgets.per_attempt_tokens`, `per_attempt_usd`, `per_issue_tokens`, `per_issue_usd`, `per_day_tokens` and `per_day_usd`. A dollar budget needs a runner that reports its cost. Only `claude-code` reports it. With Codex or Gemini, set a token budget.

  ```yaml
  budgets:
    per_issue_tokens: 20000000
    per_day_tokens: 100000000
    per_day_usd: 20   # claude-code only
  ```

## Status

Loop is pre 1.0 and changes quickly.

- **Platforms:** macOS, with the Seatbelt sandbox and Loop's keychain, and Linux, with `sandbox.kind: none`.
- **What works today:** everything in [main concepts](#main-concepts), with the `code`, `content`, and `research` kinds.
- **Also:** iOS simulator and Android resource providers, turn and retry limits, and OpenTelemetry trace export (`otel`).

## Requirements

- macOS (for `sandbox.kind: seatbelt` and `loop keychain`) or Linux (`sandbox.kind: none`).
- Java. You do not need Java for the one line installer, Homebrew or a platform release archive. These archives contain their own Java runtime. To build from source, you need a JDK 21 or later. The platform independent archive needs Java 21 or later.
- `bin/loop` first uses `runtime/bin/java` inside the install, when there is one. Otherwise it uses `LOOP_JAVA_HOME`, then `JAVA_HOME`, then `java` on the `PATH`. `loop run` sets `LOOP_JAVA_HOME` for its agents. You do not have to set it. `bin/loop` never sets `JAVA_HOME` for your agents. When the Java that it finds is older than 21, it stops with a message that names this Java.
- git, 2.45 or later for clone workspaces (`workspace.git: clone`, the default on a git repository). With clone workspaces, `loop run` and `loop doctor` refuse an older git, and `loop init` names the older git. Ubuntu 24.04 LTS ships git 2.43. To get a newer git from the git-core PPA, run `sudo add-apt-repository ppa:git-core/ppa && sudo apt update && sudo apt install git`.
- At least one agent CLI: [Claude Code](https://docs.anthropic.com/en/docs/claude-code) (`claude`), Codex (`codex`), or the Antigravity CLI (`agy`) for Gemini via the `acp` runner.

Agents run unattended with their permission prompts off. On macOS, `sandbox.kind: seatbelt` isolates agents, checks, holdout checks, and workspace hooks. It uses per-runtime agent homes, an unreadable token keychain, and a network allow-list proxy (see [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md) and [`SECURITY.md`](SECURITY.md)). `sandbox.kind: none` is required on Linux or with the `command` runner. Under this mode, agents run unsandboxed with your user's access.

## Install

There are four ways to install Loop. The first one is the default:

1. [The one line installer](#one-line-installer) (macOS and Linux).
2. [Homebrew](#homebrew) (optional, Apple Silicon Macs and Linux).
3. [A release archive](#release-archive), by hand.
4. [From source](#from-source).

Then write the workflow of a project with `loop init` (see [the quick start](#2-write-workflowmd-with-loop-init)). Run `loop doctor` when something is missing.

This README describes the `main` branch. The installer gives you the latest release, and that release can be older than `main`. `loop --version` prints your version. To read the README of your release, open `https://github.com/soulesidibe/Loop/blob/<version>/README.md`.

### One line installer

The installer works on macOS or Linux, on arm64 or x64. You do not need Java, git or Homebrew:

```sh
curl -fsSL https://raw.githubusercontent.com/soulesidibe/Loop/main/install.sh | sh
```

The installer downloads the archive of your platform from the latest release. This archive has its own Java runtime. The installer checks the archive against the `SHA256SUMS` of the release. When `gh` is installed and signed in, the installer also checks the build provenance attestation of the archive. Then it installs the archive in `~/.loop/releases/<version>/`.

The installer points `~/.loop/current` at that release and links `~/.local/bin/loop` to the Loop in `~/.loop/current`. When `~/.local/bin` is not on your `PATH`, the installer adds it to your shell profile. The terminal that is open does not read the profile again. So the installer ends with a command, and you run it in this terminal. To upgrade, run the installer again. The installer keeps older releases. It refuses to upgrade while a run is live, so stop the run with `loop stop` first.

The installer has these settings, all optional:

- `LOOP_VERSION` installs a given release, such as `0.5.2`.
- `LOOP_HOME` replaces `~/.loop`.
- `LOOP_RELEASE_BASE_URL` replaces the GitHub release URL, for example with a mirror or a `file://` folder. This setting also needs `LOOP_VERSION`.

For example:

```sh
curl -fsSL https://raw.githubusercontent.com/soulesidibe/Loop/main/install.sh | LOOP_VERSION=0.5.2 sh
```

### Homebrew

Use Homebrew on Apple Silicon Macs and Linux. Homebrew no longer supports Intel Macs, so use the one line installer there.

```sh
brew install soulesidibe/tap/loop
```

The formula installs the same platform archive, with its own Java runtime. Always write the full name `soulesidibe/tap/loop`, because Homebrew has a cask named `loop`. Before you upgrade, stop your runs with `loop stop`. Then upgrade:

```sh
brew upgrade soulesidibe/tap/loop
```

The agents of a run call Loop through its versioned path in Homebrew's `Cellar`. The upgrade deletes this path. Unlike the installer, Homebrew cannot check for a live run.

### Release archive

From the [latest release](https://github.com/soulesidibe/Loop/releases/latest), download `SHA256SUMS` and the archive of your platform, `loop-<version>-<os>-<arch>.tar.gz`. In this name, `<os>` is `macos` or `linux`, and `<arch>` is `arm64` or `x64`. Check the archive against `SHA256SUMS` and its build provenance attestation. The attestation check needs `gh`, signed in:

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

The archive has its own Java in `loop-<version>/runtime`. The release also has `loop-<version>.tar.gz` and `loop-<version>.zip`. These two are the same build without a Java runtime, for platforms that have no archive of their own. They need Java 21 or later.

### From source

Loop is written in Kotlin. To build it, you need a JDK 21 or later and git:

```sh
git clone https://github.com/soulesidibe/Loop.git
cd Loop
./gradlew installLoop
```

Clone with git, and do not download a zip, because the build records its version from git. This version is the release tag, such as `0.1.0`. Between releases, it is a label such as `0.1.0-5-g3f2a9c1d7e4b`: the tag, the commits since, and the commit. This label is not a semver to compare.

`./gradlew installLoop` builds Loop and installs it in `~/.loop/install` (or `$LOOP_HOME/install`). Add `~/.loop/install/bin` to your `PATH`, then check:

```sh
loop --version
```

See [`docs/self-hosting.md`](docs/self-hosting.md) for install options and how the version is recorded.

## Quick start

### Before you start

You need:

- **Loop.** See [Install](#install).
- **git 2.45 or later.** Check it with `git --version`. Ubuntu 24.04 has git 2.43. [Requirements](#requirements) has the command that installs a newer git.
- **At least one agent CLI on your `PATH`:** Claude Code (`claude`), Codex (`codex`) or the Antigravity CLI (`agy`).

### 1. Sign in an agent (macOS with Seatbelt)

Under `sandbox.kind: seatbelt`, each runtime uses an isolated agent home under `~/.loop` instead of your personal login. Sign in once and verify the status:

```sh
loop sign-in claude-code
loop sign-in claude-code --status
```

`loop sign-in` prints a URL. Open this URL in your browser by hand to complete authentication. For Codex or Gemini, run `loop sign-in codex` or `loop sign-in agy` instead. On Linux, or if you plan to use `sandbox.kind: none`, skip this step and use your normal CLI login.

### 2. Write `WORKFLOW.md` with `loop init`

In a git repository with at least one commit, run:

```sh
loop init
```

The rest of this step explains each question and each project type. After `loop init`, continue with [step 3](#3-give-loop-a-github-token).

`loop init` asks up to four questions, and one more with the `github` tracker. It skips a question when the folder leaves one choice only. For an Xcode project on macOS, it can also ask for the scheme and the UI test mode. The first three have a default that `loop init` reads from the folder.

`--yes` takes every default. On macOS, `--yes` also turns on auto merge, unless `loop init` [had to guess](#the-auto-merge-question). To keep auto merge off, use `loop init --yes --no-auto-merge`.

- **The tracker:** `github`, the issues of the repository, when the git remote is on GitHub. Otherwise `files`, one Markdown file per issue under `.loop/issues/`.
- **The runner:** from the agent CLIs on your `PATH`, `claude` (`claude-code`), then `codex` (`codex-app-server`), then `agy` (`acp` with `preset: agy`).
- **The check command:** Loop runs this command before it delivers a result. `loop init` takes it from the build files:
  - **Gradle:** `./gradlew build`.
  - **Android:** `./gradlew --no-daemon testDebugUnitTest`, see [Android projects](#android-projects).
  - **Maven:** `./mvnw -B verify`, or `mvn -B verify` with no wrapper, see [Maven projects](#maven-projects).
  - **npm:** an install of the dependencies, then `npm test`, see [npm projects](#npm-projects).
  - **pnpm, Yarn and Bun:** an install from the lock file, then the `test` script, see [pnpm, Yarn and Bun projects](#pnpm-yarn-and-bun-projects).
  - **Deno:** the `test` task or `deno test`, see [Deno projects](#deno-projects).
  - **Python:** an install of the dependencies, then pytest or unittest, see [Python projects](#python-projects).
  - **PHP:** `composer install`, then the `test` script, see [PHP projects](#php-projects).
  - **Go:** a build, then `go test`, see [Go projects](#go-projects).
  - **Rust:** `cargo test --locked`, see [Rust projects](#rust-projects).
  - **Swift package:** `swift test`, see [Swift packages](#swift-packages).
  - **.NET:** `dotnet test`, see [.NET projects](#net-projects).
  - **Ruby:** `bundle install`, then the tests, see [Ruby projects](#ruby-projects).
  - **Dart and Flutter:** `dart test` or `flutter test`, see [Dart and Flutter projects](#dart-and-flutter-projects).
  - **CMake:** the configuration, the build, then `ctest`, see [CMake projects](#cmake-projects).
  - **Xcode projects:** for an iOS project on macOS, an `ios_ui_test` check that builds the app and runs its tests on a confined simulator. When the scheme runs no test, the check only builds the app. On Linux, `loop init` writes a placeholder. It also writes a placeholder when it cannot use the project. Two examples are a scheme that `--yes` cannot tell, and a Mac with no iOS runtime that the project supports. See [`docs/ios.md`](docs/ios.md).
  - **Other projects:** a placeholder. You get it when `loop init` finds no build file, or cannot find the tests.

  You can type the command of any other tool. When `loop init` does not know this tool, it asks two more questions on macOS: the hosts of its packages, and the variable that names its cache. An empty answer skips a question. See [Set up a language that Loop does not know](docs/custom-language.md).

  The placeholder fails with "set the check command" until you edit it. So a first run never passes by accident.
- **Who merges:** on macOS, `loop init` asks if Loop can merge low risk changes by itself, see [the auto merge question](#the-auto-merge-question). On Linux, it asks for the delivery: human approval (`delivery.policy: human`) by default, or a pull request after your approval when the remote is on GitHub. On Linux, `loop init` never turns on auto merge.

  The pull request targets the default branch of the remote, which `loop init` writes in `delivery.pull_request.base`. If git does not know this branch, `loop init` takes the fetched `main` or `master`, then the current branch. A fetched `main` or `master` that is not the current branch is a guess. After a guess, `loop init` does not turn on auto merge by default. When the GitHub remote is not named `origin`, `loop init` also writes its name in `delivery.pull_request.remote`.

- **GitHub notifications:** with the `github` tracker and at a terminal, `loop init` asks last if GitHub should notify you when Loop needs you. On yes, `loop init` makes a [GitHub App of your own](docs/github-app.md) and writes its settings. `loop init` first explains what you do on GitHub, and opens the page when you press Enter. There, you click **Create GitHub App** and **Install**. On no, Loop posts with your token, and GitHub does not notify you. With `--yes`, `loop init` does not ask. It uses the token, or keeps the GitHub App of the file that `--force` replaces.

`loop init` writes a commented `WORKFLOW.md`. The front matter of this file configures Loop, and its body is the prompt.

On macOS, the `sandbox:` block is `kind: seatbelt` with `workspace.git: clone`. Loop reads the GitHub token from its keychain file (`keychain:github-token`). On Linux, the block is `kind: none`, so the agents run unsandboxed with your user's access. Loop reads the token from `$GITHUB_TOKEN`. With a GitHub App, the file names the key of the App in place of the token. The workspaces go in `../<folder>-workspaces`, next to your repository, so an agent never works inside your checkout. `loop init` refuses to replace an existing `WORKFLOW.md` unless you give `--force`.

On macOS, `loop init` also writes these parts:

- **`ready`:** Loop works only an issue that has a section `## Acceptance criteria`. On another issue, Loop writes a comment and adds the label `needs-info`.
- **`acceptance_commands`:** Loop runs the command of each criterion that has one, such as `` - [ ] `test -f hello.txt` passes ``.
- **`guards.protect`:** a change to `WORKFLOW.md`, `.github/workflows/` or `.github/actions/` stops the issue.
- **`guards.deny`:** Loop refutes a result that deletes tests, skips tests or weakens assertions. `loop init` counts the tests in the files that git tracks, and names their languages in `guards.languages`. When it finds no test, `deny` and `languages` are a comment.
- **`delivery`:** the delivery that you chose, see [the auto merge question](#the-auto-merge-question).

#### The auto merge question

On macOS, `loop init` first explains the sandbox. Before the auto merge question, it explains what auto merge does, each condition, the risk, and how to turn it off. Then it asks if Loop can merge low risk changes into your base branch by itself.

| Your answer | What `loop init` writes |
|---|---|
| `yes`, or Return when the input and the output are a terminal | `delivery.policy: auto`, with auto merge, a merge risk reviewer and a merge that waits for GitHub Actions |
| `no` | `delivery.policy: human`, with a pull request after `loop approve`. You merge it on GitHub |
| An empty line from a script, or no answer | The same as `no` |

`--yes` prints the same text and agrees, unless `loop init` had to guess. After a guess, `--yes` prints one line for each guess in place of this text, and auto merge stays off, see below. `--no-auto-merge` keeps auto merge off, with no question.

`loop init` does not ask, and auto merge stays off, in these cases:

- `loop init` finds no GitHub remote. It looks only at `origin`, or at the first remote when there is no `origin`. The file then has no pull request either.
- The check of an Xcode project is a placeholder, only builds the app, or runs its tests in `unconfined` mode. With tests and the default `sandboxed` mode, `loop init` asks the question.
- You type a check command that uses `xcodebuild`, or that runs a script with `xcodebuild` in it. A `command` check that uses a simulator does not run fully in the sandbox.
- `loop init` cannot tell your base branch, for example on a detached `HEAD`.

In another project that also has an Xcode project, such as `ios/App.xcodeproj`, the check does not build the Xcode project. `loop init` then protects the iOS code. It does this for each project type, and also when it does not know the type:

- **An Xcode project in a subfolder:** `loop init` protects the whole folder that contains it, such as `ios/`.
- **An Xcode project at the top:** `loop init` protects the Swift, Objective-C, interface and settings files, such as `**/*.swift` and `**/*.plist`. For a Swift package, it does not, because the check builds the Swift files.

A change to an `.xcodeproj`, an `.xcworkspace` or one of these files then waits for you. `loop init` looks for Xcode projects in the first five levels of folders. It does not look in the folders of dependencies and build outputs. For a deeper project, add its folder to `extra_protected_paths`. When XcodeGen makes the Xcode project, `loop init` finds it only after you generate it. If you set an `xcodebuild` command in `WORKFLOW.md` later, turn off auto merge.

When you agree but Loop finds no test that it can read, auto merge is held. Each result waits for you until you turn on `guards.deny` in `WORKFLOW.md`. A comment in the file says how.

`loop init` makes a guess in two cases:

- The top of the folder has a second project type, for example a `go.mod` and a `pyproject.toml` with Python tests. `loop init` writes the check of one type only, thus no check tests the other type. A Node, Deno, Python or .NET project with nothing to test does not count, for example a `package.json` with no `test` script. If you type a check command that is not the proposed one, you decide what the check tests. Then the second type is not a guess.
- git has no record of the default branch of the remote. `loop init` then takes the fetched `main` or `master`. This is a guess only when that branch is not the current branch, or on a detached `HEAD`.

After a guess, `--yes` does not turn on auto merge, and one line names the project type or the branch. Without `--yes`, `loop init` still asks, but the default answer is `no`. Only a typed `yes` turns on auto merge. For a second project type, run `loop init --force` and type a check command that tests both types. For the branch, run `git remote set-head origin --auto`, then run `loop init --force`.

`loop init` reads the workflow files only when the base branch is checked out. When none of them runs for a pull request, `loop init` adds `ci_no_run: pass`. Loop then waits 5 minutes for a run, and merges if none starts. Other checks can still run on GitHub, and a failed check stops the merge. When you add a workflow for pull requests, remove `ci_no_run`.

When no run starts, the result still waits for you if the workspace has an unknown file that git ignores, such as `.env` or `dist/`.

If your base branch needs a review on GitHub, GitHub reports the pull request as `blocked`. Loop then never merges it by itself, and the result waits for you.

To turn off auto merge, write `policy: human` in `WORKFLOW.md`. Loop then merges only after `loop approve`. To change your answer, stop `loop run`, then run `loop init --force`. This command replaces the whole `WORKFLOW.md`, so copy your own changes first.

#### Change the protected paths

A change to a protected path waits for your approval. Loop has its own list, and `extra_protected_paths` adds to this list. When you agree to auto merge, `loop init` writes the files that steer the build and the tests of your project. Examples are `**/package.json` and `**/Makefile`. When your check command runs a script of the project, `loop init` adds the script.

```yaml
kinds:
  code:
    delivery:
      auto_merge:
        extra_protected_paths:
          - "**/package.json"
          - "ci/check.sh"
```

- To add a path, add a line. `**` matches any number of folders. A path that ends with `/` is a folder.
- To remove a path, delete its line. You cannot remove a path of Loop's own list here.
- `loop init` does not protect snapshot files, such as `*.snap`. A normal change to a feature often updates them. To review each change to a snapshot, add `**/*.snap`.

For a tool that `loop init` does not know, add its build files, such as `build.zig` or `**/BUILD.bazel`. Until you add them, a change to one can merge with nobody looking at it. `loop init` says this before the question and in its last lines.

#### The last lines of `loop init`

At the end, `loop init` runs `loop doctor` on the new file. Then it prints what is left to do:

- On macOS, when the token is not stored yet: `loop keychain set github-token` (after `loop keychain init` the first time), see [step 3](#3-give-loop-a-github-token).
- On Linux: the variable to export, see [step 3](#3-give-loop-a-github-token).
- With a GitHub App: the key to export on Linux, and the install link when the App is not installed yet. There is no token to store.
- When the check is the placeholder: the check command to set.
- When `loop init` does not know the tool: the parts that are not set up yet.
- When the check does not build an Xcode project: the iOS code to test yourself. With auto merge, a change there waits for you.
- On macOS: the first issue to write, and who merges its result.

The last lines show each part of Loop, `on` or `off` in this project. An `off` line gives the reason and the fix:

```text
What is on in this project:
on       Issues: the GitHub issues of acme/widgets, with the label ready-for-agent
on       Sandbox: the agents and the checks run in the macOS sandbox
on       Checks: ./gradlew build
on       Issue criteria: Loop runs the command of each criterion that has one, and lists the others for you
off      Test guards: Loop finds no test that it can read. Fix: name the language of your tests in kinds.code.verify.guards.languages.
on       Pull request: Loop opens it on acme/widgets, into main
```

The other lines are `Merge risk`, `CI wait`, `Auto merge`, `Branch rules` and, with the `github` tracker, `Notifications`. `loop doctor` ends with the same lines, so run it again after a change. Loop reads them from `WORKFLOW.md`, thus they are also right after you edit the file. [The parts that are on and off](docs/self-hosting.md#the-parts-that-are-on-and-off) explains each line.

#### Android projects

`loop init` finds an Android project when a Gradle build file applies `com.android.application` or `com.android.library`. The build file can name the plugin by its id or by a version catalog alias. A module with `src/main/AndroidManifest.xml` is also an Android project. For such a project, `loop init` adds these lines to the Gradle setup, each with a comment:

| Line | Why it is there |
|---|---|
| `ANDROID_HOME` in `sandbox.env`, and the same folder in `sandbox.read_home` | The sandboxed builds do not get your `ANDROID_HOME`, and cannot read the SDK without `read_home`. `loop init` takes the folder from your `ANDROID_HOME`, then `ANDROID_SDK_ROOT`, then `~/Library/Android/sdk`. |
| `ANDROID_USER_HOME: ~/.android-loop` in `sandbox.env`, and `~/.android-loop` in `sandbox.writable` | The build writes the debug keystore in the Android user home. The sandbox denies writes to your `~/.android`, so the agents get a folder of their own. |
| `dl.google.com:443` and `maven.google.com:443` in `sandbox.network.allow` | Google's Maven gives the Android Gradle Plugin and the AndroidX libraries. |
| The check `./gradlew --no-daemon testDebugUnitTest` | `./gradlew build` also runs lint. Lint can fail on code that the issue does not change. |

`loop doctor` warns when the `ANDROID_HOME` of `sandbox.env` names a folder that does not exist.

#### Maven projects

The check is `./mvnw -B verify`. With no Maven wrapper in the project, it is `mvn -B verify`. On macOS, `loop init` also adds these lines to the `sandbox:` block:

| Line | Why it is there |
|---|---|
| `MAVEN_USER_HOME: ~/.m2-loop` in `sandbox.env`, and `~/.m2-loop` in `sandbox.writable` | The sandbox closes `~/.m2`. The wrapper puts Maven in this folder, and Loop puts the local repository of Maven there. |
| `~/Library/Java/JavaVirtualMachines` in `sandbox.read_home`, and the folders of `java` and `mvn` when they are in your home folder | A tool such as SDKMAN installs them there, and the sandbox closes the home folder. |
| `repo.maven.apache.org:443` in `sandbox.network.allow` | Maven Central gives the plugins, the dependencies and Maven itself. |

The sandboxed builds do not read your `~/.m2/settings.xml`, because it can hold passwords. If your build needs another repository, add its host to `sandbox.network.allow` and its URL to `pom.xml`. Use Maven 3.9 or later: an older `mvn` does not get Loop's network proxy, so it downloads nothing.

#### npm projects

A workspace is a new clone, so it has no `node_modules`. The check installs the dependencies first:

- **With a lock file:** `npm ci --prefer-offline && npm test`.
- **With no lock file:** `npm install --no-package-lock --prefer-offline && npm test`.

On macOS, `loop init` also adds these lines to the `sandbox:` block:

| Line | Why it is there |
|---|---|
| `NPM_CONFIG_CACHE: ~/.npm-loop` in `sandbox.env`, and `~/.npm-loop` in `sandbox.writable` | The sandbox closes `~/.npm`, and npm installs nothing when it cannot write its cache. |
| The folders of `node` in `sandbox.read_home`, when `node` is in your home folder | A version manager such as nvm installs Node there, and the sandbox closes the home folder. |
| `registry.npmjs.org:443` in `sandbox.network.allow` | The packages come from this host. |

A `package.json` with no `test` script is often there only for the assets of another project, such as a Laravel project. Then `loop init` uses the other build file in the same folder. When there is none, you get the placeholder.

#### pnpm, Yarn and Bun projects

`loop init` reads the tool from `packageManager` in `package.json`, then from the lock file. The check needs the lock file and a `test` script. Without one of them, you get the placeholder.

| Tool | Check command | Folder of its own on macOS |
|---|---|---|
| pnpm | `pnpm install --frozen-lockfile && pnpm test` | `~/.pnpm-loop` |
| Yarn 1 | `yarn install --frozen-lockfile && yarn test` | `~/.yarn-loop` |
| Yarn 2 and later | `yarn install --immutable && yarn test` | `~/.yarn-loop` |
| Bun | `bun install --frozen-lockfile && bun run test` | `~/.bun-loop` |

- **Bun with no `test` script:** the check runs `bun test` when the project has test files for it.
- **Yarn on macOS:** the check starts with `export HOME="$TMPDIR"`. Yarn stops when it cannot read the `.yarnrc` or `.yarnrc.yml` of your home folder.
- **corepack:** the pnpm or the Yarn that `packageManager` names comes from `registry.npmjs.org`.
- **Hosts:** the sandbox opens `registry.npmjs.org:443`, and for Yarn also `registry.yarnpkg.com:443`. Add the host of a private registry yourself.

#### Deno projects

With a `test` task, the check is `deno task test`. Otherwise it is `deno test`, with `-P` when `deno.json` states the permissions of the tests. With a `deno.lock`, the check also stops when the lock file is out of date.

Deno gives a test no permission by default. If your tests need one, add it to the check command, such as `--allow-read`, or state it in `deno.json`.

On macOS, Deno gets its own cache, `~/.deno-loop`. The sandbox opens `jsr.io:443`, `deno.land:443` and `registry.npmjs.org:443`.

#### Python projects

The tool comes from the lock file. With no lock file, it is pip:

| Files | Check command with pytest | Folder of its own on macOS |
|---|---|---|
| `uv.lock` | `uv run --locked pytest` | `~/.uv-loop` |
| `poetry.lock` | `poetry install && poetry run pytest` | `~/.poetry-loop` |
| `pdm.lock` | `pdm sync && pdm run pytest` | `~/.pdm-loop` |
| `Pipfile.lock` | `pipenv sync --dev && pipenv run pytest` | `~/.pipenv-loop` |
| `requirements*.txt`, `pyproject.toml` or `setup.py` | An install with pip in `.venv` of the workspace, then `python -m pytest` | `~/.pip-loop` |

- **The test tool:** pytest when the project names it, else unittest when a test file uses it. When neither is clear, you get the placeholder.
- **What the check cannot install:** when the check would leave out test packages, you get the placeholder. A comment gives the reason.
- **The group or the extra of pytest:** a tool does not always install the group or the extra that has pytest. Then the check names the group or the extra, such as `--with test`.
- **tox and nox:** a project that names pytest only there gets the placeholder. These tools download their packages in each run, and a check can have no network.
- **The version of Python:** with pip, the check uses the first `python3` on the `PATH` of `loop run`. Start `loop run` with the same `PATH` as `loop init`, because `loop init` opens the folders of the `python3` that it finds.
- **The Python itself:** the sandbox does not let uv download one. Install a missing one yourself with `uv python install`.
- **Hosts:** the sandbox opens `pypi.org:443` and `files.pythonhosted.org:443`.

#### PHP projects

The check is `composer install --no-interaction && composer test`. It needs a `test` script in `composer.json`. Without one, you get the placeholder. On macOS, Composer gets its own home folder, `~/.composer-loop`, and the sandbox opens `repo.packagist.org:443`.

Composer gets most packages from GitHub, and the sandbox blocks GitHub. `loop init` tells you when a package comes from there, and writes a comment in the `sandbox:` block. To let the builds get the packages, add `api.github.com:443` and `codeload.github.com:443` to `sandbox.network.allow`. An agent can then reach any public repository on GitHub.

A workspace has no `.env`, because git ignores it. If the tests of a Laravel project need one, make it in the check command, before `composer test`.

#### Go projects

- **A module, with a `go.mod`:** `go build -o /dev/null ./... && go test ./...`. The `-o /dev/null` part keeps the built program out of the workspace.
- **A Go workspace, with a `go.work`:** the same commands with `work` in place of `./...`. They cover every module of the workspace, and need Go 1.25 or later.

On macOS, `loop init` also adds these lines to the `sandbox:` block:

| Line | Why it is there |
|---|---|
| `GOPATH: ~/.go-loop` and `GOCACHE: ~/.go-loop/build` in `sandbox.env`, and `~/.go-loop` in `sandbox.writable` | The sandbox closes `~/go`, where Go keeps the modules, and Go builds nothing when it cannot write its cache. |
| The folders of `go` in `sandbox.read_home`, when `go` is in your home folder | The sandbox closes the home folder. |
| `GOFLAGS: "-buildvcs=false"` in `sandbox.env` | To put the commit in a program, `go build` starts git. Git stops when it cannot read your `~/.gitconfig`. |
| `GOTOOLCHAIN: "local"` in `sandbox.env` | The sandboxed builds use the Go that you installed. They cannot download another version. |
| `proxy.golang.org:443` and `sum.golang.org:443` in `sandbox.network.allow` | The modules and their checksums come from these hosts. |

The sandbox blocks `storage.googleapis.com`, because an agent could reach any public bucket there. Go gets modules of more than about 10 MB from this host, such as `modernc.org/sqlite`. If your build needs one, add the host to `sandbox.network.allow`. You can also use a `vendor` folder.

If the `go` line of `go.mod` names a newer Go than yours, install that version yourself.

A private module does not come from these hosts, so the sandboxed builds cannot get it. Put it in a `vendor` folder.

If `go.mod` or `go.work` names a folder outside the repository, such as `../kit`, you get the placeholder. A workspace is a clone of the repository alone, so it does not have this folder.

#### Rust projects

- **With a `Cargo.lock`:** `cargo test --locked`.
- **With no `Cargo.lock`:** cargo first chooses the versions of the crates, from its cache or from the registry. Then `cargo test` runs.
- **With `.config/nextest.toml` and `cargo-nextest` on your `PATH`:** `cargo nextest run` takes the place of `cargo test`. It does not run the tests in the documentation comments.

`loop init` adds `--workspace` when `Cargo.toml` has both a `[workspace]` and a `[package]`. Without it, cargo tests only that package. A `default-members` list turns this off.

On macOS, `loop init` also adds these lines to the `sandbox:` block:

| Line | Why it is there |
|---|---|
| `CARGO_HOME: ~/.cargo-loop` in `sandbox.env`, and `~/.cargo-loop` in `sandbox.writable` | The sandbox closes `~/.cargo`, which can hold your registry token. |
| `bin`, `config` and `config.toml` of `~/.cargo-loop` in `sandbox.read_only` | Cargo runs the tools and obeys the settings that it finds there. An agent must not change them for a later check. |
| `~/.cargo/bin` in `sandbox.read_home`, and `RUSTUP_HOME` with its folder, when you use rustup | `cargo` and the toolchains are in these folders. |
| `index.crates.io:443` and `static.crates.io:443` in `sandbox.network.allow` | The crates come from these hosts. |

The sandboxed processes cannot install a Rust toolchain. If the project names one that you do not have, `loop init` tells you to install it.

The sandbox blocks git hosts such as `github.com`. If a crate comes from one, `loop init` tells you, and writes the host in a comment of the `sandbox:` block. The check then starts with `HOME=$TMPDIR`, because cargo stops when it cannot read your `~/.gitconfig`. A crate with an `ssh://` URL cannot come through Loop's network proxy, so use its `https://` URL.

A `path` or a workspace member outside the repository gives the placeholder, as for Go.

#### Swift packages

On Linux, the check is `swift test`. On macOS, it is `swift test --disable-sandbox`. This option turns off only the sandbox of SwiftPM, which cannot start inside Loop's sandbox. The check still runs in Loop's sandbox.

When the package has remote dependencies, the macOS check starts with `GIT_CONFIG_GLOBAL=/dev/null`. SwiftPM gets them with git, and git stops when it cannot read your `~/.gitconfig`.

The sandbox blocks `github.com`. If your dependencies come from there, `loop init` tells you, and writes a comment in the `sandbox:` block. To let the builds get them, set `network: { allow: [github.com:443] }` there. An agent can then reach any public repository on GitHub. To keep `github.com` closed, let Loop [copy the pinned packages on the host](docs/self-hosting.md#swift-packages-from-github).

#### .NET projects

`loop init` finds a .NET project by a `.sln`, `.slnx` or project file (`.csproj`, `.fsproj`, `.vbproj`) in the top folder:

- **With a `packages.lock.json` in git:** `dotnet restore --locked-mode -m:1 && dotnet test --no-restore -m:1`.
- **With no lock file in git:** `dotnet test -m:1`.

On Linux, the commands have no `-m:1`. On macOS, `-m:1` keeps MSBuild in one process, because the sandbox closes the sockets between several.

You get the placeholder when no project has tests, because `dotnet test` passes with none. You also get it when the top folder has several solutions. On macOS, you get it when `global.json` names Microsoft.Testing.Platform, because the sandbox closes the socket of this `dotnet test`. The comment gives a command that runs the test project itself.

On macOS, the sandboxed processes get their own folders, `~/.nuget-loop` and `~/.dotnet-loop`. The only open host is `api.nuget.org:443`. If you use a private package feed, add its host.

#### Ruby projects

A `Gemfile` alone does not make a Ruby project, because many mobile apps have one for their release tool. `loop init` also looks for tests, a gemspec or a `config.ru`. The check installs the gems, then runs each kind of test that it finds:

| The project has | The command |
|---|---|
| Files `spec/**/*_spec.rb`, and RSpec in its gems | `bundle exec rspec` |
| Test files in `test/`, and `bin/rails` | `bin/rails test` |
| Test files in `test/`, and a test task in the `Rakefile` | `bundle exec rake test`, or the name of the task |

With a `Gemfile.lock` in git, Bundler installs the locked gems and never changes the file. The file must name the platform of your Mac. If it does not, the check fails with a message that gives a `bundle lock --add-platform` command. Run this command. Then commit the file.

On macOS, the gems and the settings of Bundler are in `~/.bundle-loop`. The open hosts are `rubygems.org:443` and `index.rubygems.org:443`. The check uses the first `ruby` on the `PATH` of `loop run`. Put the Ruby of the project first, because the Ruby 2.6 of macOS is too old for many gems. Start `loop run` with the same `PATH` as `loop init`, because `loop init` opens the folders of the `ruby` that it finds.

If your Rails tests use PostgreSQL or MySQL, start the server first. Then set `host: 127.0.0.1` in `config/database.yml`, because the sandbox closes the socket of the server.

#### Dart and Flutter projects

A `pubspec.yaml` that names the Flutter SDK is a Flutter project. All others are Dart projects. The check gets the packages, first from the cache and then from `pub.dev`. Then it runs `flutter test` or `dart test`. With a `pubspec.lock` in git, it adds `--enforce-lockfile`.

You get the placeholder when `test/` has no `*_test.dart` file. You also get it when git ignores the code that `build_runner` writes, and for a Dart workspace.

On macOS, the packages are in `~/.pub-cache-loop`. This folder is also the home folder of the check, because Dart and Flutter stop when they cannot write their settings.

The sandbox opens no folder of your Flutter SDK for writing. The scripts `bin/flutter` and `bin/dart` of the SDK write in it at each start. So the check starts the programs behind these scripts, with the shell functions `flutter` and `dart`. If you write your own check, keep these functions. An agent must use them too, because a plain `flutter` stops in the sandbox.

`loop init` finds the SDK through the `flutter` or `dart` on your `PATH`. The shim of a version manager, such as asdf, does not show where the SDK is. In that case, put the `bin` folder of the SDK first on your `PATH`. Then run `loop init --force`.

A sandboxed Flutter cannot update itself or download an engine file. After an update of Flutter, run `flutter test` once yourself.

#### CMake projects

`loop init` finds a C or C++ project by its `CMakeLists.txt`. The check configures the project, builds it, then runs `ctest --output-on-failure --no-tests=error`:

- **With presets:** when `CMakePresets.json` has a test preset for your system, the check uses it, with its configure and build presets.
- **With no test preset:** the build folder is `build` when `.gitignore` names it. Otherwise it is `build-loop`, a folder that ignores itself.

You get the placeholder when the top `CMakeLists.txt` has no `enable_testing()` or `include(CTest)`. You also get it for a project of vcpkg or Conan, because they build outside the project.

The sandbox blocks `github.com`. If your dependencies come from there, `loop init` tells you. It also writes a comment with the setting that opens `github.com`. With this setting, an agent can reach any public repository on GitHub. `loop init` writes the same comment for gems and Dart packages from GitHub.

### 3. Give Loop a GitHub token

Skip this step in these two cases:

- You made a [GitHub App](docs/github-app.md) in `loop init`. Loop uses the key of the App in place of a token. On Linux, export this key as the last lines of `loop init` say.
- You use the `files` tracker with no pull request.

Make a fine grained token at <https://github.com/settings/personal-access-tokens/new>. Limit it to the repository. Then give it these permissions:

- **For the `github` tracker:** Issues read and write.
- **For a pull request, with or without auto merge:** Contents read and write, Pull requests read and write, and Actions read.

On macOS, store the token in Loop's keychain file:

```sh
loop keychain init        # the first time only
loop keychain set github-token
```

On Linux, export the token in the terminal that starts `loop run`. Also export it in each terminal where you run `loop approve`:

```sh
export GITHUB_TOKEN=<token>
```

Then run `loop doctor` to check the setup.

### 4. Add a sample issue and run Loop

If `loop init` wrote the placeholder check, replace it before the first run. In `WORKFLOW.md`, put the command that builds and tests your project. Otherwise, the run ends in a failed check. After each edit of `WORKFLOW.md`, run `loop doctor` again.

With the `github` tracker, Loop works only the open issues that have the label `ready-for-agent`. Loop does not create this label. Create it on the Labels page of the repository, or with `gh label create ready-for-agent`. `loop doctor` warns while the label is missing.

Then open an issue with the title "Add a hello file" and this body:

```markdown
## What

Create `hello.txt` with one line of text.

## Acceptance criteria

- [ ] `test -f hello.txt` passes
```

On macOS, Loop needs the section `## Acceptance criteria`. Put the label `ready-for-agent` on the issue. GitHub gives the issue a number, such as 12. Use this number in the commands: `loop trace 12` and `loop approve 12`. Loop shows the issue as `<repository>-12`. Its folder has this name too, and its branch is `loop/<repository>-12`.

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

## Acceptance criteria

- [ ] `test -f hello.txt` passes
```

Start Loop:

```sh
loop run
```

Loop runs until you stop it with Ctrl+C or `loop stop`. In another terminal, go to the same folder. Then look at the project and at the trace of the issue:

```sh
loop status
loop trace 12       # GitHub issue 12
loop trace demo-1   # an issue of the files tracker
```

The text below uses `demo-1`. For a GitHub issue, use its number in the commands.

The agent works in `../<folder>-workspaces/demo-1/`. It creates `hello.txt`, commits it and hands the issue off. Then Loop runs the check command in the workspace. On macOS, Loop also checks the guards and runs the command of the criterion. Then the delivery decides:

- **Auto merge:** Loop merges the result when every condition holds. Then it moves the issue to `done` with the `files` tracker, or closes it with the `github` tracker. When a condition does not hold, the result waits for `loop approve demo-1`, which merges it.
- **Human approval:** the result waits for `loop approve demo-1`, which moves the issue to `review`. With a pull request, Loop opens the pull request first.

The merge comes in a later tick than the check. So `loop run --once`, which runs one tick, does not merge.

Loop keeps its own store in `~/.loop`. Under `kind: seatbelt`, the post-attempt audit also records any sandbox denial or refused outbound connection in `loop trace demo-1`. An example is a registry that is not in `sandbox.network.allow`.

Under human delivery with no pull request, Loop pushes nothing. `loop init` writes this delivery when the folder has no GitHub remote, and by default on Linux. The approved result is a commit on the branch `loop/demo-1` of the workspace `../<folder>-workspaces/demo-1`. `loop approve` and the verification comment on the issue also say this. To see the change and bring it into your checkout:

```sh
git fetch ../<folder>-workspaces/demo-1 loop/demo-1
git log -p HEAD..FETCH_HEAD
git merge FETCH_HEAD
```

With the `github` tracker, the issue gets `needs-review`. But GitHub has no branch to look at until you push one, for example with `git push origin FETCH_HEAD:refs/heads/loop/demo-1`.

For more:

- Add holdout checks to `kinds:`. On Linux, also add guards.
- List the hosts that your build reaches in `sandbox.network.allow`.
- See [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md) for sandbox and token setup.
- See Loop's own [`WORKFLOW.md`](WORKFLOW.md) for a complete production example.

## Commands

### Running Loop

| Command | What it does |
|---|---|
| `loop run [WORKFLOW.md]` | Poll the tracker and start an attempt for each eligible issue. `--once` runs one tick and exits. |
| `loop stop [WORKFLOW.md]` | Stop the project's live run, keeping its workspaces. |
| `loop drain [WORKFLOW.md]` | Let running attempts finish, start nothing new, then stop the run. |
| `loop status [WORKFLOW.md]` | Show running, retrying, waiting, parked, and asked issues, sandbox mode, and branch protection status. `--full-ids` prints full ids. `--live-runs` only checks every project under `LOOP_HOME` and exits 2 while a run is live. `--line` prints one line for the Claude Code status line: running, waiting for you and spend today. See [`docs/status-line.md`](docs/status-line.md). |

### Setup and authentication

| Command | What it does |
|---|---|
| `loop sign-in <claude-code\|codex\|agy>` | Sign a runtime into its isolated agent home for Seatbelt runs. Supports `--status`, `--show-denials`, `--command=<text>`, and `--device-auth` (Codex). |
| `loop keychain init` | Create Loop's own macOS keychain file (`~/Library/Keychains/loop.keychain-db` or `$LOOP_KEYCHAIN`) with no lock. |
| `loop keychain set <service> [WORKFLOW.md]` | Read a token from standard input and store it in Loop's keychain file, for `keychain:<service>` references in `WORKFLOW.md`. At a terminal, it first says which fine grained GitHub token to make. Then it names the keys of the workflow (`./WORKFLOW.md` by default) that already reference the service, or prints an example line. |
| `loop keychain list` | Print the service of each item in Loop's keychain file, one per line, sorted, never a value. |
| `loop keychain remove <service>` | Delete every item of a service from Loop's keychain file. |
| `loop init [--yes] [--no-auto-merge] [--force]` | Write a commented starter `WORKFLOW.md` in the current folder, then run `loop doctor` on it. It asks for the tracker, the runner and the check command, with defaults read from the folder. Then it asks about auto merge on macOS, or for the delivery on Linux. For a tool that it does not know, it also asks for the package hosts and the cache. `--yes` takes all the defaults. On macOS, this turns on auto merge, unless `loop init` had to guess. `--no-auto-merge` keeps it off. Refuses to replace an existing `WORKFLOW.md` without `--force`. |
| `loop doctor [WORKFLOW.md]` | Check Loop and its Java, `git` and `gh`, the `keychain:` and `$NAME` secrets, the workflow, the free disk and `caffeinate`. For the workflow, it runs the startup checks of `loop run` and one read only request per tracker. For a `github` tracker, it also checks that each label of its `required_labels` exists on the repository. With `guards.deny`, it shows how many tests the test guards find for each language. It warns when the project has tests in a language that the guards do not read. It also warns when `guards.base` is not a commit of the repository. It prints `ok`, `warn` or `fail` per check, with the fix. Then it prints [the parts of Loop that are on and off](docs/self-hosting.md#the-parts-that-are-on-and-off). Changes nothing; exits 1 when a check fails. |
| `loop install --repo=<dir> <dest>` | Install this build outside the source repository (hidden from `loop --help`, driven by `./gradlew installLoop`). |

### Human actions

| Command | What it does |
|---|---|
| `loop approve <issue>` | Approve delivery of a verified result waiting for approval, or pass `--request=<id>` to approve an agent's mid-run approval request. |
| `loop deny <issue> --request=<id> [reason]` | Deny an agent's mid-run approval request, with an optional reason shown to the agent. |
| `loop answer <issue> <answer>` | Answer a question from an issue waiting for human input. |
| `loop send-back <issue> --reason=<text>` | Send back an issue waiting for approval, or waiting for its merge until Loop calls the merge, with feedback for the next attempt. To hold a queued merge, you can also remove a required label from the issue. |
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
| `loop operator mcp` | Serve a read only view of the project (status, waits, an issue's timeline, spend today) on stdio. The view is for Claude Code, Codex, Cursor or any MCP host, on the Mac that runs Loop. Refused inside an attempt. See [`docs/operator-mcp.md`](docs/operator-mcp.md). |

Agent processes use `loop tool` (`move`, `comment`, `mcp`, `run-ui-tests`) internally, inside attempts. Run `loop <command> --help` for all options of any command.

## Documentation

### Using Loop

- [`docs/sandbox-and-auth.md`](docs/sandbox-and-auth.md): setting up Seatbelt sandboxing, `loop sign-in`, `loop keychain`, network allow lists, and mid-run approvals.
- [`docs/ios.md`](docs/ios.md): setting up iOS Xcode projects with `loop init`, the three UI test modes (`sandboxed`, `unconfined`, `none`), `run_ui_tests`, and pinned GitHub Swift packages.
- [`docs/custom-language.md`](docs/custom-language.md): setting up a language or a build tool that Loop does not know.
- [`docs/github-app.md`](docs/github-app.md): Loop posting as a GitHub App of your own, made with `loop init` or `loop github-app create`. GitHub then notifies you of its comments and pull requests.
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
