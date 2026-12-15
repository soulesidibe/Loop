# Plugins

Loop ships built-in plugins for trackers, runners, sandboxes, resource providers, and exporters. Each profile page documents the `WORKFLOW.md` keys, defaults, secrets, capabilities, and limits of that plugin.

Terms follow [`CONTEXT.md`](../../CONTEXT.md). For setup commands (`loop sign-in`, `loop keychain`, and `sandbox:`), see [sandbox, sign-in, and authentication](../sandbox-and-auth.md).

## Trackers

| Kind | What it does | Profile |
|---|---|---|
| `files` | Reads and updates issues stored as Markdown files in a repository folder. | [tracker-files.md](tracker-files.md) |
| `github` | Reads and updates GitHub issues and labels, and delivers verified work as pull requests. | [tracker-github.md](tracker-github.md) |

## Runners

| Kind | What it does | Seatbelt sandbox | Profile |
|---|---|---|---|
| `claude-code` | Runs Claude Code headless as one long-lived process per attempt. | Supported (`loop sign-in claude-code`) | [runner-claude-code.md](runner-claude-code.md) |
| `codex-app-server` | Drives the Codex app server over JSON-RPC on stdio. | Supported (`loop sign-in codex`) | [runner-codex-app-server.md](runner-codex-app-server.md) |
| `acp` | Drives an Agent Client Protocol (ACP) agent over JSON-RPC on stdio, including the `agy` preset for Gemini via Antigravity CLI. | Supported (`loop sign-in agy` for `preset: agy`) | [runner-acp.md](runner-acp.md) |
| `command` | Runs any shell command as the agent, one process per turn. | Not supported (`sandbox.kind: none` only) | [runner-command.md](runner-command.md) |

### Runner checks of loop doctor

A runner plugin gives `loop doctor` its lines (r1-10) through an optional hook of `RunnerProvider` in `plugin-api`:

```kotlin
fun doctor(config: Map<String, Any?>, env: AgentEnvPolicy, sandbox: RunnerSandbox?): List<RunnerDoctorCheck>
```

`config` is the section `runners.<section>`, read as `validate` reads it, `env` the agent env policy `create` gets, and `sandbox` the sandbox `create` would get, null under `sandbox.kind: none`. Each `RunnerDoctorCheck` has a status (`OK`, `WARN` or `FAIL`), a name, what it found and, for a line that is not `OK`, the fix. `loop doctor` prints it as `<status> runner <kind> <name>: <found>. Fix: <fix>.` The built in runners name their lines `cli`, `version` and `sign in`, and share the lookup, the probe and the agent home login check of `RunnerDoctor` in `plugins/runner-process`. A hook:

- finds the CLI the way the runner does, on the `PATH` of the agent env, and stops at a `FAIL` line with the install step when it is missing. That `PATH` is the one of `env.hostEnv`: `loop doctor` gives Loop's own `PATH` with the launcher folder first, as `loop run` gives its agents, and `agent.env` cannot set `PATH`;
- checks the version as the runner's startup checks do, against its pinned major;
- checks the sign in by the cheapest probe the CLI offers that makes no model request: in the runtime's agent home under a sandbox, with `loop sign-in <runtime>` as the fix, else the user's own login. A CLI with no such probe gives a `WARN` line, "sign in not checked", never a model turn;
- changes nothing, writes no file and never prints a secret value or the account a login names. The one step it shares with `loop run`: the agent home login check of `RunnerDoctor` unlocks the agent keychain with its empty password, as `loop run` does before it starts.

The default reports nothing, so a runner plugin built before it still loads, and `loop doctor` prints one `warn` line saying the runner has no checks. What each built in runner checks is in [check the machine with loop doctor](../self-hosting.md#check-the-machine-with-loop-doctor).

## Sandboxes

| Kind | What it does | Profile |
|---|---|---|
| `seatbelt` | Wraps agents, checks, holdout checks, and workspace hooks in macOS Seatbelt profiles via `sandbox-exec` and records denials. | [sandbox-seatbelt.md](sandbox-seatbelt.md) |

## Resource providers

| Kind | What it does | Profile |
|---|---|---|
| `ios-simulator` | Creates or clones, boots, grants, and cleans up isolated iOS simulators for agents and checks. | [resource-ios.md](resource-ios.md) |
| `android-device`, `avd` | Grants connected Android devices by serial or boots configured AVD emulators for agents and checks. | [resource-android.md](resource-android.md) |

## Exporters

| Kind | What it does | Profile |
|---|---|---|
| `otel` | Exports Loop's redacted events as OpenTelemetry traces over OTLP. | [export-otel.md](export-otel.md) |
