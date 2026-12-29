# Sandbox, sign-in, and authentication

This guide covers the commands and `WORKFLOW.md` configuration needed to run agents inside the macOS Seatbelt sandbox, sign runtimes into their own agent homes, store tracker and pull request tokens in Loop's keychain, and handle mid-run approval requests.

For the full profile rules and threat model, see [the sandbox block](self-hosting.md#the-sandbox-block), [the `seatbelt` sandbox profile](plugins/sandbox-seatbelt.md), and each runner's sandbox section ([Claude Code](plugins/runner-claude-code.md#sandbox), [Codex](plugins/runner-codex-app-server.md#sandbox), [ACP / `agy`](plugins/runner-acp.md#sandbox)). Terms follow [`CONTEXT.md`](../CONTEXT.md).

## Contents

1. [Sign in an agent for the sandbox](#sign-in-an-agent-for-the-sandbox)
2. [Store tokens in Loop's keychain](#store-tokens-in-loops-keychain)
3. [Post as a GitHub App](#post-as-a-github-app)
4. [Configure the sandbox block](#configure-the-sandbox-block)
5. [Answer mid-run approval requests](#answer-mid-run-approval-requests)

## Sign in an agent for the sandbox

Under `sandbox.kind: seatbelt`, agents do not read your personal `~/.claude`, `~/.codex`, `~/.gemini`, or login keychain. Instead, each runtime uses an isolated agent home under `$LOOP_HOME` (default `~/.loop`). Sign in once per runtime you plan to use:

```sh
loop sign-in claude-code
loop sign-in codex
loop sign-in agy
```

Because the sandbox blocks opening a browser automatically, open the URL printed by the command in your browser by hand to finish signing in.

Useful options (verified with `loop sign-in <runtime> --help`):

- `--status`: check whether a login is present without starting sign-in (exits 0 if signed in, 1 if not).
- `--show-denials`: print Seatbelt sandbox denials even when sign-in succeeds (denials are printed automatically on failure). A [silent denial](plugins/sandbox-seatbelt.md#silent-denials), fixed macOS noise, is never printed: when a runtime fails to start and no printed denial explains it, check that list, since a runtime that needs one of its entries fails with nothing to point at.
- `--command=<text>`: use a non-default binary path or name instead of looking up `claude`, `codex`, or `agy` on `PATH`.
- `--device-auth` (Codex only): sign in with a device code instead of the browser callback on `localhost:1455`.

```sh
loop sign-in claude-code --status
loop sign-in codex --device-auth
```

`loop run` under `kind: seatbelt` refuses to start until the configured runner (and any configured merge risk reviewer) is signed in. See the runner profiles for agent home paths and refresh details: [Claude Code](plugins/runner-claude-code.md#sandbox), [Codex](plugins/runner-codex-app-server.md#sandbox), and [ACP / `agy`](plugins/runner-acp.md#sandbox).

## Store tokens in Loop's keychain

On macOS, tracker and pull request tokens can live in Loop's own keychain file (`~/Library/Keychains/loop.keychain-db`, or `$LOOP_KEYCHAIN`) instead of shell environment variables. Every sandbox profile denies read access to this file, while Loop reads it host side and keeps values in memory.

Create Loop's keychain file once, then store each token by service name:

```sh
loop keychain init
loop keychain set loop-pr-token
```

`loop keychain set` hides interactive input, or accepts a piped value (`pbpaste | loop keychain set loop-pr-token`). At a terminal it first says which fine grained GitHub token to make and with which permissions. After storing, it names the keys of `./WORKFLOW.md`, or of the workflow given as its second argument, that already reference the service, or prints an example line. `loop keychain list` prints the service of each stored item, never a value, and `loop keychain remove <service>` deletes the items of a service. Reference the stored service name in `WORKFLOW.md`:

```yaml
tracker:
  kind: github
  provider:
    repo: owner/project
    token: keychain:loop-pr-token
```

You can still use `$ENV_VAR` references (for example on Linux, or when injecting tokens from a wrapper script). See [a token in the Keychain](self-hosting.md#a-token-in-the-keychain) for migration steps, `gh` CLI cleanup, and error rules.

## Post as a GitHub App

Instead of a token, Loop can post as a GitHub App of your own, so its comments and pull requests come from a bot and GitHub notifies you of them. `loop github-app create` makes the App and stores its private key in Loop's keychain file. See [post as a GitHub App](github-app.md).

## Configure the sandbox block

Every `WORKFLOW.md` must include a `sandbox:` block. On macOS, use `kind: seatbelt` with `workspace.git: clone` (the default on git repositories):

```yaml
workspace:
  root: ../my-project-workspaces
  git: clone
sandbox:
  kind: seatbelt
  env:
    GRADLE_USER_HOME: ~/.gradle-loop
  writable:
    - ~/.gradle-loop
  read_only:
    - ~/.gradle/init.d
    - ~/.gradle/gradle.properties
  read_home:
    - ~/Library/Java/JavaVirtualMachines
  network:
    allow:
      - repo.maven.apache.org:443
      - "*.gradle.org"
    ask:
      - registry.npmjs.org
```

Key roles at a glance:

- `env`: environment variables given to every sandboxed process (agents, checks, holdout checks, approved commands, and workspace hooks). Useful for isolating tool caches from your own home folder.
- `writable`: extra host folders sandboxed processes may write to (must be real paths, not symlinks; a leading `~/` resolves to your home folder and a relative path resolves against the workflow's folder, while `$VAR` and `~user` forms are refused).
- `read_only`: paths kept unwritable even inside a writable parent.
- `read_home`: folders under `$HOME` that sandboxed processes may read. Your agent CLI can be a script under `$HOME`, for example an npm install. Add the folder of such a script, so the CLI can read the files beside it. Do not add the folder of a version of a native Claude Code, such as `~/.local/share/claude/versions`. Loop opens the file of the installed version itself at each launch.
- `network.allow` and `network.ask`: outbound hosts permitted through the per-attempt proxy, or hosts the agent may ask you to open mid-run. Each runner's model API hosts are allowed automatically.

On Linux, or when you explicitly accept running agents without an OS sandbox (for example with the `command` runner), set:

```yaml
sandbox:
  kind: none
```

Under `kind: none`, the other keys of `sandbox:` have no effect, and Loop runs no network proxy. Loop refuses `channel.comments: true`. Loop does not refuse auto merge. With auto merge, Loop merges code that the agent ran with your access, so keep auto merge off.

For full rules on the sandbox block, the network proxy, check temporary folders, and `sandbox.env`, see [the sandbox block](self-hosting.md#the-sandbox-block), [the network allow list](self-hosting.md#the-network-allow-list), [the sandbox environment](self-hosting.md#the-sandbox-environment), and [`seatbelt` sandbox provider profile](plugins/sandbox-seatbelt.md).

## Answer mid-run approval requests

An agent can ask Loop to run a command listed under `approvals.commands` in both `seatbelt` and `none` modes (Loop runs it through the attempt's check runner, sandboxed in the check profile under `kind: seatbelt` and unsandboxed under `kind: none`). Under `kind: seatbelt`, where the per-attempt network proxy runs, an agent can also request access to a network host (from `sandbox.network.ask`, or any public host when `ask` is unset):

```yaml
approvals:
  timeout_minutes: 30
  commands:
    - run: make smoke-test
      timeout_ms: 300000
```

When an agent sends a request, Loop notifies you through the human channel and lists the request id in `loop status`. Respond from your shell:

```sh
loop status
loop approve <issue> --request <id>
loop deny <issue> --request <id> "Not needed for this issue"
```

Requests time out after `approvals.timeout_minutes` (30 minutes by default) and stay denied if unanswered. See [approvals in the middle of a run](self-hosting.md#approvals-in-the-middle-of-a-run) for the full lifecycle and rules.
