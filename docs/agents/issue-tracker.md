# Issue tracker: GitHub issues and the files backlog

Since m5-01 (2026-11-30), Loop's own issues live in two trackers, both in `WORKFLOW.md`, and Loop polls both to dispatch agents:

- **`gh`, the primary tracker:** the GitHub issues of `soulesidibe/Loop`. Every new issue goes here, backlog ones included. The tracker state lives off the code branch, so no issue change has to reach `main` through a pull request.
- **`default`, the files tracker:** `.loop/issues/`, the `bl-` backlog left in files and the closed milestone issues. It keeps the id `default`, the one its store rows have carried since m4-12. It only shrinks: no new issue is written there.

Specs are kept outside this repository for both.

## Issue ids

Every issue has a namespaced id, `<tracker>:<id>`: `gh:12` for GitHub issue #12, `default:bl-47` for the file issue bl-47. Commands take the bare id of the primary tracker's issue, `loop trace 12`, and the namespaced id of a file issue, `loop trace default:bl-47` or `loop resume default:bl-47` (m4-47). A bare `bl-47` would be read as a GitHub issue and found nowhere.

## GitHub issues (`gh`)

- **Titles.** A milestone issue's title opens with its id, `m5-02: <title>`, or `r1-01: <title>` for R1, the releases milestone. A backlog issue has no id prefix: its number is its id.
- **Body.** The same sections as a file issue: `## Parent` (the name of the spec, or "None. Backlog, not scheduled in a milestone."), `## What`, `## Acceptance criteria`. Comments are GitHub comments, not a `## Comments` section. The runnable criteria rule below applies, see [runnable criteria](#runnable-criteria): the tracker trusts only the owner's text (`trusted_associations: [OWNER]`), so acceptance commands run.
- **Labels.** One triage label and one `priority:1` to `priority:4` label. An issue with no priority sorts last, behind the ready backlog. The issue forms in `.github/ISSUE_TEMPLATE/` add `needs-triage`, and `bug` or `enhancement`, to an issue from anyone. Only the owner applies the other labels, so `ready-for-agent` stays the dispatch gate.
- **Blockers.** Native "blocked by" links replace `blocked_by`, see [the GitHub tracker profile](../plugins/tracker-github.md#blockers). To wait for a file issue, write a column 0 line in the body, `Blocked by default:bl-47`, see [blockers across trackers](#blockers-across-trackers).
- **Milestone.** The issue's native GitHub milestone replaces the `milestone` front matter field: its title, such as `M5`, chooses the issue's base branch, see [the base branch](#the-base-branch). A backlog issue is in no milestone.
- **Area.** A column 0 `Area:` line with paths only replaces `area`, `Area: spec-core, docs`. A malformed line is ignored with a warning and the issue runs with no area, so check it, see [areas](#areas).
- **Handoff and return path.** An agent's move to `review` or `needs_info` adds `needs-review` or `needs-info` and removes `ready-for-agent`. To send an issue back, a human restores `ready-for-agent` and removes the handoff label.
- **Delivery.** The pull request says `Closes #<number>`, so the merge closes the issue, and Loop moves it to `closed`.
- **No private names.** The rule of the repository applies to every issue body and comment before it is posted: "the pilot app", "the second pilot app", `owner/repo` in examples.

## The files backlog (`default`)

- **Delivery.** The pull request says `Refs <identifier>`, and Loop moves the issue to `done` once it is merged.
- **Shrinking only.** A backlog issue is worked, closed or moved to GitHub by hand, never added to.
- **Notes reach `main` in batches.** Moves, comments and follow ups of a file issue, Loop's and the owner's, are written into the main checkout. Since m5-34 `main` takes no direct push, the owner's included, so they reach it through one pull request per batch of notes, made from a separate clone while the main checkout keeps its branch. The steps are in [backlog notes in batches](../self-hosting.md#backlog-notes-in-batches).

The conventions of a file issue:

- Pull request numbers up to #119 named in issues and specs (for example "pull request #115") belong to the old private repository, which this one replaced in November 2026. Do not look them up here.
- One file per issue: `.loop/issues/<id>-<slug>.md`, in the main checkout, versioned in git.
- Front matter: `id`, `title`, `state`, `priority`, `labels`, `blocked_by` (a list of issue ids), the optional `area` (a list of repository relative paths, see [areas](#areas)) and the optional `milestone` (one milestone title, never a list, see [the base branch](#the-base-branch)).
- Body sections: `## Parent` (the name of the spec), `## What`, `## Acceptance criteria`, `## Comments`.
- States: `todo`, `in_progress` (active); `review`, `needs_info` (handoff states); `done`, `canceled` (terminal).
- Acceptance criteria are checkable, each with the command that checks it where one exists. Judgment calls are marked as prose. See [runnable criteria](#runnable-criteria).
- Comments are appended under `## Comments`. Agents only write through `loop tool comment` and `loop tool move`, never by editing the file.
- Agent comment: `2026-11-08 16:00Z agent 7f3a1c2e: <text>` (UTC, short Attempt id), continuation lines indented by 2 spaces, entries separated by one blank line. Human answer, written by hand: `2026-11-08 soule: <text>`, time optional. Details in [`plugins/tracker-files.md`](../plugins/tracker-files.md#comments).
- Specs live outside this repository, never in `.loop/issues/`, so Loop never dispatches them.

## Blockers across trackers

`blocked_by` names issues of the same tracker. To wait for an issue of another tracker, write a line in the body (m4-16):

```markdown
Blocked by gh:12
Blocked by gh:12, local:m4-03
```

- The line starts at column 0 with `Blocked by `, followed only by `<tracker>:<id>` items separated by commas. Any other `Blocked by` line is prose and blocks nothing, such as `Blocked by bl-54 so the two never run side by side`. Lines in fenced code blocks are ignored.
- The issue waits while any blocker is not in a terminal state of its own tracker, and the dispatch records `candidate_skipped` with `blocked_cross_tracker` naming the blocker.
- Fail closed: a tracker id that is not in the workflow, such as `lin` in `Blocked by lin:MKT-12` with no `lin` tracker, keeps the issue blocked with the reason naming the unknown tracker. So does a blocker its tracker cannot read or does not find.

## Areas

`area` lists the folders and files an issue edits, as repository relative paths, no globs (m4-17). Loop never works two issues of overlapping areas at once:

```markdown
---
id: m4-17
title: Minimal area lock
state: todo
priority: 1
labels: [ready-for-agent]
blocked_by: []
area: [spec-core/src/main/kotlin/loop/core/trackers, plugin-api/src/main/kotlin/loop/api/Issue.kt, docs]
---
```

- Two areas overlap when an entry equals another or is a parent folder of it, on whole path segments after normalizing: `spec-core` overlaps `spec-core/src`, not `spec-core-x`. `./docs/` is `docs`.
- A candidate whose area overlaps the area of a claimed issue (running, verifying, or queued for a retry) waits in its place, and the dispatch records `candidate_skipped` with `area_busy <holder> (<entry>)`. It runs on the first tick its area is free.
- An issue with no `area` never blocks and is never blocked. One path can be written alone, `area: cli`.
- Paths compare case folded and in Unicode NFC, so `Docs` overlaps `docs`. An entry holds no space, and an area holds at most 64 entries.
- A malformed value, such as a glob (`spec-core/*`), an absolute path, a `..` segment or a space inside an entry, makes the issue malformed: Loop skips it and logs it.
- On GitHub, write a column 0 line in the body with paths only, `Area: spec-core, docs`. A prose `Area:` line, such as ``Area: the `Issue` model``, is malformed. A malformed line is ignored with a warning, every `Area:` line of the body with it, and the issue runs with no area. Lines in code fences and HTML comments do not count.

## The base branch

An issue's milestone chooses the branch it is worked from and lands on (Loop-221, [ADR 0004](../adr/0004-milestones-land-on-release-branches-main-releases-on-push.md)). `kinds.code.delivery.pull_request.milestone_bases` in `WORKFLOW.md` maps a milestone title to a release branch, `{ M5: release/m5 }`. A GitHub issue's milestone is its native GitHub milestone; a file issue's is the optional `milestone` front matter field, `milestone: M5`. An issue in a mapped milestone starts from that branch, its pull request targets it and its merge check lands on it. An issue with no milestone, or in one the map does not name, uses `delivery.pull_request.base`, `main`.

- A mapped branch missing on the remote holds the issue back: `loop status` shows it `skipped` with `base_missing release/m5` until the branch is pushed.
- Moving an issue that already has an open pull request to another mapped milestone parks it with `base_changed <old> <new>`: retarget or close the pull request on GitHub, then `loop resume` it.
- The prompt names the issue's base as `{{ issue.base }}`. Details in [the workspaces guide](../workspaces.md#the-base-of-each-issue).

## Runnable criteria

Loop runs the command of a criterion as a check when the kind declares `{ type: acceptance_commands }` (m2-09), on a tracker whose plugin declares its issue text trusted: the `files` tracker, and the GitHub tracker when its `trusted_associations` hold nothing broader than `OWNER`, `MEMBER` and `COLLABORATOR` (m5-00, see [the GitHub tracker profile](../plugins/tracker-github.md#acceptance-commands)). A criterion is runnable when its line opens with one backticked command followed by the word `passes`:

```markdown
## Acceptance criteria

- [ ] `./gradlew --no-daemon build` passes.
- [ ] `./gradlew :cli:test --tests "loop.cli.TraceCommandTest"` passes, with the new hook line test.
- [ ] `scripts/check-docs.sh` passes.
- [ ] `TraceCommandTest` passes.
- [ ] The convention is stated in `docs/agents/issue-tracker.md`.
```

- The first three lines are runnable: Loop runs each command in the workspace as a `command` check. Text after `passes` is free, other backticked words in it included.
- The fourth and fifth lines are judgment calls: Loop lists them in the evidence for a human and never counts them as passed.
- The span must look like a command: it holds a space, or starts with `./`, `../`, `/` or a path segment such as `scripts/`. A bare name such as `` `TraceCommandTest` `` or `` `make` `` is a judgment call, so write `` `make test` `` or `` `./gradlew test` ``.
- `passes` is a whole word, written as is: `pass`, `passed` or `passes-through` is no command. When the kind declares `acceptance_commands` and the criteria hold no command, Loop records `acceptance_commands_empty` with the judgment call count, so such a typo shows in `loop trace`.
- A criterion is one column 0 list item (`-`, `*`, `+`, `1.` or `1)`, with or without `[ ]` or `[x]`) of the first section whose heading opens with `Acceptance criteria` (`## Acceptance criteria:` and `## Acceptance criteria (m2-09)` count too), with its indented continuation lines. A nested item is part of its parent and never holds a command of its own. Prose, rules such as `---` or `- - -`, column 0 fenced blocks and headings in the section are not criteria, and a later section of the same name, in a comment for example, is ignored.
- Only the opening span counts. A backticked path, name or config value anywhere else, or a command not followed by `passes`, is prose: `` `docs/x.md` is updated `` and `` the build passes: `./gradlew build` `` are judgment calls.
- Write the command as you would type it in the workspace, between single backticks, with no backtick inside: a span between double backticks is a judgment call. It runs with `sh -lc`, and one that is not found or times out parks the Issue as `unverified`, so write only commands that run in every workspace.
- One command per criterion. Split a criterion that needs two commands, or join them with `&&` inside the span.
- Loop freezes the command list of an Issue at its first dispatch. When the criteria later hold other commands, the next verification runs none of them and parks the Issue as `unverified` with the reason `acceptance commands changed`. `loop resume <id>` prints the list the Issue parked on and its digest, and changes nothing. A human checks it, then runs `loop resume <id> --accept-commands <digest>`, which accepts it, only while the Issue still holds that list. A resume of an Issue parked for another reason accepts nothing.

## When a skill says "publish to the issue tracker"

- A spec: write it outside this repository, and copy into each issue what the agent needs.
- An issue: create a GitHub issue, `gh issue create --repo soulesidibe/Loop --title "<title>" --body-file <file> --label needs-triage --label priority:<n>`, with the body sections above. Publish blockers first, then add the native "blocked by" links.
- A milestone issue's title opens with `m<n>-<nn>: `, or `r1-<nn>: ` for R1. An issue not scheduled in any milestone has no prefix and writes "None. Backlog, not scheduled in a milestone." under `## Parent`.
- Never write a new issue in `.loop/issues/`.

## When a skill says "fetch the relevant ticket"

- A GitHub issue (a number, `#12` or `gh:12`): `gh issue view <number> --repo soulesidibe/Loop --comments`.
- A file issue (`bl-<nn>`, `m<n>-<nn>` up to m5-01, or `default:<id>`): read the file in `.loop/issues/` with that id.
- A spec: read it where the owner keeps it, outside this repository.
