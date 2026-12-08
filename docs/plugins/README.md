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
