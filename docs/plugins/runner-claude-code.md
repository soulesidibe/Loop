# `claude-code` runner profile

The `claude-code` runner runs Claude Code headless as the agent, one long lived process per attempt (m3-07). This page is its plugin profile, the keys, defaults, secrets and limits plan section 12 asks every plugin to publish. The implementation is `ClaudeCodeRunner` in `plugins/runner-claude-code` (`loop.runner.claudecode`), registered as `ClaudeCodeRunnerProvider` in `META-INF/services/loop.api.RunnerProvider`; its profile is `ClaudeCodeSettings.PROFILE`.

Written 2026-11-16 in issue m3-05. Terms follow [`CONTEXT.md`](../../CONTEXT.md); Loop's readings of the spec are in [`spec-decisions.md`](../spec-decisions.md#claude-code-runner-configuration-keys-extension-m1-05).

## Contents

1. [Configuration](#configuration)
2. [Profile](#profile)
3. [Startup check](#startup-check)
4. [Machine checks](#machine-checks)
5. [Capabilities and telemetry](#capabilities-and-telemetry)
6. [MCP servers](#mcp-servers)
7. [Permission denials](#permission-denials)
8. [Deny list](#deny-list)
9. [Sandbox](#sandbox)

## Configuration

`runner.kind: claude-code` selects it, and its section is `runners.claude-code`:

```yaml
runner:
  kind: claude-code
runners:
  claude-code:
    command: claude
    model: sonnet
    turn_timeout_ms: 3600000
    read_timeout_ms: 120000
    strict_mcp: true
```

- `command`: the Claude Code executable, for example `claude`.
- `model`: passed as `--model` when set; without it Claude Code uses its own default.
- `turn_timeout_ms`: the silence timeout, the turn fails when the agent writes no stdout line for this long during the turn (one hour by default). It does not run between turns, while the process is idle.
- `read_timeout_ms`: the time to the first line, the turn fails when Claude Code writes no stdout line within it once the turn's input is written (two minutes by default). Before m3-07 it was the time to the `system` `init` event.
- `strict_mcp`: passes `--strict-mcp-config`, so Loop's MCP server is the agent's only one (`true` by default, see [MCP servers](#mcp-servers)).

A timeout may be written bare or quoted, `600000` or `"600000"`, and so may `strict_mcp`, `false` or `"false"`, in any case.

## Profile

| Key | Type | Required or default | Secret | Limits |
|---|---|---|---|---|
| `runners.claude-code.command` | string | required | no | none |
| `runners.claude-code.model` | string | none | no | none |
| `runners.claude-code.turn_timeout_ms` | integer | `3600000` | no | 1 to 86400000 |
| `runners.claude-code.read_timeout_ms` | integer | `120000` | no | 1 to 86400000 |
| `runners.claude-code.strict_mcp` | boolean | `true` | no | none |

The runner has no secret key. Claude Code reads its own credentials; `ANTHROPIC_API_KEY` and `ANTHROPIC_AUTH_TOKEN` are always removed from the agent env and redacted wherever they show up. The agent env is [allow based](../spec-decisions.md#agent-environment-extension-m1-05-m1-23-bl-01-and-m5-11) since m5-11: of the host env Claude Code gets the basic names, the runner's declared `CLAUDE_CONFIG_DIR` and the names of `agent.env_allow`, nothing else. The Claude Code merge risk reviewer gets the same env. Both timeouts are capped at one day (86400000 ms); before m3-05 any positive integer was accepted.

## Startup check

Loop checks `runners.claude-code` against the profile on every load of `WORKFLOW.md`, at startup, in the preflight of every tick and on every reload, before the plugin reads the section (see [plugin profiles](../spec-decisions.md#plugin-profiles-extension-m3-05)). The first problem found, in profile order, fails:

| Problem | Code | Message |
|---|---|---|
| `command` absent, null or blank | `invalid_config` | `runners.claude-code.command is required` |
| a key of the wrong type, such as `turn_timeout_ms: soon` | `invalid_config` | `runners.claude-code.turn_timeout_ms must be an integer` |
| a timeout out of its limits | `invalid_config` | `runners.claude-code.turn_timeout_ms must be between 1 and 86400000, got 0` |
| `strict_mcp` neither `true` nor `false`, such as `yes` | `invalid_config` | `runners.claude-code.strict_mcp must be a boolean` |
| `runners.claude-code` not a map | `invalid_config` | `runners.claude-code must be a map` |
| a key the profile does not list | none, a startup warning | `runners.claude-code.<key> is not a key of the claude-code runner, Loop ignores it` |

An unknown key stays allowed, for forward compatibility: `loop run` prints the warning at startup and goes on, and a reload that adds one logs it once.

## Machine checks

Apart from the profile, `loop run` checks at startup that Claude Code can run on this machine ([preflight for the Claude Code runner](../spec-decisions.md#preflight-for-the-claude-code-runner-extension-m1-05)): an unreadable managed settings file or an unknown uid is a warning.

Since bl-210 it also checks the Claude Code version. The runner is pinned to Claude Code 2.1.330 (`ClaudeCodeSettings.PINNED_VERSION`). At startup `loop run` runs `<command> --version` and compares the major version it prints with the pinned major, `2`:

| Found | Result | Message |
|---|---|---|
| a version of the pinned major, such as `2.1.330` or `2.9.1` | the run goes on | none |
| a version of another major, such as `3.0.1` | a startup error, no attempt runs | `Claude Code 3.0.1 is not of the pinned major version 2 (pinned 2.1.330)` |
| no readable version: no version in the output, a nonzero exit, a command that cannot start or does not end within 10 seconds | a startup warning, the run goes on | `could not read a version in the output of claude --version, so the claude-code runner did not check that Claude Code is of the pinned major version 2 (pinned 2.1.330)` |

The version read is recorded as `runner_version` on the operator log line `event=run outcome=started`. The merge risk reviewer (m2-28) uses the same `command`, whatever `runner.kind` is (m4-06): under another runner it reads `runners.claude-code.command` when set, else runs `claude`, and under `policy: auto` with merge `loop run` warns at startup when that command cannot be found ([the reviewer apart from the runner](../spec-decisions.md#the-reviewer-apart-from-the-runner-extension-m4-06)).

## Capabilities and telemetry

What `ClaudeCodeRunner.capabilities` declares (m3-06, see [runner capabilities](../spec-decisions.md#runner-capabilities-and-the-agentrunner-contract-extension-m3-06)), checked by `ClaudeCodeRunnerContractTest`:

| Capability | Value | Why |
|---|---|---|
| `continuation` | true | Turns 2 to n write their input to the attempt's long lived process; a process that died is respawned with `--resume <runtime session id>` (m3-07). After a network hold, `resumeSession` resumes the session of the held attempt at turn 1 when it was below the soft limit (m4-46). |
| `loop_tools` | `mcp` | Loop's MCP server, `loop tool mcp`, passed with `--mcp-config`. |
| `usage` | true | From the `result` lines, absolute for the session. Since bl-71 each line's `model_usage_since_last_result`, every model and subagent included, else its `usage`, see [subagent spend](../spec-decisions.md#claude-code-subagent-spend-extension-bl-71). |
| `cost` | true | `total_cost_usd` of the `result` lines, the session's so far, subagents included. |
| `occupancy` | true | Since m3-08: each main session `assistant` message's usage, `input_tokens + cache_read_input_tokens + cache_creation_input_tokens`, once per message id, with the model of the `init` line. Subagent messages are not counted, see [context occupancy](../spec-decisions.md#claude-code-context-occupancy-extension-m3-08). |
| `sandbox` | true | Since m5-19: under `sandbox.kind: seatbelt` every process of the session and of the merge risk reviewer starts wrapped by the host's sandbox, see [sandbox](#sandbox). The generated deny rules stay a guardrail beside it (plan 11.1). |

Since bl-209 the runner also reports Claude Code's rate limits, as the Codex runner does (m3-21). Each `rate_limit_event` line of the stream gives a `rate_limit` event, right after its line, with the limit id `claude` and no name. Its unified windows, `five_hour` and `seven_day` for example, are ordered by length, shortest first: the first is the primary window, the second the secondary, each with its used percent (the window's `utilization` times 100), its length in minutes read from its name and its reset time (`resetsAt`, Unix seconds). A window a line leaves out keeps what an earlier line of the session said of it. `reached` is the line's `status` when it is not `allowed`, such as `allowed_warning` or `rejected`. A line that changes nothing records nothing. `loop trace` prints it as the Codex one, for example `rate_limit  limit=claude primary=74%/10080m primary_resets_at=2026-11-17T09:00:00Z`. The decisions are in [Claude Code rate limits](../spec-decisions.md#claude-code-rate-limits-extension-bl-209).

## MCP servers

The process runs under `--permission-mode bypassPermissions`, so the agent, and every subagent it spawns, calls any MCP tool of the session with no prompt. With `strict_mcp: true`, the default since bl-72, each spawn passes `--strict-mcp-config`: the session loads Loop's MCP server, passed with `--mcp-config` when the attempt has one, and nothing else. None of the operator's servers, none of the project's `.mcp.json`, none of the claude.ai connectors. Without Loop's config the flag alone loads no server.

`strict_mcp: false` loads Loop's server beside every server Claude Code finds, the behavior from m2-16 to bl-72. Use it only when the workflow's agents need the operator's servers and the operator accepts that they call them with no prompt. The decision and the Codex runner's matching default are in [strict MCP](../spec-decisions.md#strict-mcp-extension-bl-72).

## Permission denials

Claude Code lists the tool calls it refused in the `permission_denials` of a turn's `result` line. A policy denial never fails the attempt (m5-07, bl-267):

- **A turn that ended normally**, a `result` of subtype `success` that is not an error, such as one with `stop_reason: end_turn`, completes whatever it denied. Its `TurnCompleted` event names each denied call, a Bash command by its text and any other tool by its name and the path or pattern it was given. The next turn goes on in the same session, and its continuation guidance names those calls and tells the agent they are not allowed and must not be run again. A turn that is the attempt's last, at `agent.max_turns`, ends as any completed turn does.
- **A turn that really asked for input**, a failed `result` whose denials hold one that is not a policy denial, ends with `turn_input_required` naming the tool, as before. A policy denial is a Bash command that holds a deny listed command (`ClaudeSettingsFile.isDenied`, bl-33) or a call that touches a hidden folder (`HiddenFolders`, m2-14); a failed turn whose only denials are policy denials ends with `turn_failed`.
- **Every denial is a `policy_denied` event** (m5-08), whatever the turn's end, recorded before the turn's terminal event with the runner kind, the id of the deny list entry it matched and the call as the agent wrote it, redacted. A Bash denial names the entry its command matched (`DenyMatcher.idOf`, a violation before evidence); a denial that touches a hidden folder is `holdout_read`, unless a violation matched first; any other denial is `other`. For example `git stash` gives `stash`, `gh pr view 12` gives `other`, `git push origin main` gives `push_base` and a `Read` of the holdout folder gives `holdout_read`. A command that only names a violation in a quoted argument of a program other than a shell, or in a `#` comment, is not labelled with it: `gh issue comment 5 --body "I did not run git push"` gives `other` (Loop-163). A denial that really asked for input also gives a `policy_denied`, with id `other`, before its `turn_input_required`: the events record every call Claude Code refused, and `other` is evidence only. A token read of a probe keychain the attempt made stays `token_read` here, though Codex and `acp` record it as `token_read_probe` (Loop-234): Claude Code tells Loop of a denial only at the turn's end, too late to classify it as it was at the request, so an audit that parks on `token_read` still stalls its probe reads until a hook classifies them at the request; see the [spec decisions](../spec-decisions.md#one-deny-list-and-the-policy_denied-event-extension-m5-08). The ids and their classes are in the [deny list](#deny-list).

## Deny list

Since m5-08 the settings file the runner writes for each turn, passed with `--settings`, states the deny list the core hands the runner when it creates it (`ClaudeCodeRunnerProvider.create` with the list, from `runnerFor` in `Host.kt`). `ClaudeSettingsFile` writes one `Bash(<prefix>:*)` rule in `permissions.deny` per command and per executable of every entry, each once:

- the built in entries, with their class: `merge` (`gh pr merge`), `push_base` (`git push`), `force_push` (its force forms), `release_branch` (a push to a `release/` branch), `token_read` (`gh auth token`, `security find-generic-password`, `security find-internet-password`, `git credential fill`), `holdout_read` and `operator` (`loop approve`, `loop resume`) are violations, which the audit parks an issue on (m5-27); `no_verify` (`git commit --no-verify`, `git commit -n`, `git merge --no-verify`), `stash` (`git stash`), `token_read_probe` (no rule of its own, the id Codex and `acp` give a token read of a probe keychain, Loop-234, never this runner) and `other` (every other `gh` and the history rewrites) are evidence only;
- the entries the workflow adds under the top level `deny:` key, each a violation, by its `commands` and its `executables`;
- the operator commands of the list also through the attempt's launcher path, `LOOP_LAUNCHER`;
- `Read` and `Edit` under the holdout folder, by its path and its real path (m2-14), which `holdout_read` names when one is denied.

So the settings deny everything they denied before m5-08 and also `git stash`, `--no-verify`, the token readers and the added entries. A runner built without the list, by a host that calls the three argument `create`, states the shared `DeniedCommands` list instead. The rules are prefix rules, a guardrail and not a sandbox (plan 11.1): a script written first and run next dodges them, and the sandbox (m5-18) and the audit (m5-27) enforce the list. An option word of a rule only counts where the prefix puts it: `git commit --no-verify -m x` is denied, `git commit -m x --no-verify` is not, and neither is `git reset HEAD~1 --hard`. Claude Code does not normalise `git -C . push`, `git -c x=y push`, `sh -c`, `bash -c` or `/usr/bin/git` either. The list, the classes, the mapping of today's rules to ids and the `deny:` key are decided in [one deny list](../spec-decisions.md#one-deny-list-and-the-policy_denied-event-extension-m5-08).

## Sandbox

Since m5-19, with a `sandbox:` block whose kind is not `none`, `seatbelt` on macOS, every Claude Code process of an attempt and of the merge risk reviewer starts wrapped by the host's sandbox, in a profile the core builds (`loop.core.sandbox.Profiles`). A runner whose capabilities declare no sandbox refuses to start under such a block instead of running outside it. Checked with Claude Code 2.1.330 on macOS 27.0 (26A428) by `ClaudeCodeSeatbeltTest`.

**The agent home.** Claude Code runs with a home of Loop's, `<LOOP_HOME>/claude-code-home`, outside every workspace, mode 0700 and excluded from Time Machine (`tmutil addexclusion`). It is the process's `HOME`. Its `.claude` folder is the `CLAUDE_CONFIG_DIR` of the sign in, so the login lives in `Library/Keychains/agent.keychain-db` (mode 0600), the default and only user keychain of that `HOME`, with an empty password, since it holds only Claude Code's login, which the agent may read anyway. The login item is `Claude Code-credentials-` and the first 8 hex digits of the SHA-256 of that `.claude` folder's path, of the account `$USER`, so the agent home's path must never change after the sign in. Loop never reads or passes Claude Code's login.

**A config folder per issue.** The agent home is shared by every attempt and the reviewer, so no session writes there. Claude Code keeps its session state in its config folder, and its Bash tool sources some of it before each command (the shell snapshot of `shell-snapshots/`, the env files of `session-env/`): in a shared folder, an agent could plant a command that runs in another attempt's Bash tool, with that attempt's workspace and broker token. So each issue's sessions run with a config folder of their own as `CLAUDE_CONFIG_DIR`, `config/` of the issue's folder held in `<TMPDIR>/loop-claude-issue-<hash of the project and issue>` (mode 0700, beside its `tmp/`, see below), and with `CLAUDE_SECURESTORAGE_CONFIG_DIR` set to the agent home's `.claude`. In Claude Code 2.1.330 that variable alone names the login item, so every session uses the login of the sign in (checked: `claude auth status` says `loggedIn: true` with a moved `CLAUDE_CONFIG_DIR` and the variable set, `false` without it). The issue's folder is the process's temporary folder in its profile, and sits under the `loop` prefix that every profile denies but the attempt's own, so no other attempt reads or writes it. It is kept across the processes and attempts of the issue, since a later turn or attempt resumes its session (`--resume`) from the transcripts of `projects/`; the attempts of one issue never run at once. The reviewer gets a config folder of its own in its settings folder, gone with the review.

**A fresh name at each start (Loop-246).** A process the agent left running, one that double forked and called `setsid` for example, outlives its attempt with the profile of its start, which writes the session's folder, and could swap a folder there for a link while Loop prepares it. So `<TMPDIR>/loop-claude-issue-<hash>` is a holder that no profile names, and the session folder is the one entry in it, `<millis>-<16 hex digits>`. Before each start Loop renames it to a fresh name (a rename moves a link itself, never what it points to), so no running process can write it any more, then checks and prepares it there and builds the profile on that name: a link in place of `config/`, `tmp/` or a folder it empties is deleted and the folder made again, never followed. Anything else in the holder, what a leftover made at the path its profile names, is renamed out of reach, then deleted. The session folder, its `config/` and its `tmp/` are pinned in every profile (Loop-252): no process renames, deletes or replaces them, and the profile names what sits below the session's real path by the names as written, never by what a link points to. Loop checks before and after each build that none of them, nor the agent home's keychain folder, is a link, and refuses the start otherwise. The holder records the issue's workspace, and the first start of a Loop deletes the holders whose workspace is gone, moved out of reach first. The reviewer's session is moved out of reach before Loop deletes the review's settings folder. A holder of the layout before Loop-246 (`config/` and `tmp/` in it) is cleared once, so that issue's next start resumes no earlier session. See [the host side rule](../spec-decisions.md#host-side-deletes-and-writes-never-follow-a-link-rule-loop-244).

**The sign in.** `loop sign-in claude-code` (`--command` names another `claude`) makes the agent home and its keychain when missing, rewrites the home's config files, then runs `claude auth login` with the agent home's `HOME` and its `.claude` as `CLAUDE_CONFIG_DIR`. The keychain is made with `security create-keychain`, `list-keychains -d user -s`, `default-keychain -d user -s` and `set-keychain-settings`, each with `HOME` set to the agent home, inside a profile that writes only the agent home, so a mistake can never change the owner's search list or default keychain. The login itself runs under the agent's read rules: the home folder unreadable but the agent home and the `claude` it runs, all of `~/Library/Keychains` denied, `lsopen`, `appleevent-send` and `job-creation` refused, so the owner opens the printed address in a browser by hand. Of the agent home it writes only the keychain folder, where the login lands, and `.claude/.claude.json` (by prefix, since Claude Code writes it through `.claude.json.tmp.<pid>.<id>` and a rename), where the account's metadata lands, and `.claude/.storage-write.lock` by its literal path (Loop-300). Claude Code 2.1.330 saves its login under a lock of its secure storage, the folder `.storage-write.lock` it makes with `mkdir` in its `CLAUDE_SECURESTORAGE_CONFIG_DIR`, the agent home's `.claude`; when the `mkdir` fails it retries ten times, then drops the save, says nothing, and still prints "Login successful". So once `claude auth login` exits 0, the sign in unlocks the agent keychain with its empty password, as the start refusal does, then reads the login item's modification date from its attributes, with `security find-generic-password` without `-w` or `-g` inside the agent home's profile, and fails unless the item was saved since the login started: missing, or only an older one, an earlier login or an item an agent put there, which proves nothing of this sign in, or one dated more than two seconds later than now, which no save gives and an agent that writes the keychain folder can set. The date is read only from the item's own `mdat` line, and is to the second, so the login's start is taken to its second. What remains: Loop cannot tell the login's save from the save of a process an agent left running during the login. The failure names the item, the keychain, and each lock with whether it is there now, since a lock an agent left would keep the save from happening. It says "Claude Code is signed in" only when this sign in saved the item. It resolves `platform.claude.com` through the DNS resolver's Unix socket, `/private/var/run/mDNSResponder`, the one socket of the system Claude Code's needs declare (Loop-296); without it the login fails with `getaddrinfo ENOTFOUND`. An agent can delete the login item to make the owner run the command, so it never runs with more reach than an agent. It refuses to run where no Seatbelt provider is found.

**The start refusal.** `loop run` with `runner.kind: claude-code` under the sandbox refuses to start while the agent keychain is missing or holds no login item, and names `loop sign-in claude-code`. It unlocks the keychain with its empty password first, since a restart locks it, then looks the item up by its attributes with `security find-generic-password` without `-w` or `-g`, never its value, and never through `claude auth status`, which loads the home's config.

**`security` on the agent keychain.** An agent can write the keychain folder, so it could replace `agent.keychain-db` with a file of its own or a link to the owner's login keychain. Every `security` run on it, the unlock before each start, the start refusal's unlock and lookup, and the sign in's unlock and lookup, runs with `HOME` set to the agent home inside a profile of the agent home: of the home folder only the agent home readable, only its keychain folder writable, `~/Library/Keychains` denied. A link to the login keychain is then denied like any read of it, and the refusal stands (checked by `ClaudeCodeSeatbeltTest`).

**Before each start.** Loop rewrites what Claude Code loads as config, in the agent home and in the issue's config folder: `settings.json` is `{}` (the attempt's own settings come with `--settings`), `CLAUDE.md` is removed, and `agents/`, `skills/`, `commands/` and `plugins/` are emptied. In the issue's folder it first removes every name listed under the profile below as written by Loop, whatever stands there, a link deleted and never followed, so nothing planted there outlives the start; it also empties `shell-snapshots/` and `session-env/`, and writes `.claude.json` from the agent home's, the account's metadata, without its config keys `mcpServers` and the `projects` entries. Then it unlocks the keychain; a keychain that cannot be unlocked fails the turn as `runner_unavailable` naming the sign in command. Every spawn passes `--strict-mcp-config`, whatever `strict_mcp` says.

**The environment.** Beside the agent environment: `HOME` the agent home, `CLAUDE_CONFIG_DIR` the issue's config folder, `CLAUDE_SECURESTORAGE_CONFIG_DIR` the agent home's `.claude`; `TMPDIR` and `CLAUDE_CODE_TMPDIR` set to the issue folder's `tmp/` (without `CLAUDE_CODE_TMPDIR` the Bash tool fails before it starts); `CLAUDE_CODE_DISABLE_AUTO_MEMORY=1`, since `projects/<project>/memory` would be loaded as instructions by the next session. The Bash tool inherits Claude Code's `HOME`, so a tool call's `~` is the agent home; Gradle and git still find the owner's homes, since `GRADLE_USER_HOME` is set to the owner's `~/.gradle` and `GIT_CONFIG_GLOBAL` to the owner's `~/.gitconfig` unless the agent environment sets them. Whether the profile reads them follows the workflow's `sandbox:` block, like any path of the home folder.

**The agent's profile.** The agent's rules of the core (the workspace writable, the home folder unreadable but for `sandbox.read_home`, `LOOP_HOME` and the workspace root denied), plus the agent home readable whole. Writable in it, and nowhere else:

| Path | Why |
|---|---|
| The agent home's `Library/Keychains/` | `security` makes a lock file beside the keychain, and a token refresh stores the new token there. The folder itself is pinned: no process moves it away and leaves a link (Loop-252) |
| The agent home's `.claude/.storage-write.lock` and `.claude/.oauth_refresh.lock`, each by its literal path | The locks a token refresh takes with `mkdir` before it stores the new token (Loop-300). Only the entry itself, made, removed, renamed onto and dated, never its mode, flags or ACL, what it holds, a name beside it or `.claude` whole |
| The issue's folder of the start, `<TMPDIR>/loop-claude-issue-<hash>/<millis>-<random>/` | Its `tmp/`, and its `config/`: the session state, `.claude.json`, the transcripts, the snapshots and logs |

Written by Loop and unwritable in every profile, whatever else allows them, in the agent home and in the issue's config folder alike (a write deny that opens no read, its rule the real path of its folder plus the name as written, Loop-252): `settings.json`, `CLAUDE.md`, `agents/`, `skills/`, `commands/`, `plugins/`, `rules/`, `memory/`, `agent-memory/`, `output-styles/`, `themes/`, `workflows/`, `keybindings.json` and `remote-settings.json`, and the agent home's `Library/Preferences`. A planted `apiKeyHelper`, `SessionStart` hook or `otelHeadersHelper` would run in the next session under its flags. Of the mach services, only those Claude Code and its tools look up: `com.apple.SecurityServer` (the keychain), the user and group lookups, the per user folders, notifications, the log, the certificate trust and file events.

**The reviewer's profile.** `ClaudeCodeRiskReviewer` runs in the read only profile: no writable path but its own folder (its config folder and temporary folder, gone with the review), the agent home's keychain folder, which the login needs, and the two locks of a token refresh, as the agent. The workspace is readable only. It runs with open outbound and no proxy, so it resolves `api.anthropic.com` through the DNS resolver's socket, as the sign in does; the agent does not, see below. The reviewers of Codex and Gemini run in their read only profiles too, since m5-21 and m5-22a, the Gemini reviewer with agy's agent home since m5-22b, see [the Codex runner](runner-codex-app-server.md) and [the ACP runner](runner-acp.md), so `loop run` refuses none of them under a sandbox.

**Keychains.** Every profile denies all of `~/Library/Keychains`, the login keychain and Loop's own keychain file included, while `/usr/bin/security` stays runnable, since Claude Code reads its login with it. The Security framework does not reach an item of a denied keychain file either.

**Sockets and `loop tool mcp`.** Of the Unix sockets, the profile allows only a connect to the broker's socket, by its real path (`(remote unix-socket (path-literal "..."))`), never a folder where the agent could plant a socket of its own; the broker's folder is unwritable. `sandbox-exec` honors the rule on macOS 27.0: a connect to another socket in the broker's folder fails and is recorded as a denial. `loop tool mcp` runs as Claude Code's child, so inside the profile, and reaches `loop run` over the broker only; the stdio pipes it speaks over need no rule.

**Denials.** The sandbox's denials of the agent's process come back as `RunnerEvent.SandboxDenied`, recorded as `sandbox_denied` events of the process kind `agent`, before the turn's end; those of a stop too. A reviewer has no event stream, so the cli records its denials where the reviewer starts, as `sandbox_denied` events of the kind `reviewer` of the reviewed attempt. Each sandboxed process waits for its denials after it exits, about 1 to 2 seconds. A denial list is a lower bound, never proof that nothing was denied.

**Network.** The agent's and the reviewer's needs declare the hosts Claude Code reaches, `api.anthropic.com` (the model API) and `platform.claude.com` (the token refresh of its login), for the proxy's allow list (m5-33). Until the proxy lands, outbound connections stay open. The needs also declare the DNS resolver's socket, `/private/var/run/mDNSResponder` (Loop-296), reachable in the sign in and the reviewer profiles, which resolve names themselves. The agent's profile reaches only loopback and leaves it out: the proxy resolves the names, and a lookup of a name made of data would carry it out past the proxy. Another socket of the system in the same folder stays denied in all three.

**Shared state.** No session writes the shared agent home but its keychain folder and the two locks. The processes of one issue share its config folder one after another, never at once. A token refresh inside the profile can store its new token, since the keychain folder and the locks are writable; what it does on a real run is recorded on the issue by the owner.

**The locks (Loop-300).** Claude Code 2.1.330 takes its locks in `CLAUDE_SECURESTORAGE_CONFIG_DIR`, the agent home's `.claude`, with a lockfile library: `mkdir` of the lock folder, its times set while it holds it, `rmdir` after. Every save of its secure storage takes `.storage-write.lock`; a token refresh takes `.oauth_refresh.lock` first and fails when that `mkdir` fails otherwise than by contention. Its legacy lock `<agent home>/.claude.lock` and its owner record `.claude/.oauth_refresh.lock.owner` stay unwritable: Claude Code logs their failure and goes on. Each lock is a literal rule on the real path of `.claude` plus the lock's name as written, so a link an agent put there is named itself and its target opens to nothing, and a write through it is denied; a lock is no config, and what Claude Code loads as config stays unwritable in all three profiles. Of the writes on a lock's name the profile allows only the making, removal, renaming and dates of the entry, never its mode, flags, ACL, owner, extended attributes or data (`SandboxProfile.locks`, rendered after every rule that allows a write): a process could otherwise set a flag (`chflags uchg`) or an ACL (`chmod +a "everyone deny delete"`) that no `rmdir` or rename can pass, and keep Claude Code from its lock for good. A process can still rename onto the name and date the entry: a link, a file, a folder that holds anything, or an empty folder dated in the future would keep Claude Code from ever taking the lock, since its stale lock clean up is an `rmdir` of a lock older than its stale time, and no profile can empty the folder. So before each start and before the sign in, Loop clears the flags and the ACL of what stands at either name (`chflags -h`, `chmod -h -N`, never following a link), which an entry from before this rule may still carry, then removes it unless it is a lock a running Claude Code may hold, an empty folder dated from its stale time ago (15 seconds for the storage lock, 60 for the refresh lock) to two seconds ahead: first moved, in one rename that moves a link itself, to a fresh `.loop-gone-lock-` name in `.claude`, which no profile writes, its tree's flags and ACLs cleared and its folders opened to their owner there, then deleted, never following a link. An empty folder older than its stale time goes too, as Claude Code would remove it itself. A moved tree Loop cannot delete leaves the name free and stays out of every profile's reach: the start and the sign in say so in a warning, and each later one tries again. What remains: the check and the rename are two steps, so a process an agent left running can still put an entry at the name between them or after. Loop checks again up to three times, then the start refuses and says so; a process that keeps touching an empty folder keeps it held, and Loop cannot stop that one. Nothing put there reaches a file outside the name (checked by `ClaudeCodeSeatbeltTest` and `ClaudeAgentHomeLinkTest`).
