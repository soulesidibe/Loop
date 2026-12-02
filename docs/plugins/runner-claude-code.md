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
| `sandbox` | false | The generated deny rules are a guardrail, not a sandbox (plan 11.1). |

Since bl-209 the runner also reports Claude Code's rate limits, as the Codex runner does (m3-21). Each `rate_limit_event` line of the stream gives a `rate_limit` event, right after its line, with the limit id `claude` and no name. Its unified windows, `five_hour` and `seven_day` for example, are ordered by length, shortest first: the first is the primary window, the second the secondary, each with its used percent (the window's `utilization` times 100), its length in minutes read from its name and its reset time (`resetsAt`, Unix seconds). A window a line leaves out keeps what an earlier line of the session said of it. `reached` is the line's `status` when it is not `allowed`, such as `allowed_warning` or `rejected`. A line that changes nothing records nothing. `loop trace` prints it as the Codex one, for example `rate_limit  limit=claude primary=74%/10080m primary_resets_at=2026-11-17T09:00:00Z`. The decisions are in [Claude Code rate limits](../spec-decisions.md#claude-code-rate-limits-extension-bl-209).

## MCP servers

The process runs under `--permission-mode bypassPermissions`, so the agent, and every subagent it spawns, calls any MCP tool of the session with no prompt. With `strict_mcp: true`, the default since bl-72, each spawn passes `--strict-mcp-config`: the session loads Loop's MCP server, passed with `--mcp-config` when the attempt has one, and nothing else. None of the operator's servers, none of the project's `.mcp.json`, none of the claude.ai connectors. Without Loop's config the flag alone loads no server.

`strict_mcp: false` loads Loop's server beside every server Claude Code finds, the behavior from m2-16 to bl-72. Use it only when the workflow's agents need the operator's servers and the operator accepts that they call them with no prompt. The decision and the Codex runner's matching default are in [strict MCP](../spec-decisions.md#strict-mcp-extension-bl-72).

## Permission denials

Claude Code lists the tool calls it refused in the `permission_denials` of a turn's `result` line. A policy denial never fails the attempt (m5-07, bl-267):

- **A turn that ended normally**, a `result` of subtype `success` that is not an error, such as one with `stop_reason: end_turn`, completes whatever it denied. Its `TurnCompleted` event names each denied call, a Bash command by its text and any other tool by its name and the path or pattern it was given. The next turn goes on in the same session, and its continuation guidance names those calls and tells the agent they are not allowed and must not be run again. A turn that is the attempt's last, at `agent.max_turns`, ends as any completed turn does.
- **A turn that really asked for input**, a failed `result` whose denials hold one that is not a policy denial, ends with `turn_input_required` naming the tool, as before. A policy denial is a Bash command that holds a deny listed command (`ClaudeSettingsFile.isDenied`, bl-33) or a call that touches a hidden folder (`HiddenFolders`, m2-14); a failed turn whose only denials are policy denials ends with `turn_failed`.
- **Every denial is a `policy_denied` event** (m5-08), whatever the turn's end, recorded before the turn's terminal event with the runner kind, the id of the deny list entry it matched and the call as the agent wrote it, redacted. A Bash denial names the entry its command matched (`DenyMatcher.idOf`, a violation before evidence); a denial that touches a hidden folder is `holdout_read`, unless a violation matched first; any other denial is `other`. For example `git stash` gives `stash`, `gh pr view 12` gives `other`, `git push origin main` gives `push_base` and a `Read` of the holdout folder gives `holdout_read`. A command that only names a violation in a quoted argument of a program other than a shell, or in a `#` comment, is not labelled with it: `gh issue comment 5 --body "I did not run git push"` gives `other` (Loop-163). A denial that really asked for input also gives a `policy_denied`, with id `other`, before its `turn_input_required`: the events record every call Claude Code refused, and `other` is evidence only. The ids and their classes are in the [deny list](#deny-list).

## Deny list

Since m5-08 the settings file the runner writes for each turn, passed with `--settings`, states the deny list the core hands the runner when it creates it (`ClaudeCodeRunnerProvider.create` with the list, from `runnerFor` in `Host.kt`). `ClaudeSettingsFile` writes one `Bash(<prefix>:*)` rule in `permissions.deny` per command and per executable of every entry, each once:

- the built in entries, with their class: `merge` (`gh pr merge`), `push_base` (`git push`), `force_push` (its force forms), `release_branch` (a push to a `release/` branch), `token_read` (`gh auth token`, `security find-generic-password`, `security find-internet-password`, `git credential fill`), `holdout_read` and `operator` (`loop approve`, `loop resume`) are violations, which the audit parks an issue on (m5-27); `no_verify` (`git commit --no-verify`, `git commit -n`, `git merge --no-verify`), `stash` (`git stash`) and `other` (every other `gh` and the history rewrites) are evidence only;
- the entries the workflow adds under the top level `deny:` key, each a violation, by its `commands` and its `executables`;
- the operator commands of the list also through the attempt's launcher path, `LOOP_LAUNCHER`;
- `Read` and `Edit` under the holdout folder, by its path and its real path (m2-14), which `holdout_read` names when one is denied.

So the settings deny everything they denied before m5-08 and also `git stash`, `--no-verify`, the token readers and the added entries. A runner built without the list, by a host that calls the three argument `create`, states the shared `DeniedCommands` list instead. The rules are prefix rules, a guardrail and not a sandbox (plan 11.1): a script written first and run next dodges them, and the sandbox (m5-18) and the audit (m5-27) enforce the list. An option word of a rule only counts where the prefix puts it: `git commit --no-verify -m x` is denied, `git commit -m x --no-verify` is not, and neither is `git reset HEAD~1 --hard`. Claude Code does not normalise `git -C . push`, `git -c x=y push`, `sh -c`, `bash -c` or `/usr/bin/git` either. The list, the classes, the mapping of today's rules to ids and the `deny:` key are decided in [one deny list](../spec-decisions.md#one-deny-list-and-the-policy_denied-event-extension-m5-08).
