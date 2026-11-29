---
id: bl-276
title: "New check types: HTTP probes, screenshots and metrics against the base"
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

- Loop's verify contract has `command`, `changed_line_coverage`, `acceptance_commands`, `diff_policy` and holdout checks. Anything else is written as a `command` that a script turns into an exit code.
- claw-orchestrator's acceptance contracts have richer types, per its README: HTTP probes, screenshots, and metrics compared with the base commit. They give the same verdicts as Loop (verified, refuted, unverified).
- A metric against the base is the one Loop cannot express well today: "bundle size does not grow more than 2 percent" or "benchmark not slower" needs the base measured in the same conditions. The merge check already fetches the base, so the value could be measured there.
- HTTP probes and screenshots matter for `content` kinds and web apps, and screenshots for the device resources (`resource-android`, `resource-ios`).

Questions for triage:

- Which of the three is worth a type, and which stays a `command` with a documented script?
- For metrics: where is the base measured (a second workspace, the merge check's merged head, a cached value per base commit), and how is noise handled for timings?
- For screenshots: what decides pass or fail, a pixel diff against a stored reference, or a review by a model? A model verdict would break "checks the agent did not write, run in code".
- Do these belong in core verify or as `CheckType` plugins (PLAN section 12)? Plugins, most likely.
- Read claw-orchestrator's contract docs first for the exact semantics before deciding.

## Acceptance criteria

To be written in triage.

## Comments

2026-11-29 filed from the claw-orchestrator comparison.
