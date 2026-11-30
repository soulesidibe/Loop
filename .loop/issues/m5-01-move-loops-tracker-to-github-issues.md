---
id: m5-01
title: "Human: move Loop's own tracker to GitHub issues, the backlog kept in files"
state: done
priority: 1
labels: [ready-for-human]
blocked_by: [m5-00, bl-266, bl-273]
---

## Parent

[Loop, permissions hardening (M5)](../specs/loop-m5.md)

## What

Lane: human. The switch that moves Loop's own tracker to GitHub issues before the rest of M5 is written (m4-45, 2026-11-28). Every step edits a protected path (`WORKFLOW.md`), the GitHub repository's settings, or Loop's running state, so soule does it.

Why: branch protection on Loop's `main` will refuse every direct push, the owner's included (the owner's choice 2 of 2026-11-28). With the `files` tracker, every tracker note and issue file would then reach `main` through a pull request. With GitHub issues, the tracker state lives off the code branch. Specs stay in `.loop/specs/`.

Why the three blockers:

- **m5-00** lets `acceptance_commands` run on a GitHub issue, so the M5 issues keep their runnable criteria.
- **bl-266** lets the `code` kind name a terminal state per tracker (`closed` on GitHub, `done` in files). Only `code` may deliver a pull request, so one kind per tracker would not load.
- **bl-273** lets `loop resume` accept a changed list for an issue of the files tracker once it is no longer the primary.

**The files tracker keeps the id `default`.** Store rows have been written as `default:<id>` since m4-12 ("Namespaced issue ids", `docs/spec-decisions.md`). With the id kept, nothing is orphaned:

- frozen acceptance lists;
- waits and claims;
- the ledger;
- `loop trace default:bl-nn`.

Except what was written before m4-12. Those rows hold a bare id, and a bare id reads as the primary tracker's (`NamespacedId.kt`, `IssueIdForms.kt`). Bare frozen acceptance lists are renamed by m5-00 at the first write, to the tracker that is primary then, hence step 2's second part. Bare events and attempt rows (about 93,000 events and 220 attempt rows of Loop, m3 and early m4) are never renamed: after the switch they read as `gh:`, so `loop trace default:m3-04` finds nothing. That history is accepted as lost to trace.

A backlog issue's workspace key and branch change from `loop/<identifier>` to the extra tracker's form (`loop/default_bl-nn-<hash>`, `NamespacedId.workspaceKey`). So no backlog issue may hold a kept workspace or an open pull request at the switch.

Steps, in this order:

1. **Settle what is in flight.**
   - bl-13, bl-47 and bl-64 (`needs_info`) are answered, parked or closed, so none keeps a workspace or branch.
   - Stop Loop's run with no claimed, waiting or queued issue and no open Loop pull request. `loop status` shows nothing in flight.
   - The install is machine wide (`~/.loop/install`), shared with the pilot apps' runs. `docs/self-hosting.md` forbids an install during a run with active attempts, so drain and stop those runs too, or install to another folder with `-PloopInstallDir` and point only Loop at it.
2. **Reinstall first.** Install Loop from a `main` that holds m5-00, bl-266 and bl-273, before editing `WORKFLOW.md`. This is the reinstall lesson: a workflow edit that needs a newer build stops dispatch otherwise.
   - Then, still before the `WORKFLOW.md` edit, run one write command that opens the store and does not dispatch: `loop resume <id>` of an issue that is not parked, such as `loop resume bl-13` (exit 4, nothing changed). Not `loop stop`: with no live run it never opens the store. The store open adopts every bare frozen acceptance list as the primary tracker's (m5-00, `OpenProject.store`), which is still `default` at this point. Not `loop run`: ready-for-agent backlog issues would dispatch.
   - Confirm no bare row is left: `sqlite3 ~/.loop/store.db "select count(*) from acceptance_commands where project_id='6808d62a9d73e805' and instr(issue_id, ':') = 0"` prints 0. Skipped, the first write would come in step 8 with `gh` primary, and the 72 bare rows would become `gh:<id>` with nothing to undo it.
3. **Labels on Loop's GitHub repository:**
   - The triage labels `needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix` and `deferred`.
   - The handoff label `needs-review`. `needs-info` doubles as the `needs_info` handoff label, the tracker's default.
   - Priority labels `priority:1` to `priority:4`, so a GitHub issue sorts as a `files` issue does: an issue with no priority sorts last (`SlotPlan.kt`, around line 116), behind the ready backlog.
   - Only the owner applies labels, so `ready-for-agent` stays the dispatch gate.
4. **`WORKFLOW.md`, the trackers:**
   - The primary `tracker:` becomes `kind: github` with `id: gh`, the repository, and `required_labels: [ready-for-agent]`.
   - `trusted_associations: [OWNER]`, the narrowest list.
   - The token as a `$NAME` secret, the same variable as the pull request token (`LOOP_PR_TOKEN`). One off commands need it in their environment until the Keychain slice (m5-13).
   - The `files` tracker becomes an entry of `trackers:` with `id: default`, `provider.dir: .loop/issues`, today's states and `required_labels: [ready-for-agent]`.
   - Check that the current token has issues write; m5-02's fine grained token will.
5. **`WORKFLOW.md`, the `code` kind.** `on_delivered.move_to: { gh: closed, default: done }` (bl-266), `acceptance_commands` kept. The prompt changes:
   - It names "the branch Loop checked out (`git branch --show-current`)" instead of `loop/{{ issue.identifier }}`, since a backlog issue's branch is no longer `loop/<identifier>`.
   - It keeps the `.loop/issues/` rule for every issue.
   - It says a GitHub issue names its parent spec under `## Parent` with a path, as a file issue does.
   - A GitHub issue delivers with `Closes #n`, a file issue with `Refs <identifier>`, as today.
6. **`OwnWorkflowTest` and the golden prompt copy** (`spec-core/src/test/resources/prompt/own-template.md`) follow the new workflow. The test gives the tracker token the way it gives the pull request token today.
7. **Docs.** `docs/agents/issue-tracker.md` describes the two trackers:
   - New issues, backlog ones included, go on GitHub. Milestone issues carry the `m<n>-<nn>:` prefix in the title.
   - Native "blocked by" links replace `blocked_by`, and a column 0 `Area:` line replaces `area`. A malformed `Area:` line is ignored with a warning and the issue runs with no area, so check it.
   - A `Blocked by default:bl-nn` line waits for a file issue.
   - The return path: a human restores `ready-for-agent` and removes the handoff label.
   - The no private names rule applies to every issue body and comment before it is posted.
   - The `bl-` backlog left in files only shrinks.

   `docs/agents/triage-labels.md` says the labels are GitHub labels for `gh` and front matter labels for `default`. `AGENTS.md` points at both.
8. **First run on the new tracker.** Restart Loop's run and confirm in `loop status` that both trackers are polled and no issue is skipped as malformed.
9. **The M5 issues.** m5-02 to m5-36 are created on GitHub from the spec's "Slicing" section (the m4-45 session does it). Each title opens with its id and each has its `priority:` label. Blockers are native links and a `Blocked by default:bl-nn` line where needed. Every issue starts with `needs-triage` until the Fable 5.2 review of the spec and the issues passes.

Out of this issue: moving the open backlog to GitHub, and the Keychain token (m5-13).

## Acceptance criteria

- [x] bl-13, bl-47 and bl-64 hold no kept workspace or branch, and the run was drained before the switch, with `loop status` showing nothing in flight (judgment, output in a comment here).
- [x] The reinstall came before the `WORKFLOW.md` edit, with no pilot app run holding active attempts on the same install (judgment, noted in a comment here).
- [x] After the reinstall and before the `WORKFLOW.md` edit, Loop's project holds no bare frozen acceptance list, the sqlite count of step 2 printing 0 (judgment, output in a comment here).
- [x] The labels exist on Loop's GitHub repository (judgment, `gh label list` output in a comment here).
- [x] `grep -qE '^  kind: github' WORKFLOW.md && grep -qE 'id: default' WORKFLOW.md` passes.
- [x] `grep -q 'default: done' WORKFLOW.md` passes.
- [x] `./gradlew --no-daemon :cli:test --tests 'loop.cli.OwnWorkflowTest'` passes.
- [x] `grep -q 'default:bl-' docs/agents/issue-tracker.md` passes.
- [x] `docs/agents/issue-tracker.md`, `docs/agents/triage-labels.md` and `AGENTS.md` describe the two trackers (judgment).
- [x] The restarted run polls both trackers, with the `loop status` output in a comment here (judgment).
- [x] m5-02 to m5-36 exist on GitHub, linked from a comment on m4-45 (judgment).
- [x] `./gradlew --no-daemon build` passes.

## Comments

2026-11-28 soule: written in m4-45, after the owner chose to move M5 to GitHub issues first. Revised after the Fable 5.2 review of the spec and the switch issues: the files tracker keeps the id `default`, one `code` kind with a move map, `loop resume` first (bl-273), priority labels.

2026-11-29 soule: from the m5-00 round 2 review. Before the switch, check `acceptance_commands` in the store for rows whose id has no `:` (written before m4-12). m5-00 reads the frozen list by namespaced id only, so such rows are ignored once the primary moves to GitHub; migrate them to `default:<id>` or confirm m5-00 already did.

2026-11-30 soule: step 1 checks, reviewed by Fable 5.2 (high effort). Loop's project holds no claim, wait, parked issue, retry, slot, lock or queue row; its last event is `run_drained` at 00:33Z; `workspaces/` is empty; the 107 remote `loop/*` branches all belong to done issues; no open pull request. Of Loop's 141 frozen acceptance lists, 72 have a bare id (38 of done issues, 34 with no file left), none with a changed list or a `default:` twin. The installed build (`4c23c6a`, 2026-11-28) predates m5-00, so they are not adopted yet: added the `loop stop` adoption and the check to step 2. The pilot apps' runs were live on the shared install (one claim, three waits): added the drain to step 1. Corrected "nothing is orphaned" for pre-m4-12 events. bl-13 closed as wontfix, bl-47 answered and deferred until step 8, bl-64 parked as deferred with its two non touch questions split into bl-280.

2026-11-30 soule: steps 1 and 2 done. Step 1: bl-13 canceled, bl-47 and bl-64 deferred, none with a workspace or branch (`workspaces/` empty, no `loop/bl-13`, `loop/bl-47` or `loop/bl-64` on origin). The pilot apps' runs drained by themselves (`run_drained` at 15:03Z and 15:50Z), no claim and no wait left in the store; three `loop log --follow` viewers stayed open, which hold no attempt. Loop's `loop status`:

    Project 6808d62a9d73e805   WORKFLOW.md
    No run in progress.

    Nothing running, retrying, waiting or parked.

Step 2: `./gradlew installLoop` printed `Installed loop c9af60caa33f at ~/.loop/install.`, before any `WORKFLOW.md` edit. `loop stop` adopted nothing (no live run, so it never opened the store; the step now names `loop resume`). `loop resume bl-13` printed `bl-13 is not parked. Nothing changed.` and the bare count went from 72 to 0, with all 141 of Loop's frozen lists now `default:<id>` and none under another prefix.

2026-11-30 soule: step 3 done. Created on GitHub: `needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `deferred`, `needs-review`, `priority:1` to `priority:4`; `wontfix` already existed (GitHub default). The only collaborator is the owner (admin), so only the owner can apply labels. `gh label list` after the change, the ten new labels:

    needs-triage     Maintainer needs to evaluate this issue
    needs-info       Waiting for more information, also the needs_info handoff label
    ready-for-agent  Fully specified, Loop may dispatch it
    ready-for-human  Requires human implementation, Loop never dispatches it
    deferred         Triaged, waits for the current milestone to close
    needs-review     Handoff label, waiting for a human review
    priority:1       Priority 1, sorts first
    priority:2       Priority 2
    priority:3       Priority 3
    priority:4       Priority 4, sorts last among prioritized issues

2026-11-30 soule: steps 4 to 7 done. `WORKFLOW.md`: primary `tracker:` is `kind: github`, `id: gh`, `soulesidibe/Loop`, `token: $LOOP_PR_TOKEN`, `trusted_associations: [OWNER]`, `required_labels: [ready-for-agent]`; the files tracker is `trackers[0]` with `id: default` and today's states. The `code` kind has `on_delivered.move_to: { gh: closed, default: done }`, `acceptance_commands` kept. The prompt names the branch Loop checked out (`git branch --show-current`) instead of `loop/{{ issue.identifier }}`, keeps the `.loop/issues/` rule for every issue, and says a GitHub issue names its parent spec under `## Parent` as a file issue does. `Closes #n` and `Refs <identifier>` come from the delivery itself (`PullRequestDelivery`), so the prompt says nothing about them. `OwnWorkflowTest` uses the host's loader with the classpath's tracker plugins and checks both trackers, the move map and the prompt; the tracker token is the pull request token's variable, so its env gives both. The golden copy and its render (`PromptRenderUnchangedTest`) gained the three changed lines. Docs: `issue-tracker.md`, `triage-labels.md` and `AGENTS.md` describe the two trackers. `OwnWorkflowTest` 17 of 17, `PromptRenderUnchangedTest` passes, `./gradlew --no-daemon build` successful. The installed build loads the new workflow (`loop status` clean). Token: fine grained, expires 2027-02-13; a label POST on a missing issue answered 404 (not 403) with `x-accepted-github-permissions: issues=write`, so issues write is likely granted, confirmed at the first handoff move.

2026-11-30 soule: step 8 done. `loop run` restarted from the installed build `c9af60caa33f` at 16:16Z (run af899b59), plugins `trackers=files,github`, preflight ok, then idle polls every 30 s with `candidates=0` and no warning, error or malformed line in the terminal or in the project log. Zero candidates is right for both trackers: GitHub has no open issue yet, and no file issue is `todo` with `ready-for-agent` (29 `deferred`, 76 `needs-triage`, 13 `ready-for-human`). The GitHub tracker read itself is shown only by the poll succeeding with no error; the first M5 issue labelled `ready-for-agent` will show it as a candidate. `loop status`:

    Project 6808d62a9d73e805   WORKFLOW.md
    Run af899b59  pid 90236

    Nothing running, retrying, waiting or parked.

2026-11-30 soule: step 9 done. m5-02 to m5-36 are GitHub issues #115 to #149, drafted from the spec's Slicing section and checked before posting (no private names, no dashes, one `## Parent`, one `## Acceptance criteria`, `Area:` lines with paths only). Labels `needs-triage` and `priority:1` to `priority:4`; the 62 blockers are native links, all 62 read back matching the slicing. Linked from a comment on m4-45. The run logged no warning for them. Every criterion here is ticked; the Fable 5.2 review of the spec and the M5 issues comes next, under m4-45.

2026-11-30 soule: closed, every criterion ticked.
