---
id: m4-45
title: "Write the M5 issues"
state: done
priority: 2
labels: [ready-for-human]
blocked_by: [m4-44]
---

## Parent

[Loop, M4](../specs/loop-m4.md)

## What

Like m3-29: the M5 issues are written from the plan and from what M4 taught, after updating the spec where M4 proved it wrong. M4 closes with this issue.

- **M5 is permissions hardening** (PLAN 11.2 and 17 M5): a sandbox for every worker in local mode, a worker token that cannot merge, branch protection, an audit after every attempt, approvals in the middle of a run. bl-28 is its seed, deferred to M5 in m3-29.
- **Carrying open M4 issues:** each open M4 issue is carried into M5 or closed, with its reason in a comment on it. Likely candidates, since they do not gate the exit: reactions (m4-34 to m4-37), observability (m4-38 to m4-42, m4-54) and the Android provider (m4-28).
- **Backlog:** the `deferred` issues waiting for M4 to close (bl-14, bl-116, bl-118 for check types; bl-60, bl-90, bl-91, bl-97 once Actions billing returns; bl-151) each get a keep, schedule or close line, as m3-29 did.
- **A gap left by M4:** PLAN 6.2 says a kind "sets the runner", and no M4 issue builds it. Kinds with their own runner are left out of M4 by the m3-29 decision, and recorded here as a gap in PLAN 6.2 and 20.
- **Spec:** a new M5 spec in `.loop/specs/`, and the M4 spec updated with what M4 changed, listed in a comment here.

## Acceptance criteria

- [x] The M4 spec is updated with what M4 changed, and the changes are listed in a comment here.
- [x] The M5 spec exists in `.loop/specs/`, with stories, implementation decisions and testing decisions.
- [x] The M5 issues exist in the tracker, sliced vertically, with checkable acceptance criteria, runnable ones where a command checks them, and blockers.
- [x] Each open M4 issue is carried into M5 or closed, with its reason in a comment on it.
- [x] Each `deferred` backlog issue waiting for M4 gets a keep, schedule or close line in a comment on it.
- [x] Kinds with their own runner are recorded as a gap in `docs/PLAN.md` sections 6.2 and 20 (judgment).
- [x] `docs/PLAN.md` (status line, section 17 M4 and M5, section 19 risks, section 20 open questions) matches (judgment).

## Comments

2026-11-18 soule: written in m3-29.

2026-11-18 soule: revised after the Fable 5.2 review of the M4 issues (m3-29).

2026-11-27 soule: the first M5 run must prove `ask`, `loop answer`, the per tracker limit and the resource tools on Codex, see bl-270 (from m4-44).

2026-11-27 soule: M5 decisions, before the spec.

- Sandbox: a sandbox plugin seam. macOS Seatbelt (`sandbox-exec`, a profile generated per attempt: the workspace writable, home secrets unreadable, a stripped environment) is built in M5; a container plugin comes later, for Linux and cloud mode.
- Worker token: a fine-grained personal access token per project, contents and pull requests write, no admin and no workflow scope, kept in the Keychain. Merging is blocked by branch protection, not by the token alone.
- Branch protection: in M5, on Loop's `main` and on the playground repo, with Loop's own merge path kept working; the M5 exit tests it. Private projects get it when they can.
- Guard model: in M5, as the last slice, after the hard layers (sandbox, token, protection, audit, approvals, deny list).
- Approvals in the middle of a run: denied after 30 minutes without an answer; the agent is told and goes on or ends with `needs_info`, and the notice stays.
- Secrets: agents get an allow listed environment only, hooks get only the `LOOP_` variables and what the workflow names for them, and the token readers (`security`, `gh auth token`, `git credential`) are blocked by the sandbox. Answers the m4-43 security notes.

2026-11-28 soule: the M4 spec (`.loop/specs/loop-m4.md`) is updated with what M4 changed. Each change is a "Changed in M4", "Added in M4", "Found in M4", "Found in the exit" or "Held" note on the existing text; nothing was deleted.

