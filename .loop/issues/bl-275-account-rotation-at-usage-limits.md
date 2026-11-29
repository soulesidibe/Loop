---
id: bl-275
title: "Account rotation at usage limits"
state: todo
priority: 3
labels: [needs-triage]
blocked_by: []
---

## Parent

None. Backlog, not scheduled in a milestone.

## What

Found on 2026-11-29 while comparing Loop with claw-orchestrator (github.com/Enderfga/claw-orchestrator).

What is known:

- Today Loop waits when a runner hits its usage limit. bl-215 holds the run until an exhausted Gemini quota resets, reading the reset time from the 429, and the codex-app-server runner receives rate limit windows. Nothing switches to another account, so a long backlog stalls for hours on a subscription limit.
- claw-orchestrator rotates between Claude accounts, per its `skills/references/multi-engine.md`:
  - accounts are listed in `~/.claw-orchestrator/claude-accounts.json` (`accounts`, a `rotation` order, `default: auto`, `switchAt: 0.95`), each an OAuth subscription token, an API key or an Anthropic compatible gateway, with the secret read from an env variable or a `tokenCommand`, and the file refused unless it is mode 600;
  - reactive: a turn refused with `usage_limit_reached` moves the session to the next account in order and sends the same turn again on the same conversation, at most once per account;
  - proactive: before a turn, a usage window past `switchAt` moves it first;
  - a refused account is skipped until its window resets, shared across sessions;
  - it never falls back to another engine, and the pages do not say what happens when every account is exhausted.
- In Loop terms this is a per runner list of credentials, and the run level hold becomes a switch while another credential is free.

Questions for triage:

- Per runner (Claude Code, Codex, `agy`), or Claude Code first?
- Does the attempt continue on the new account (same session, if the runtime allows resuming under another login), or does a new attempt start with the session brief, as after a rotation?
- Where do the credentials live? They must stay out of `WORKFLOW.md`, out of the tool config snapshot and out of every log, as the GitHub token does.
- The ledger should name the account per turn (a label, never the secret), so spend per account can be read. Do the spend budgets stay per project, or also per account?
- Is falling back to another runner when every account is exhausted part of this, or of M7's engine handoff?
- Do subscription terms allow automated rotation between accounts? Check before building it.

## Acceptance criteria

To be written in triage.

## Comments

2026-11-29 filed from the claw-orchestrator comparison.
