---
id: bl-274
title: "Generic ACP runner with presets for OpenCode, Goose, Pi and Kilo"
state: todo
priority: 2
labels: [needs-triage]
blocked_by: []
---

## Parent

None. Backlog, not scheduled in a milestone.

## What

Found on 2026-11-29 while comparing Loop with other agent runtimes and harnesses.

What is known:

- `plugins/runner-acp` exists but is shaped around one agent. `AcpSettings` accepts `agy` as the only `preset`. Without a preset, `model` is forbidden and `strict_mcp` must be false, because Loop cannot isolate an agent it knows nothing about. So any other ACP agent runs today without model choice, without strict MCP and without the guardrails, version floor and isolation folder the `agy` preset gives.
- Most popular open runtimes now speak ACP. Checked on 2026-11-29 against the ACP registry (agentclientprotocol.com/overview/agents) and each project's docs:
  - built in: OpenCode (`anomalyco/opencode`), Goose (`aaif-goose/goose`, `goose acp`), Kilo Code (`kilo acp`), Cline, Qwen Code, Gemini CLI, OpenHands;
  - through an adapter: Pi (`earendil-works/pi`, `pi-acp`), Codex (`codex-acp`);
  - no ACP found: Aider, Crush, mini-swe-agent.
- One generic runner with a preset per agent would reach most of them, where a dedicated runner per runtime would not scale. PLAN section 5 already names `acp` as the runner for "any agent that speaks the Agent Client Protocol".
- What each `agy` preset piece does and would need per agent: the model flag, the isolated config folder so the user's own config does not leak into an attempt, the guardrails (no `git push`, no `gh`, no history rewrite, no `loop approve` or `loop resume`, no holdout reads), the version pin and floor, quota or rate limit classification (bl-215 for Gemini), session resume (bl-213) and usage and occupancy reporting.

Questions for triage:

- Which agents first? OpenCode and Pi are the most popular open ones. Goose has the widest provider list.
- One preset per agent, or a generic profile in `WORKFLOW.md` (command, model flag, config folder variable, hook mechanism) with presets only as named defaults?
- How are the guardrails enforced per agent? `agy` uses workspace `.agents/hooks.json`. OpenCode, Goose and Pi each have their own permission or hook system, which needs a spike each, as the `agy` spike of 2026-11-24 did.
- Does each agent report token usage and context occupancy over ACP? Without them, budgets and the 25 percent rotation do not work.
- Should Codex keep its app-server runner, or could it move to `codex-acp`? Probably keep it, since the app-server gives rate limit windows.

## Acceptance criteria

To be written in triage.

## Comments

2026-11-29 filed from the runtime comparison.
