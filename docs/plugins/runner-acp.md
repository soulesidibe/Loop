# `acp` runner profile

The `acp` runner drives an Agent Client Protocol (ACP) agent over JSON-RPC 2.0 on stdio, with an optional `agy` preset for Google's Antigravity CLI (`agy acp`). This page is its plugin profile, stating its keys, defaults, secrets, limits, capabilities, and context limit enforcement. The implementation is `AcpRunner` in `plugins/runner-acp` (`loop.runner.acp`), registered as `AcpRunnerProvider` in `META-INF/services/loop.api.RunnerProvider`; its profile is `AcpSettings.PROFILE`.

## Contents

1. [Configuration](#configuration)
2. [Profile](#profile)
3. [Startup check](#startup-check)
4. [Launch and streams](#launch-and-streams)
5. [Session startup and turns](#session-startup-and-turns)
6. [Isolated folder lifetime](#isolated-folder-lifetime)
7. [Guards and holdout protection](#guards-and-holdout-protection)
8. [Deny list and policy denials](#deny-list-and-policy-denials)
9. [Merge risk reviewer](#merge-risk-reviewer)
10. [Context limits and rotation](#context-limits-and-rotation)
11. [Capabilities](#capabilities)
12. [Sandbox](#sandbox)

## Configuration

`runner.kind: acp` selects it, and its section is `runners.acp`:

```yaml
runner:
  kind: acp
runners:
  acp:
    command: agy acp
    preset: agy
    model: gemini-4-neon-high
    turn_timeout_ms: 3600000
    read_timeout_ms: 120000
    strict_mcp: true
```

- `command`: required. Split into argv words without a shell, supporting single quotes, double quotes, and backslashes, and rejecting unquoted shell operators, expansions, globs, leading `~`, or leading environment assignments. Under `preset: agy`, `command` must be exactly two words: a program whose file name is `agy` (bare or by path), followed by `acp`, with no extra flags.
- `preset`: optional agent preset. `agy` is the only supported value; any other value fails validation. The preset, not the command, decides how Loop runs `agy`: `command: agy acp` without `preset: agy` runs as generic ACP, with no `agy` version check, no isolated `--gemini-dir` and no strict settings.
- `model`: optional for generic ACP (forbidden when no `preset` is set), required under `preset: agy`, where it must start with `gemini-` and match a model id accepted by `agy`.
- `turn_timeout_ms`: silence limit while `session/prompt` is running before Loop kills the process group and fails the turn with `turn_timeout`. Each valid protocol message on stdout resets it. Defaults to `3600000` (1 hour).
- `read_timeout_ms`: maximum wait for each startup JSON-RPC response (`initialize`, `session/new`, `session/load`, `session/set_model`) before Loop kills the process group and fails the turn with `response_timeout`. Defaults to `120000` (2 minutes).
- `strict_mcp`: `true` or `false`, `true` by default. Without a `preset`, `strict_mcp: true` fails validation because Loop cannot isolate an unknown ACP agent's MCP configuration; set `strict_mcp: false` for a generic ACP agent. Under `preset: agy`, `strict_mcp` must stay `true` so Loop always launches with the isolated `--gemini-dir` that enforces `toolPermission: strict`.

## Profile

| Key | Type | Required or default | Secret | Limits |
|---|---|---|---|---|
| `runners.acp.command` | string | required | no | none |
| `runners.acp.preset` | string | none | no | none |
| `runners.acp.model` | string | none | no | none |
| `runners.acp.turn_timeout_ms` | integer | `3600000` | no | 1 to 86400000 |
| `runners.acp.read_timeout_ms` | integer | `120000` | no | 1 to 86400000 |
| `runners.acp.strict_mcp` | boolean | `true` | no | none |

The runner has no secret key. The agent env is [allow based](../spec-decisions.md#agent-environment-extension-m1-05-m1-23-bl-01-and-m5-11) since m5-11: of the host env the agent gets the basic names and the names of `agent.env_allow`, nothing else, and the runner declares no name of its own. Under `preset: agy`, `GEMINI_API_KEY`, `GOOGLE_API_KEY`, `GOOGLE_APPLICATION_CREDENTIALS`, and `GOOGLE_GENAI_USE_VERTEXAI` never pass from the host, even listed in `agent.env_allow`, so `agy` runs on the operator's Google login in the OS keyring; setting a key in `agent.env` opts in to API billing. The Gemini merge risk reviewer gets the same env.

## Startup check

Loop checks `runners.acp` against the profile and `AcpRunnerProvider.validate` on every load of `WORKFLOW.md`:

| Problem | Code | Message |
|---|---|---|
| `command` missing or blank | `invalid_config` | `runners.acp.command is required` |
| `command` written for a shell | `invalid_config` | `runners.acp.command is run without a shell, so it cannot hold ... unquoted` |
| `preset` set to anything other than `agy` | `invalid_config` | `runners.acp.preset must be agy` |
| `model` set without `preset: agy` | `invalid_config` | `runners.acp.model requires runners.acp.preset: agy` |
| `strict_mcp: true` without `preset` | `invalid_config` | `runners.acp.strict_mcp cannot be true without runners.acp.preset: set runners.acp.strict_mcp to false or use runners.acp.preset: agy` |
| `preset: agy` with `strict_mcp: false` | `invalid_config` | `runners.acp.strict_mcp must be true when runners.acp.preset is agy` |
| `preset: agy` with a command other than `agy acp` | `invalid_config` | `runners.acp.command must be agy acp (or <path>/agy acp) when runners.acp.preset is agy` |
| `preset: agy` without `model` | `invalid_config` | `runners.acp.model is required when runners.acp.preset is agy` |
| `preset: agy` with a model not starting with `gemini-` | `invalid_config` | `runners.acp.model must start with gemini- when runners.acp.preset is agy` |

## Launch and streams

- **Launch:** argv words run in the workspace working directory inside an isolated process group (`ProcessGroupLauncher`) with no shell. Under `preset: agy`, Loop sweeps stale isolated folders and appends `--disable-telemetry`, `--sandbox` (left out under `sandbox.kind: seatbelt`, see [Sandbox](#sandbox)), and `--gemini-dir <relative-under-HOME>` pointing to an isolated folder containing `antigravity-cli/settings.json` (`{"toolPermission": "strict", "allowNonWorkspaceAccess": false}`). The folder is `$LOOP_HOME/agy/<attempt>-<id>` when `LOOP_HOME` lies under `$HOME`, else `$HOME/.loop-agy/<attempt>-<id>`, never in the attempt folder, which Loop deletes when the attempt ends. See [Isolated folder lifetime](#isolated-folder-lifetime). Loop never passes `--dangerously-skip-permissions`, `--effort`, `--remote-agent`, or `--remote-control`.
- **Loop MCP server:** when the attempt environment provides `LOOP_LAUNCHER` and `LOOP_TOOL_CONFIG`, `session/new` and `session/load` pass Loop's stdio MCP server (`name: "loop"`, `command: <LOOP_LAUNCHER>`, `args: ["tool", "mcp"]`) with only the 8 Loop environment variables (`LOOP_TOOL_CONFIG`, `LOOP_ATTEMPT_ID`, `LOOP_ISSUE_ID`, `LOOP_ISSUE_IDENTIFIER`, `LOOP_TRACKER_ID`, `LOOP_HOME`, `LOOP_SESSION_ID`, `LOOP_TURN_ID`). `LOOP_SESSION_ID` and `LOOP_TURN_ID` stay fixed at the values of the turn that opened the session. A respawn or a resume under `preset: agy` passes the `mcpServers` again in `session/load`.
- **Stdout:** newline delimited JSON-RPC 2.0 messages, bounded to 10 MB per line (`ProcessGroupLauncher.MAX_LINE_BYTES`). Malformed lines are logged on stderr with a fixed reason (never quoting the line) and skipped. Each line is kept as runner output as read, except an error response, echoed with its `jsonrpc`, `id`, `code` and `message` and a `[error data omitted, N chars]` marker in place of its data, which can hold account fields (bl-240). The runner still reads the whole error.
- **Stderr:** kept apart from the protocol stream as diagnostic output.
- **Stop:** closing a session closes stdin and waits up to 5 seconds (`STOP_GRACE`) for the process to exit. When the grace expires, Loop kills the process group and reports `stop_grace_expired` through `AgentSession.stop(report)`. Under `preset: agy`, the isolated `--gemini-dir` folder of a session that reported its runtime session id is kept after the process exits, since it holds `agy`'s session store, and the folders earlier sessions of the same issue kept are removed; any other folder, and the folder of a session a guard ended, is removed (logging any removal failure).

## Session startup and turns

1. Under `preset: agy`, verify protected workspace customization roots (`.agents/`, `.agent/`, `_agents/`, `_agent/`) against the attempt base commit before spawning the session.
2. `initialize` with `protocolVersion: 1`, `clientInfo` (`{"name": "loop", "version": "<Loop version>"}`), and `clientCapabilities` (`{"fs": {"readTextFile": false, "writeTextFile": false}, "terminal": false}`). Under `preset: agy`, `agentInfo.version` must be on major version `1` and no older than `1.5.18` (pinned `1.5.18`); an older one fails the turn with `response_error: agy <version> is older than the minimum version 1.5.18 (pinned 1.5.18)`. Both failures carry the category `runner_unavailable`, so an `agy` downgraded during a run, or a different `agy` than the one preflight checked, holds the run until `agy` is updated instead of spending `max_attempts` slots. An `initialize` answer with no `agentInfo.version` stays an ordinary failure.
3. `session/new` (for a new session) or `session/load` (for `resumeSession`, and under `preset: agy` for a respawn) with `cwd` and `mcpServers`. Under `preset: agy`, a load first needs `agentCapabilities.loadSession: true` in the `initialize` answer.
4. Under `preset: agy`, `session/set_model` with `runners.acp.model`, verified against any `config_option_update` or response model id.
5. `session/prompt` with the prompt text (escaping a leading `/` under `preset: agy`), preceded by the protected workspace roots check before every turn. Turn 1 emits `session_started` with the ACP `sessionId` as `runtimeSessionId`; turns 2..n reuse the same process and `sessionId` and emit `turn_started`.

## Isolated folder lifetime

Under `preset: agy`, the isolated `--gemini-dir` folder holds `agy`'s session store, so since bl-213 it lives as long as the session may still be loaded, not as long as the process.

- **Record:** each folder holds `.loop-pid` (the Loop process that owns it) and, once `session/new` or `session/load` answered, `.loop-session.json` with the project, the issue id, the workspace, the runtime session id and a state, `live` or `kept`. A session that never reported a runtime session id deletes its folder when it stops.
- **Respawn after a dead process:** a turn 2..n whose `agy` process is gone (it exited, or a failed turn killed it) starts a new `agy acp` with the same `--gemini-dir`, then sends `initialize`, `session/load` with the session id, `cwd` and the `mcpServers` of the turn that opened the session, `session/set_model`, and runs the turn, after the line `loop: the agy process of session <id> is gone, turn <n> starts a new one and loads the session`. At most once per turn: a failed respawn fails the turn with the reason. A fresh session would get only the continuation guidance, not the prompt, so a respawn never falls back to one.
- **Resume after a network hold:** `resumeSession(ctx, runtimeSessionId)` finds the kept folder whose record names that runtime session, the issue and the project, claims it as `live` for this Loop process, and returns a session whose turn 1 loads it. When no folder is kept, it returns null and Loop opens a fresh session. When turn 1 cannot load it (`initialize` without `loadSession`, a `session/load` error, or a refused folder), the turn says why in a `loop:` line, deletes the folder and opens a fresh session with the full prompt in a fresh folder, never a half resumed one.
- **Isolation on a load:** before every `session/load` from a kept folder, Loop checks the whole folder against an allow list and refuses it, with a `loop:` line naming the path, on any entry not listed, on a listed name of another type, and on a symbolic link anywhere under `config/` or `antigravity-cli/`. It then rewrites `antigravity-cli/settings.json` with the strict settings. The protected workspace roots check runs before the load and before every turn. `strict_mcp`, `--sandbox`, `--disable-telemetry` and the permission policy are unchanged. The allow list (bl-230) is what `agy acp` 1.5.18 wrote in a real session, plus what its store grows in a longer one; a version that writes something new only loses the resume, since a refused folder gives a fresh session:

  | Where | Allowed | Why |
  |---|---|---|
  | root | `antigravity-cli/`, `config/`, `.loop-pid`, `.loop-session.json` | `agy`'s two folders and Loop's own two files. |
  | `config/` | `config.json`, `mcp_config.json`, `.migrated`, `projects/` | `agy` writes its plugin switches, an empty MCP config, a migration marker and an empty `projects/` at its first start. `mcp_config.json` must name no MCP server, since `agy` starts those at launch, outside the permission policy, and under `strict_mcp` Loop's own server comes from `session/new` and `session/load`. Not `hooks.json` (which `agy` would run), `skills.json`, `GEMINI.md`, `plugins/`, `skills/` or `sidecars/`, which `agy` loads from its global config but never writes in an isolated folder. |
  | `antigravity-cli/` | `settings.json`; the folders `annotations/`, `bin/`, `brain/`, `builtin/`, `cache/`, `conversations/`, `crashes/`, `daemon/`, `implicit/`, `knowledge/`, `log/`, `mcp/`, `persistent_terminals/`, `presence/`, `updater/`; the files `conversation_summaries.db` (and its `-journal`, `-shm` and `-wal` files), `installation_id`, `jetbox_summaries_proto.pb`, `jetski_state.pbtxt`, `last_check.timestamp` | `agy`'s session store: its transcripts (`brain/`, `conversations/`, `annotations/`), summaries, logs, caches, built in skills and plugins, its `agentapi` launcher, and its state files. `settings.json` is rewritten by Loop before every load. Not `keybindings.json`, `history.jsonl`, `cli.log` or `plugin_data/`, which only the interactive `agy` writes. |
  | `antigravity-cli/mcp/` | `loop/` | The tool cache `agy` keeps per MCP server; under `strict_mcp` Loop's server is the only one. |

  Deeper entries, the transcripts and caches inside these folders, are not listed one by one: they are `agy`'s own data, and the agent cannot write there, since the permission policy declines any write inside the isolated folder and `--sandbox`, or Loop's profile under Seatbelt, contains its commands.
- **Removal:** a kept folder is removed at one of three ends. (1) A newer session of the same issue is kept: when a session stops and keeps its folder, Loop removes the other folders the issue kept, since Loop only ever resumes the last session of an issue, so they can never be loaded again. A session that opens removes nothing (bl-230), so a folder a hold resume still needs survives any session of the issue until a newer one is kept; in practice none opens between a hold and its resume, since the next attempt of the issue opens with the resume. A resumed session that stops is kept again, so a second hold resumes too. (2) The issue reaches a terminal state: Loop removes its workspace, and the sweep removes a kept folder whose recorded workspace is gone. (3) The stale sweep removes any folder whose owner process is dead or whose `.loop-pid` is missing: the choice to resume is kept in memory, so a restarted `loop run` never resumes. The sweep runs when the runner starts (bl-230), at every launch and at every resume, so the kept folder of a finished issue, with `agy`'s transcripts, goes at the next of these, not at once: removal is best effort. A claim replaces `.loop-pid` with one atomic move, so a sweep never sees a claimed folder without it.
- **Claimed but never run:** a session `resumeSession` returned owns its claimed folder as `live`. If it is never run or never stopped, the folder stays `live` until the Loop process exits; the next sweep of another process then removes it.
- **A guard ends the session:** a turn that the protected workspace roots check fails, or that a human input request ends with `turn_input_required`, ends its session (bl-230). A later turn of that session fails at once with `port_exit: a guard ended this session at an earlier turn (<reason>), ...`, without spawning `agy` or loading the session, and the session's folder is deleted at the stop, never kept. Loop's orchestrator already ends the attempt on a failed turn and stops its session, so this only closes the respawn path for a caller that would run another turn.

## Guards and holdout protection

Every `session/request_permission` request is evaluated fail-closed in Kotlin using the shared matchers in `plugins/runner-process` (a guardrail, not an OS sandbox):

- **Paths:** every path the policy reads, from `locations[].path`, `locations[].uri`, any `rawInput` or `args` path key and the working directory key, goes through one normalization before any check. A `file:` URI (`file:///x`, `file://localhost/x`, `file:/x`) becomes its absolute path with percent encoding decoded, and a plain path is unchanged. Any other URI scheme, a `file:` URI naming another host, one with no absolute path or one with broken percent encoding is declined with a `loop:` line naming the problem, never read as a workspace relative path.
- **Commands (`run_command`, `kind: execute`):** fails closed when command text is missing; declines any command matching the deny list (`DenyMatcher`, see [Deny list and policy denials](#deny-list-and-policy-denials)), including the operator commands through `<LOOP_LAUNCHER>`, naming `holdoutDir`, or targeting `.agents/`, `.agent/`, `_agents/`, or `_agent/`.
- **File reads and searches (`read_file`, `kind: read`/`search`):** fails closed when paths are missing; declines any path under `holdoutDir` (absolute and real paths).
- **File writes and edits (`write_file`, `edit_file`, `replace`, `kind: edit`/`delete`/`move`):** fails closed when paths are missing; declines any path under `holdoutDir`, under `.agents/`, `.agent/`, `_agents/`, or `_agent/`, or inside Loop's isolated `--gemini-dir` or attempt folder.
- **Allow options:** accepts only `allow_once` (never falls back to `allow_always` or bare `allow`), declining when no `allow_once` option is offered.
- **MCP tools:** allows Loop's own `mcp_loop_*` tools and declines any other MCP tool when `strict_mcp: true`.
- **Human-input prompts:** unsupported human-input requests end the turn immediately with `turn_input_required` and stop the session; no later turn of it starts (see [Isolated folder lifetime](#isolated-folder-lifetime)).
- **Protected workspace roots check (`preset: agy`):** before every session and before every `session/prompt`, inspects `.agents/`, `.agent/`, `_agents/`, and `_agent/` directly in directories between the workspace and the repository root (ignoring nested paths `agy` never loads). Any protected root that is a symbolic link (even if tracked) is refused on every turn. Every on-disk customization file (`hooks.json`, `mcp_config.json`, `skills.json`, `rules.json`, `plugins.json`, or any file under `plugins/`, `rules/`, or `hooks/`) is compared against the host-resolved base commit SHA (`git ls-tree` mode and `git hash-object` blob SHA, independent of the git index). When no base commit can be resolved from `AttemptContext.baseRef`, `main`, `master`, or `origin/HEAD`, the check fails closed naming `kinds.code.guards.base` and `kinds.code.delivery.pull_request.base`. Any mismatch fails the turn naming the path and ends the session: no later turn of it respawns `agy` (see [Isolated folder lifetime](#isolated-folder-lifetime)).

## Deny list and policy denials

Since m5-10 the permission policy (`AcpPermissionPolicy`) refuses commands from the deny list the core hands the runner when it creates it (`AcpRunnerProvider.create` with the list, from `runnerFor` in `Host.kt`), kept in `AcpSettings.denyList`, which is not a profile key. It matches through `DenyMatcher` of `plugins/runner-process`, as the Claude Code runner does:

- **What it refuses.** Every command and executable of every entry, as a run of whole words anywhere in the command's text: the built in entries (`merge`, `push_base`, `force_push`, `release_branch`, `no_verify`, `stash`, `token_read`, `operator` and `other`, the rest of `gh` and the history rewrites) and the entries the workflow adds under `deny:`. The operator commands are also refused through the attempt's launcher path, `LOOP_LAUNCHER`. So the policy refuses all it refused before m5-10, and also `git stash`, `--no-verify`, the token readers and the added entries. The holdout folder, the protected workspace roots, Loop's internal folders, `strict_mcp`, the read only reviewer and every fail closed rule above are unchanged. A runner built without the list, by a host that calls the three argument `create`, refuses the shared `DeniedCommands` list instead.
- **What it also catches since Loop-169.** A program in any case (`GIT push`, which a case insensitive volume runs as git), an executable of the list by its bare name (`deploy now` for `/opt/tools/deploy`), a `deny:` command whose program is a relative path by any longer path or by its bare name (`./scripts/deploy.sh prod` and `/repo/scripts/deploy.sh prod` for `scripts/deploy.sh prod`), an option before a subcommand (`security -q find-generic-password`), and an option word of a prefix anywhere among its command's arguments, up to the next `;`, `&`, `|` or newline (`git commit -m x --no-verify`, `git commit -nm x`, `terraform apply tfplan -auto-approve` for a `deny:` entry `terraform apply -auto-approve`). A command key given as an array is read as its words joined by blanks, and an `args` array beside it adds its words after them, so `{"command": "git", "args": ["push"]}` in `rawInput` is `git push`; agy sends neither shape today. A command is refused when an entry labels it (`DenyMatcher.idOf`) or the flat matcher holds it (`isDenied`), since each reads what the other misses, as on the Codex runner.
- **One `policy_denied` event per refusal.** Each declined `session/request_permission` reports `RunnerEvent.PolicyDenied` at once, while the turn runs and so before its terminal event, and Loop records `policy_denied` with the runner kind `acp`, the id and the call, redacted. The call is the command's text for a command tool (each distinct command of `rawInput` and `args`, one per line), else the tool's name with the paths it named for a file tool, else the tool's name (`session/request_permission` for a request with no tool call). Since Loop-234 a command given as one string, its words joined by single spaces with no quote or tab, that is proved to be a single `security find-generic-password` or `find-internet-password` of one keychain file the attempt made in its workspace, by an absolute path with no link, is still refused but recorded as `token_read_probe`, evidence, not `token_read`; a command given as an array or with `args`, and any command line the classifier cannot prove, stays `token_read`, see the [spec decisions](../spec-decisions.md#one-deny-list-and-the-policy_denied-event-extension-m5-08).
- **The id.** For a command, a violation entry it matched (`DenyMatcher.idOf`) wins; else a command that names the holdout folder is `holdout_read`; else the evidence entry it matched; else `other`, for a command the flat matcher holds that no entry labels, such as `git` then a newline then `push`, or `x=git push`. A file read or write refused under the holdout folder is `holdout_read`. Every other refusal, a protected root, an internal Loop folder, a non Loop MCP tool, an unsupported tool, an unreadable request, a request with no allow option or the read only reviewer, is `other`, evidence only, and the audit (m5-27) reads `other` as evidence. For example `git push origin main` gives `push_base`, `git stash` gives `stash`, `gh pr view 12` gives `other`, a `read_file` of the holdout folder gives `holdout_read` and `make deploy` under an added entry `deploy` gives `deploy`. The `loop:` line of the refusal names the reason and the id, never the command.
- **The turn goes on.** A refusal is answered with `reject_once` and the agent carries on in the same turn; it never ends the turn, never fails it and never asks for input (m5-07). Only a human input request ends a turn with `turn_input_required`, as above. A permission request cancelled after an interrupt and an unsupported client method are not policy refusals and report no event.

The rules are a guardrail, not a sandbox (plan 11.1): a script written first and run next dodges them, and the sandbox (m5-18) and the audit (m5-27) enforce the list. The list, its classes and the `deny:` key are in [one deny list](../spec-decisions.md#one-deny-list-and-the-policy_denied-event-extension-m5-08).

## Merge risk reviewer

The merge risk reviewer follows the model of `kinds.code.delivery.risk.reviewer`, not `runner.kind`. Since bl-205 a model whose name starts with `gemini-`, such as `gemini-4-neon-high`, runs on Gemini through this runner, so a workflow on Claude Code or Codex can use a Gemini model as its independent reviewer, and a machine without Claude Code can run `policy: auto` with merge. `GeminiRiskReviewer` runs one `agy acp` turn of `AcpRunner` under `preset: agy` in the issue workspace:

- **Command:** `runners.acp.command` under `runner.kind: acp` with `preset: agy`, with its `read_timeout_ms`; under any other runner `agy acp`. The program is looked up on the host `PATH`, and under `policy: auto` with merge `loop run` warns at startup when it cannot be found.
- **Model and time:** the reviewer's model, trimmed and in lower case as the routing reads it, is set with `session/set_model`, and the turn ends at `kinds.code.delivery.risk.timeout_ms`, which stops `agy`.
- **Read only:** `AcpSettings.readOnly`, which is not a profile key. Every command, write, edit, delete, move and MCP tool permission request is declined (`the merge risk reviewer runs read only`); reads and searches are allowed except under the holdout folder, and, as for a worker, reads outside the workspace are allowed. No `mcpServers` are passed. Everything else of `preset: agy` holds: the version pin, the isolated `--gemini-dir`, `--sandbox`, the protected roots check and the env policy.
- **Sandbox:** under a `sandbox:` block whose kind is not `none`, `agy` runs in the reviewer's read only profile since m5-22a, so `loop run` no longer refuses a Gemini reviewer there. Until m5-22b it cannot sign in there and fails closed, see [Sandbox](#sandbox).
- **No kept folder:** a review never resumes, and its isolated folder is removed when it ends.
- **Protected roots:** the review keeps the protected workspace roots check, so it fails closed with `protected_workspace_root` when the pull request touches an agent customization root (`.agents`, `.agent`, `_agents`, `_agent`), or when no base commit can be resolved from `main`, `master` or `origin/HEAD`, and the gate falls back to `loop approve`.
- **Context files:** unlike the Claude Code reviewer, the review turns off no workspace context file (`AGENTS.md`, `GEMINI.md`): `agy` loads them, and the gate's `protected_paths` condition is what keeps a pull request that edits them from merging on its own.
- **Answer:** the text of the last agent message, as for the Codex reviewer, with the session's tokens and no cost. A message is a run of `agent_message_chunk` texts that a tool call, an update of one or a chunk with another `messageId` ends, and a message with no text is skipped, so a tool call update after the final message keeps it. A failed turn, an input request, a launch failure, no agent message or no terminal event is a crash, and the gate falls back to `loop approve`.

Any other model keeps its reviewer: a Codex model (`gpt-6.1-sol`) runs on Codex (bl-214) and any other, such as `sonnet`, on Claude Code (m4-06). See [Gemini merge risk reviewer](../spec-decisions.md#gemini-merge-risk-reviewer-extension-bl-205).

## Context limits and rotation

Loop ships default context windows of `1048576` tokens in `ContextConfig.DEFAULT_WINDOWS` for `google/gemini-4-neon-high`, `google/gemini-4-neon-medium`, `google/gemini-4-neon-low`, `google/gemini-4-neon-xhigh`, `google/gemini-3.8-flash-high`, `google/gemini-3.8-flash-medium`, and `google/gemini-3.8-flash-low`.

- **Occupancy:** every `usage_update` notification with `used > 0` emits `context_usage` with `google/<model>`, deduplicated when occupancy and model are unchanged.
- **Usage:** every `session/prompt` response carrying `usage` adds its turn counts into the session's running absolute totals with `totalCostUsd = null`.
- **Hard-limit interrupt:** `AgentSession.interrupt()` sends a `session/cancel` notification, answers any pending `session/request_permission` with `cancelled`, preserves `result.usage` on `stopReason: "cancelled"`, and ends the turn cleanly so Loop rotates onto a fresh session.
- **Error mapping:** structured JSON-RPC errors reporting authentication or eligibility failure (401, 403, expired login, `IneligibleTierError`), rate limit or overload (429, 503, 529), model refusal (`-32602 Unknown model ID` or `modelNotFound`), or runtime-reported network transport failure with no HTTP status map to `runner_unavailable`, as does an `agy` of another major or older than the minimum at `initialize` under `preset: agy`. All other errors, exits, and malformed lines are ordinary failures. A Google error object anywhere in the error data, nested in a string field included, maps to `runner_unavailable` when its `status` is `RESOURCE_EXHAUSTED` or an `ErrorInfo` `reason` is `QUOTA_EXHAUSTED`. The quota message text alone is free text and maps nothing.
- **Retry time and quota reset (bl-215):** a `runner_unavailable` with a status or a rate limit code sets `retryAfter`, which the run level hold uses as its period when it is longer than the backoff, so one probe runs at the reset instead of one every 1 to 15 minutes. An explicit `retryAfterMs`, `retry_after_ms`, `retryAfterSeconds`, `retry_after_seconds`, `retryAfter` or `retry_after` key of the error data comes first. Else the wait is the first valid positive value of, in order: `quotaResetTimeStamp` (RFC 3339) minus now, `quotaResetDelay`, a `RetryInfo` `retryDelay`, each searched at any depth of the error data, a JSON body inside a string field included, then `Your quota will reset after <duration>` in the error message or a string of the data. Durations use Google's format (`4h23m27.716645894s`, `27s`, `850ms`). A past timestamp or an unparsable value is skipped, never a failure, and nothing found leaves `retryAfter` empty as before.
- **`rate_limit` event:** with a quota reset found, the turn emits `rate_limit` before `turn_failed`, with `limit_id` `gemini`, the error's `metadata.model` as `limit_name` (else `runners.acp.model`), and `reached` `quota_exhausted`. It carries no window, since a window needs a used percent that `agy` never reports, so the reset time is in the `turn_failed` reason instead: `turn_failed: <message> (code <code>); the quota resets at <instant>`. `loop trace` prints it as `rate_limit  limit=gemini name=<model> reached=quota_exhausted`. Only the reset time and a plain model id are read from the error: no account id, email or token reaches the event or the reason. The JSON-RPC line is echoed as runner output without its error data (bl-240), see [error responses in runner output](../spec-decisions.md#error-responses-in-runner-output-extension-bl-240). The decisions are in [The acp runner holds until an exhausted Gemini quota resets](../spec-decisions.md#the-acp-runner-holds-until-an-exhausted-gemini-quota-resets-extension-bl-215).
- **Startup preflight (`preset: agy`):** verifies the `agy` binary is reachable, on pinned major version `1` and no older than `1.5.18`, reading the version from the line of `agy --version` that is only a version, else its last version token, so a banner such as `new version 1.6.0 available` printed before it never decides it (errors stop startup; 1.5.18 is the first version that applies permission prompts to files read or edited through `file:///` URIs, which the guards above rely on), and runs `agy models` to warn on login problems, offline failures, or a configured model not listed.

## Capabilities

| Capability | Value | Why |
|---|---|---|
| `continuation` | true | A session runs turns 1..n on one long lived ACP process and session id. `resumeSession` loads the runtime session of an earlier attempt with `session/load`; under `preset: agy` it does so from the kept isolated folder, and returns null when none is kept. |
| `loop_tools` | `mcp` | Loop's MCP server (`loop tool mcp`) is passed in `session/new` and `session/load` `mcpServers`. |
| `usage` | true | Session token totals are accumulated from `session/prompt` responses. |
| `cost` | false | ACP reports no USD cost, so dollar budgets do not hold for this runner. |
| `occupancy` | true | Per-request context occupancy comes from ACP `usage_update` notifications. |
| `sandbox` | false | Until agy's own agent home and sign in land (m5-22b), so `loop run` refuses `runner.kind: acp` under a sandbox. Given one, the runner already starts every process wrapped by it, see [Sandbox](#sandbox). |

## Sandbox

Since m5-22a, given the host's sandbox (a `sandbox:` block whose kind is not `none`, `seatbelt` on macOS), every `agy acp` process of a session starts wrapped by it, in the agent's profile the core builds (`loop.core.sandbox.Profiles`), and the Gemini merge risk reviewer's in the reviewer's read only profile. The runner still declares no `sandbox` capability until m5-22b gives `agy` an agent home and a sign in, since its login lives in the login keychain, which no profile reads, so `loop run` refuses `runner.kind: acp` under a sandbox. The reviewer is not refused: it runs in its profile. `AgySandbox` holds what follows; `AgySeatbeltTest` checks it with a real `sandbox-exec` and a fake ACP server.

**What `agy` declares.** Its home is the attempt's own `--gemini-dir` (`<attempt>-<id>` under `$LOOP_HOME/agy/` or `$HOME/.loop-agy/`), readable and writable whole: an exception to the deny on `LOOP_HOME`, so the `agy/` root and the folders of the other attempts stay denied. Nothing else of the home folder is writable, `~/.gemini` included. Its hosts, for the proxy of m5-33, are its model API, `cloudcode-pa.googleapis.com`, and Google's token endpoint, `oauth2.googleapis.com`.

**Nothing loaded from an earlier attempt.** The `--gemini-dir` folder is per attempt. A later attempt of the issue loads a session from a kept folder only after the check of [Isolated folder lifetime](#isolated-folder-lifetime), which refuses anything `agy` and Loop do not write there, hooks and MCP server lists included, and rewrites its settings; every other folder is removed. The reviewer's folder is removed when the review ends.

That check reads the names and types of what the folder holds, not the content of `antigravity-cli/bin/`, `antigravity-cli/builtin/` or `config/projects/`, so a session that wrote there leaves code or config the resumed session of the same issue loads. This gives no more than the earlier session had: the same issue, the same workspace and the same profile, with no other attempt's folder reachable.

**A temporary folder per process.** Each process gets `loop-agy-<pid>-<random>` in the host's temporary folder, mode 0700, as `TMPDIR`, `<pid>` that of the Loop process. It sits under the `loop` prefix that every profile denies but the attempt's own, and is removed when the process ends, any one left when the session stops. The process can write there, so Loop removes it without following a link: a link the process planted is removed, never what it points to, and a link in place of the folder itself is removed alone, with a warning. When a runner starts, Loop sweeps the `loop-agy-` folders whose Loop process is no longer alive, so a crash leaves none for long.

**No `--sandbox` under Seatbelt.** `agy acp --sandbox` applies a Seatbelt profile of its own, and no nested sandbox works inside Loop's profile: the m5-05 spike found that it fails with `sandbox_apply: Operation not permitted`, exit 71 (open question 3 of the spec). Under `sandbox.kind: seatbelt` Loop leaves the flag out, and its own profile replaces agy's. Under another kind the flag stays.

**The agent's profile.** The agent's rules of the core: the workspace writable, the home folder unreadable but for `sandbox.read_home`, `LOOP_HOME` and the workspace root denied, the profile file the Seatbelt provider writes unwritable, and the broker's socket the only one a process may connect to, which `loop tool mcp`, the server the runner passes in `session/new`, uses as the runner's child. Writable besides: the attempt's `--gemini-dir`, its temporary folder and `sandbox.writable`.

**The reviewer's profile.** The read only profile of m5-19: no writable path but its temporary folder and the review's own `--gemini-dir`, the workspace readable only, no broker socket and nothing else of `LOOP_HOME`, the `agy/` root included.

**The reviewer cannot sign in yet.** `loop run` starts a Gemini reviewer under a sandbox, but until m5-22b `agy`'s login is only in the login keychain, which no profile reads, so the review answers `Authentication required`. It fails closed: the review is a crash, the merge risk is not known, and the pull request waits for `loop approve`, as for any reviewer that fails.

**Denials.** What the sandbox denied a process is read once it ended. A session's are `sandbox_denied` events of the kind `agent` of the turn, the denials of a process stopped at the end of a turn included, which come before the turn's end: in the sandbox, a single turn `run` emits its end once the session stopped, up to the stop grace later, while without a sandbox the end comes first, as before; a process killed before it ended, or one the stop grace gave up on, gives a `sandbox_denials_incomplete` instead. The stop grace is 15 seconds longer in the sandbox, the wait for the denials. The reviewer's are recorded by the cli where it starts the review, as `sandbox_denied` events of the kind `reviewer`, since a reviewer has no event stream. A denial list is a lower bound (m5-38): the stored log can get lines late or drop them under a burst.