1. The exit wave ran on the second pilot app instead of the pilot app, whose release was in progress: one run delivered three code issues and one research issue (m4-43, spec-decisions "M4 exit wave"). Stories 124 and 140, the exit app decision, the workloads note.
2. "The exit is one wave": held, one run of build 56976ce, never restarted (m4-43).
3. Story 141: the manager skill was retired on 2026-11-27 with `loop doctor` and the M6 rows as gaps; the project copies are bl-271, the issue skill criterion bl-272, the tests only rows bl-270 (m4-44).
4. Story 103: the wake turn follows bl-170 option E, and a subagent's own lines no longer mark a wake (m4-03, bl-122).
5. Story 106: the model named in `risk.reviewer` picks the reviewer's runtime, Claude Code, Codex (bl-214) or `agy` (bl-205).
6. Added `agent.max_concurrent_verifications` (bl-188, spec-decisions "Build gate").
7. Several trackers: a kind's `move_to` is checked against the primary tracker's states (bl-266, from m4-43).
8. Research kind: sections come from `verify.require_sections`, and "sources reachable" is a documented `command` check, not built in (m4-23).
9. Resources: the dirty mark, and `resource_queued` reasons `held`, `limit` and `dirty` (m4-26).
10. Resources: a mutex per lock and a 10 minute core provider timeout (bl-208, in m4-28); the iOS `prepare_timeout_seconds` defaults to 300 (m4-27), raised to 900 in the wave (m4-43).
11. Resources, found in the exit: a failed prepare parks an issue (bl-268), one attempt held two simulators (bl-269).
12. Story 129: `loop.retry_kind` is `sent_back` and the reason comes as `loop.verify_findings` (m4-32, bl-221).
13. Story 133: only trusted author associations count for `changes_requested` (m4-36).
14. Reactions: `send_to_agent` is a retry in the kept workspace through the retry coordinator, the last slot parks the issue (m4-34), the bound survives a restart (bl-224); the glossary term is Reaction.
15. Reactions: `ci_failed` never fires under `ci: none` and warns at load (m4-35); `changes_requested` sends and escalates once per round (m4-36); `approved_green` notifies once per head (m4-37).
16. Found in the exit: generated files must not depend on the workspace path; a permission denial fails the attempt (bl-267); one off commands need the tracker token (bl-264); secrets reach agents and hooks until the M5 sandbox (m4-43, the M5 decisions above).
17. Testing: the iOS provider was proven on the second pilot app; Android stayed out of the exit (m4-43).
18. Testing, the exit: a peak of 0.1691 of a 1,000,000 token window; touches counted by hand beside the ledger, `loop report` saying 1 of 4 delivered with zero touches (m4-43, bl-64).
19. Testing: `ask`, `loop answer`, the per tracker limit and the resource tools on Codex are proven by tests only (m4-44, bl-270).
20. Out of scope, bl-28: clone workspaces were built as an opt in, `workspace.git: clone` (ADR 0002); the default is bl-245, the sandbox stays in M5.
21. Out of scope, runners: `runner-acp` was pulled ahead in `.loop/specs/gemini-support.md` (PLAN 17).

No M4 issue was added mid milestone or canceled: m4-46 to m4-54 were split off in m3-29 and the spec already lists them.

2026-11-28 soule: the M5 spec draft is in `.loop/specs/loop-m5.md` (stories 142 to 165, label `needs-triage` until the Fable review of the spec and the issues). The owner settled the drafter's 16 open choices one by one:

1. Merging under branch protection needs no second token: agents hold no credential, the worker token cannot push to the base or lift the ruleset.
2. No direct push to `main` for anyone once the ruleset is on, no bypass list; every change, tracker notes and issue files too, goes through a pull request.
3. An audit violation parks the issue at once, no retry.
4. The audit also runs on attempts that end without a result.
5. Preflight refuses a workflow with no `sandbox:` block; `kind: none` is the explicit way out.
6. Reads: the system folders readable, the home folder unreadable but for an allow list, the secret paths unreadable even inside it.
7. `loop tool mcp` reaches `loop run` over a Unix socket broker, with the rules of the MCP security guidance (short socket path, one exact Seatbelt rule, a token per attempt, every request treated as hostile).
8. The sandbox requires clone workspaces, and clone becomes the default (bl-245 item 2).
9. Checks, holdouts and hooks run in their own profiles; Loop's own host side git stays outside with its pins.
10. The network allow list goes through a local proxy, in M5 as the last slice before the audit's network part, allowed to slip without blocking the exit.
11. Approvals cover a network host or a command from `approvals.commands`, run by Loop, answered with `loop approve` or `loop deny --request`, at most 3 per attempt, `approvals.timeout_minutes`.
12. New config names: `keychain:<service>`, `agent.env_allow`, `hooks.env_allow`, `sandbox.*`, `approvals.*`, `allow_classic_token`, `guard.model`.
13. Preflight accepts `github_pat_` and `ghs_` tokens only, unless `allow_classic_token: true`.
14. The holdout exit seed runs on Codex too, closing bl-134.
15. The spec stays `needs-triage` until the Fable review passes and the issues are written.
16. PLAN 17 moves the guard model from M9 to M5, with a "moved to M5 (m4-45)" note on M9.

2026-11-28 soule: M5 moves to GitHub issues before its issues are written (the owner's choice, after the Fable 5.2 review of the slice list). Branch protection with no bypass on Loop's `main` would make every tracker note of the `files` tracker a pull request; GitHub issues keep tracker state off the code branch.
  - First, on the `files` tracker: m5-00 (acceptance commands on the GitHub tracker), bl-266 (a move map by tracker), bl-273 (`loop resume` on every tracker), then m5-01 (human: the switch, the files tracker kept as `default` for the backlog).
  - Then m5-02 to m5-36 are created on GitHub from the spec's "Slicing" section, `needs-triage` until the Fable 5.2 review of the spec and all M5 issues passes. Criterion 3 lands there.
  - The spec (`.loop/specs/loop-m5.md`) records it under "The tracker", and its slicing lists the 37 issues.

2026-11-29 soule: criterion 4. No M4 issue is left to carry: 54 of the 55 M4 issues are done, and the only open one is this issue. Nothing was canceled.

2026-11-29 soule: criterion 6. Kinds with their own runner are recorded as a gap in `docs/PLAN.md` section 6.2 ("Gap after M4: kinds with their own runner are out of M4 (m4-45)"), in the glossary row of section 2, on the M4 line of section 17, and in section 20 ("Should a kind set its own runner? Open, a gap after M4").

2026-11-29 soule: criterion 7. PLAN matches (29e68b0): the status line says M4 reached its exit and closes with this issue, section 17 M5 links the spec with the decisions and the tracker switch, section 19 adds the secrets, `sandbox-exec` and no direct push risks, section 20 records the M5 and tracker decisions. Criteria 1, 2 and 4 to 7 are ticked. Criterion 3 waits on m5-00, bl-266, bl-273 and the m5-01 switch, then m5-02 to m5-36 on GitHub.

2026-11-30 soule: criterion 3, the issues are created, not yet ticked. m5-02 to m5-36 exist as GitHub issues #115 to #149 on soulesidibe/Loop (https://github.com/soulesidibe/Loop/issues?q=is%3Aissue+m5-), from the spec's Slicing section: m5-02 #115, m5-03 #116, m5-04 #117, m5-05 #118, m5-06 #119, m5-07 #120, m5-08 #121, m5-09 #122, m5-10 #123, m5-11 #124, m5-12 #125, m5-13 #126, m5-14 #127, m5-15 #128, m5-16 #129, m5-17 #130, m5-18 #131, m5-19 #132, m5-20 #133, m5-21 #134, m5-22 #135, m5-23 #136, m5-24 #137, m5-25 #138, m5-26 #139, m5-27 #140, m5-28 #141, m5-29 #142, m5-30 #143, m5-31 #144, m5-32 #145, m5-33 #146, m5-34 #147, m5-35 #148, m5-36 #149. Each title opens with its id, each has `needs-triage` and a `priority:` label from its depth in the blocker graph, and the 62 blockers are native "blocked by" links, checked against the slicing. None needs a backlog blocker. Criterion 3 is ticked after the Fable 5.2 review of the spec and the issues passes and the spec moves to ready-for-agent.

2026-11-30 soule: criterion 3 ticked, M4 closes with this issue. The Fable 5.2 review of the spec and the issues sent them back with 1 high and 11 medium findings. The owner decided five points: the deny list ids split into violations (`merge`, `push_base`, `force_push`, `release_branch`, `token_read`, `holdout_read`, a new `operator`) and evidence (`stash`, `no_verify`, `other`), with today's `gh` and `git push` rules mapped to them; preflight refuses `kind: seatbelt` with a runner whose `sandbox` capability is false; a late `loop approve` or `loop deny --request` clears an approval notice; m5-37 (#150) stays whole in `needs-triage`; m5-18 is split, the Seatbelt provider and the real probe becoming m5-38 (#151, blocked by #131, and blocking #132, #133 and #137 in its place). Two fix rounds followed, on the spec, `docs/PLAN.md` (stories 142 to 166) and the issues: among others the `deny:` key and entry shape, the `sandbox_denied` event that carries sandbox denials to the audit, the JVM proxy settings for Gradle, the clone default only on a git repository, the macOS job criteria, and the missing Area paths. The third review approved with three lows, fixed too. The issues are m5-02 to m5-37 as #115 to #150 and m5-38 as #151, all `needs-triage` with a `priority:` label, native blockers equal to the spec's Slicing. The spec moves to `ready-for-agent`; each issue gets `ready-for-agent` from the owner.
