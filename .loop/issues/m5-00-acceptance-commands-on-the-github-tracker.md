---
id: m5-00
title: "Acceptance commands on the GitHub tracker, when the tracker declares its issue text trusted"
state: todo
priority: 1
labels: [ready-for-agent]
blocked_by: []
area: [spec-core/src/main/kotlin/loop/core/workflow, spec-core/src/main/kotlin/loop/core/verify/Verification.kt, spec-core/src/main/kotlin/loop/core/trackers, spec-core/src/main/kotlin/loop/core/orchestrator/Orchestrator.kt, plugin-api/src/main/kotlin/loop/api/TrackerProvider.kt, plugins/tracker-github, plugins/tracker-files, cli/src/test/kotlin/loop/cli, docs]
---

## Parent

[Loop, permissions hardening (M5)](../specs/loop-m5.md)

## What

The first of the issues that move Loop's own tracker to GitHub issues before the rest of M5 is written (m4-45, 2026-11-28). The others are bl-266 and bl-273, then the human switch m5-01.

Today `acceptance_commands` runs only on the `files` tracker, gated by the tracker's kind name in three places:

- Preflight: `untrustedAcceptanceCommands` in `spec-core/src/main/kotlin/loop/core/workflow/AcceptanceCommandsTrust.kt`, "until Loop checks who wrote an issue".
- The freeze at dispatch: `freezeAtDispatch` in `spec-core/src/main/kotlin/loop/core/orchestrator/Orchestrator.kt`, around line 3142.
- Verification: `Verification.prepare` in `spec-core/src/main/kotlin/loop/core/verify/Verification.kt`, around line 175.

The commands run on the host with `sh -lc`, so only issue text Loop trusts may give them. This issue replaces the kind name with a declaration by the tracker plugin, and lets the GitHub tracker declare trust under a narrow rule.

**The rule and its limits.** On GitHub (bl-157, `docs/plugins/tracker-github.md`, "Trusted authors"):

- An issue whose author is outside `tracker.provider.trusted_associations` is never dispatched.
- Only the author, or anyone with triage access or more, can edit an issue's title and body.
- So with no association broader than `OWNER`, `MEMBER` and `COLLABORATOR` in the list, a dispatched issue was written by a trusted author, and every human who can edit it holds triage access or more on the repository.

An association is not a permission, so the doc states the limits plainly:

- A read only collaborator counts as `COLLABORATOR`. With `[OWNER]` alone, a collaborator with triage can still edit.
- The author can edit between labeling and the first dispatch.
- Apps and Actions with issues write can edit.
- The tracker token, which an agent can still reach until the M5 sandbox, can edit. This is the same hole the `files` tracker has, see `docs/spec-decisions.md` "Trust" (m2-09).
- A transferred issue keeps its author but may carry edits made in another repository.

The frozen list makes any edit after the first dispatch park the issue instead of running.

- **A declaration, not a kind name.** The tracker plugin declares whether the issue text it hands over is trusted to give commands, for example as a member of `TrackerProvider` read with the settings, with a default that answers false. The exact shape is the implementer's choice. The `files` tracker declares true. The GitHub tracker declares true only when `trusted_associations` is a subset of `OWNER`, `MEMBER` and `COLLABORATOR`. `CONTRIBUTOR`, `NONE` or any other association makes it false.
- **Preflight** reads the declaration of each tracker a kind with `acceptance_commands` can take issues from, the primary and every entry of `trackers:`, as the kind's `match` allows. It refuses an untrusted one with `invalid_config` naming the tracker and the reason, for example `kinds.code.verify.checks[2] acceptance_commands needs a tracker whose issue text is trusted, and tracker "gh" trusts CONTRIBUTOR`. A kind matched to a trusted tracker alone passes beside an untrusted tracker.
- **The freeze at dispatch and verification** read the same declaration for the issue's own tracker. An issue id that names a tracker not in the workflow is refused, never taken as the primary's (`TrackersConfig.entryOf` falls back to the primary today); a bare id stays the primary's, as m4-12 reads it. So a GitHub issue's list is frozen at its first dispatch, as a `files` issue's is.
- **The frozen list** is keyed by the namespaced issue id (m4-12), so a GitHub issue and a `files` issue with the same native id never share a list. The `acceptance commands changed` park and `loop resume` work on a GitHub issue of the primary tracker. `loop resume` on an issue of an extra tracker is bl-273.
- **Parsing.** The criteria are read from the GitHub issue body as from a `files` issue (`AcceptanceCriteria`). The `## Comments` section the GitHub tracker appends never adds a criterion, since a later section of the same name is ignored and a comment's own lines are indented.
- **Docs:**
  - `docs/plugins/tracker-github.md` gains an "Acceptance commands" section with the rule, its reason and its limits.
  - `docs/agents/issue-tracker.md` ("Runnable criteria") drops "with the `files` tracker only".
  - `docs/spec-decisions.md` updates the m2-09 Config, Trust and Holdouts paragraphs, which name "a tracker other than `files`", and the m4-13 writes bullet if it names the gate.
- Keep the existing test names: the `deleted_tests` guard counts them (`AcceptanceCommandsVerifyTest`).
- Out of this issue: the move map by tracker (bl-266), `loop resume` on extra trackers (bl-273), the switch itself (m5-01), and any read of GitHub's edit history.

Protected paths, which the diff must not touch: `scripts/`, `.github/`, `WORKFLOW.md`, `CONTEXT.md`, `*.gradle.kts`, `*/*.gradle.kts`, `plugins/*/*.gradle.kts`, `gradle/`, `build-logic/src/`, `gradle.properties`, `gradlew*`, `.loop/specs/`, `docs/adr/`. No residual human step is expected: `spec-core` tests use a fake tracker provider, and the GitHub cases run in `cli`, which already has the GitHub tracker and its test fixtures on its test classpath.

## Acceptance criteria

- [ ] In `AcceptanceCommandsTrustTest`, with a fake tracker provider: a tracker that declares true passes preflight, one that declares false fails with `invalid_config` naming the tracker, a kind matched to the trusted tracker alone passes beside an untrusted extra tracker, and a provider that declares nothing counts as false (one test each).
- [ ] In `GitHubTrackerProviderTest`: the declaration is true for the default `trusted_associations` and for `[OWNER]`, and false with `CONTRIBUTOR` or `NONE` added (one test each).
- [ ] The core decides from the declaration, never from a kind name, in preflight, the freeze at dispatch and verification (judgment).
- [ ] A new `cli` test on recorded GitHub answers, `loop.cli.GitHubAcceptanceCommandsTest`: a trusted author's issue runs its runnable criteria as `command` checks at verification, with its judgment calls in the evidence.
- [ ] The same test class: a body whose commands change between the first dispatch and the first verification parks `unverified` with `acceptance commands changed`, and `loop resume` accepts the new list.
- [ ] The same test class: a GitHub issue and a `files` issue with the same native id keep separate frozen lists, and a trusted comment holding `## Acceptance criteria` adds no command.
- [ ] `./gradlew --no-daemon :spec-core:test --tests 'loop.core.workflow.AcceptanceCommandsTrustTest' --tests 'loop.core.orchestrator.AcceptanceCommandsVerifyTest'` passes.
- [ ] `./gradlew --no-daemon :plugins:tracker-github:test --tests 'loop.tracker.github.GitHubTrackerProviderTest'` passes.
- [ ] `./gradlew --no-daemon :cli:test --tests 'loop.cli.GitHubAcceptanceCommandsTest' --tests 'loop.cli.AcceptanceCommandsCommandTest'` passes.
- [ ] `grep -q 'Acceptance commands' docs/plugins/tracker-github.md` passes.
- [ ] The docs state the rule and its limits, and `docs/agents/issue-tracker.md` and `docs/spec-decisions.md` no longer say the `files` tracker only (judgment).
- [ ] The orchestrator edit is limited to call sites (judgment).
- [ ] `./gradlew --no-daemon build` passes.
- [ ] No protected path is touched: scripts/, .github/, WORKFLOW.md, CONTEXT.md, *.gradle.kts, */*.gradle.kts, plugins/*/*.gradle.kts, gradle/, build-logic/src/, gradle.properties, gradlew*, .loop/specs/, docs/adr/.

## Comments

2026-11-28 soule: written in m4-45. The owner chose to move M5 to GitHub issues before writing the rest of the M5 issues; this issue, bl-266, bl-273 and m5-01 run first, on the `files` tracker. Revised after the Fable 5.2 review of the spec and the switch issues.

2026-11-28 15:03Z loop: Loop opened pull request #111 for this issue: https://github.com/soulesidibe/Loop/pull/111

2026-11-28 15:07Z loop: Loop did not merge pull request #111 on its own: the delivery policy is auto, but the auto merge needs every condition and a low merge risk band, so it waits for an operator's approval.
  Merge risk: band medium, score 1.27.
  - alignment: aligned, The diff adds a tracker-declared trust (IssueTextTrust), the GitHub subset rule, core reads in preflight, freeze and verification, plus the docs and tests the issue lists, and no protected path is touched.
  - impact: medium, It lets host-side sh -lc commands run from GitHub issue text, which is a security-sensitive trust boundary, and it changes the public plugin API and tracker parsing.
  - verification: strong, Tests cover each listed case: fake-provider trust unit tests, provider declarations, and CLI end-to-end runs on recorded GitHub answers (frozen-list park and resume, namespaced separation, comment injection). I could only see part of the diff, since the core test and main files were cut.
  - rollback_cost: two_way, The change is code and docs only, with no schema change. The frozen list rows are keyed by the namespaced id and a revert leaves them harmless.
  - error_detection: loud, An untrusted tracker fails preflight with invalid_config, and a changed command list parks the issue as unverified with trace events. An undeclared plugin defaults to untrusted, so it fails closed.
  - band floor medium: the reviewer's diff was cut to fit its prompt limit, 11 of 21 changed files left out in whole or in part
  Once approved, Loop runs the merge check again and merges.

2026-11-29 13:41Z soulesidibe: Sent back by soulesidibe: Sent back after the merge risk review of pull request #111 (Sonnet 5.5 on the whole diff, approve with lows) and a Fable 5.2 security recheck that reproduced two ways text from an author outside the trusted set reaches `sh -lc`. Fix every point below, add a test that fails before the fix for 1 and 2, and keep the rest of the work.
  1. High, reproduced. A reload makes the trust declaration disagree with the running adapter. `TrackerParser.kt:148` computes trust from the reloaded `WORKFLOW.md`, `Orchestrator.kt:1569` makes it effective, `Orchestrator.kt:3143` and `Verification.kt:175` read it, but the GitHub adapter is built once (`Host.kt:239`) and keeps its startup list of associations (`GitHubTracker.kt:66`). Scenario: `loop run` starts with `trusted_associations` holding `CONTRIBUTOR` and no `acceptance_commands`; the operator removes `CONTRIBUTOR` and adds `acceptance_commands` while it runs; the reload passes with only the "Loop keeps reading" warning (`Host.kt:730`); a contributor's issue is dispatched, frozen, and its command runs, verdict verified. Fix: take trust from the settings the live adapter was built with (the startup registry entry, or ask the adapter), or treat a tracker whose settings changed since startup as untrusted until a restart. The same for a reload that reuses a tracker id.
  2. Medium, replay reproduced, the other two reasoned. Trust is per tracker only, so verification outside a dispatch runs the body of an author who is no longer trusted. `Verification.kt:175` never checks the issue's `untrusted_author` block. Paths: `loop replay <attempt> --verify` (`ReplayCommand.kt:183`, `VerificationReplay.kt:203`, where no frozen list means "the list the issue holds now"), a restored verify wait (`Orchestrator.kt:5259`, `NotEligible` not dropped, freezes on first use), and the merge check full rerun (`Orchestrator.kt:5101`). Scenario: an issue with a past attempt and no frozen list (every GitHub issue that existed at the switch), whose author is now outside the list, edits its own body; replay runs the new command. Fix: refuse when the issue as read now is blocked `untrusted_author`, and outside an attempt refuse rather than freeze when no frozen list exists.
  3. Low. `TrackerParser.kt:98`: `read?.trust ?: IssueTextTrust.Trusted` fails open by construction. Return `Trusted` only when the kind is `files`.
  4. Low. `AcceptanceCommandsTrust.kt`, `issueTextTrustOf` (about line 36) reads the tracker with `NamespacedId.read` while `TrackersConfig.trackerOf` returns the primary for every id when there are no extras. Reuse `trackerOf` and treat null as untrusted.
  5. Low. `SqliteEventStore.kt:1087` reads the frozen list as `issue_id IN (namespaced, bare)` for the primary tracker, so a bare row from before m4-12, or a reused tracker id, is shared after the primary moves from `files` to GitHub (m5-01). It fails closed, but contradicts "never share a list". Read the namespaced row only, or say in the docs and the m5-01 checklist how old bare rows are treated.
  6. Low. `ResumeCommand.kt:172`: `loop resume` accepts the changed list, then prints it. Print the new list and require a confirmation flag (or an explicit `--accept-commands`) before accepting it.
  7. Low, docs. `docs/plugins/tracker-github.md`, "The limits" (about line 210): add an organization `MEMBER` with read only or no repository access (also in the default list), and the reload limit if any remains after 1.
  8. Low, docs. `docs/plugins/tracker-github.md`, "The body only" (about line 205): a comment's first line is prefixed by its date and login, not indented. Reword.
  9. Low, docs. `docs/spec-decisions.md` about line 2892 (the m4-18 bullet) says "for `code` their sentences are unchanged"; the preflight sentence changed in m5-00. Add "until m5-00".
  Out of scope here, filed by the operator: the "issue text trust" term in `CONTEXT.md`, a protected path.

2026-11-29 14:22Z agent e7baa481: All nine points of the send back are fixed. 1 and 2 have tests that failed before the fix.
  1. Reload: a reloaded tracker counts as trusted only when the startup entry (the one the live adapter was built from) and the reloaded entry both declare it trusted. A tracker id added by a reload stays untrusted until a restart.
  2. Verification outside an attempt (restored wait, merge check, loop replay --verify) only reads the frozen list and never freezes one. With no list it refuses. It also refuses an issue that is now blocked untrusted_author.
  3. TrackerParser treats a tracker as Trusted only when its kind is files and no plugin was read. Every other case is UNDECLARED.
  4. issueTextTrustOf reuses TrackersConfig.trackerOf, and null counts as untrusted.
  5. The store reads the frozen list by its namespaced id only. A bare row written before m4-12 is never read, so the next dispatch of that issue freezes the list the issue holds at that point. The docs say so, and the m5-01 checklist should mention it too (it is under .loop/specs/, a protected path).
  6. On a changed list park, loop resume now prints the new list, changes nothing and exits 6. loop resume <id> --accept-commands accepts the list and resumes the issue.
  7 to 9. Docs: tracker-github.md now covers the organization MEMBER limit, a narrowed list waiting for a restart, the reload bound, verification outside an attempt, and the fact that a comment's first line is prefixed by its date and login. spec-decisions.md has the m4-18 "until m5-00" note and the m2-09 resume and trust updates.
  Also fixed: the S5 store change had broken four cli tests in AcceptanceCommandsCommandTest whose fixtures seeded bare id rows. They now seed the namespaced id. Lint left by the previous commit is fixed as well.

2026-11-29 14:58Z agent e7baa481: The full build failed on two cli tests that wait on child processes with 30 s deadlines: ClaudeCodeRunCommandTest (the m3-12 rotation test) and StopCommandTest (the m4-10 stop during a drain test). Run alone, ClaudeCodeRunCommandTest passed, and StopCommandTest failed once and then passed 9 of 9. The load average on the machine was between 485 and 750 while they ran, with other Loop runs and Gradle builds going. Neither test touches acceptance commands, resume or tracker trust, so I changed no code and am moving the issue back to review.

2026-11-29 15:05Z loop: Loop updated pull request #111 for this issue: https://github.com/soulesidibe/Loop/pull/111

2026-11-29 15:09Z loop: Loop did not merge pull request #111 on its own: the delivery policy is auto, but the auto merge needs every condition and a low merge risk band, so it waits for an operator's approval.
  Merge risk: band medium, score 1.53, at its worst verdict: impact.
  - alignment: aligned, The diff implements the tracker-declared trust, core reads, docs and tests the issue lists, and addresses all nine send-back points without touching protected paths.
  - impact: high, It lets host-side sh -lc commands run from GitHub issue text, a security trust boundary, and changes the plugin API, the store's frozen-list read and the resume CLI contract (new exit code 6 and a required flag).
  - verification: strong, Tests cover the declaration, the reload bound, verification outside an attempt, namespaced separation, comment injection, and the park and resume flow end to end, but the full build had two load-related flaky cli failures and I could not read most of the diff.
  - rollback_cost: two_way, The change is code and docs only with no schema change, and a revert leaves the namespaced frozen rows harmless.
  - error_detection: loud, An untrusted or undeclared tracker fails preflight with invalid_config, a changed list parks as unverified with trace events, and a missing frozen list refuses, so the design fails closed.
  - band floor medium: the reviewer's diff was cut to fit its prompt limit, 26 of 32 changed files left out in whole or in part
  Once approved, Loop runs the merge check again and merges.

2026-11-29 21:07Z soulesidibe: Sent back by soulesidibe: Sent back after round 2 of the review of pull request #111 (head c736d38). Sonnet 5.5 approved with two lows; the Fable 5.2 recheck confirmed every round 1 fix (its round 1 repro tests now pass) but reproduced a new high, opened by point 4 of the last send back, whose advice was wrong. Fix every point below, add a test that fails before the fix for 1, and keep the rest of the work.
  1. High, reproduced with the real `Orchestrator`, `TrackerPoll` and retries. `AcceptanceCommandsTrust.kt:38-41` resolves trust through `TrackersConfig.trackerOf` (`TrackersConfig.kt:68-71`), which returns the primary for every id once no extra tracker is left. Scenario: a trusted primary and an extra `pub` that trusts `CONTRIBUTOR`, both with the same active state and label; a reload removes `trackers:` and adds `acceptance_commands` (or a kind matched to the primary already has it). The continuation retry of `pub:id-26` is still read from the live `pub` adapter and dispatched as the primary's: `acceptance_commands_frozen`, then `check_started command=touch /tmp/injected-by-contributor`, `verdict verified`. With another extra left it drops as `retry_dropped not_active`. Fix: in `issueTextTrustOf`, refuse any id whose namespace is not a tracker id of the workflow, even with no extras, and take trust from the startup entry of the adapter `TrackerPoll.trackerOf` routes the issue to, ANDed with the reloaded entry of that id. Test it with this scenario.
  2. Low, reproduced. `ResumeCommand.kt:102` and `163-185`: the plain `loop resume` prints the list the issue holds now, while `--accept-commands` accepts the list the issue parked on, so a list shown as harmless can differ from the one accepted. Fix: print the parked list and its digest, require `--accept-commands <digest>`, and say when the issue no longer holds the parked list.
  3. Low, reasoned. `SqliteEventStore.kt:1092`: a bare row is now ignored, so a legacy issue with a bare row refreezes whatever text it holds at its next dispatch, with no park for an edit made since. Fix: a one time migration of rows whose id has no `:` to `default:<id>` (the `files` primary's namespace), with a test, or refuse to dispatch an issue that has only a bare row until it is resumed.
  4. Low, reasoned. No test covers the merge check refusing on `untrusted_author` or on a missing frozen list (`Orchestrator.kt:5122`). Add both.
  5. Low. `AcceptanceCommandsTrust.kt:12-37`: the file level KDoc sits on the wrong constant after the constants moved. Move it to the file header or to `untrustedAcceptanceCommands`. Wrap the very long KDoc line in `Verification.kt` near line 130.
  Filed by the operator, out of scope here: `RetryTarget.of` and `KindLookup` still dispatch a removed tracker's issue as the primary's (backlog), and the m5-01 checklist line on old bare rows (a protected path).

2026-11-29 21:29Z agent ba526d92: All five points of the round 2 send back are fixed. Point 1 has a test that failed before the fix.
    1. Trust of an issue comes from the namespace in its own id, which must be a tracker of the workflow even when no extra tracker is left. It is ANDed with the startup entry of the adapter TrackerPoll.trackerOf routes the issue to. An issue read by another tracker's adapter, or by none, is untrusted until a restart. AcceptanceCommandsVerifyTest runs the reload that removes the extra tracker: red before the fix, green after.
    2. loop resume prints the parked list and its digest, and accepts it only with --accept-commands <digest>. When the issue no longer holds the parked list, it says so.
    3. Bare frozen rows are migrated: a writer's store renames the project's bare rows to the primary tracker's namespaced id, unless that row already exists. Tests are in SqliteIssueIdFormsTest and AcceptanceCommandsCommandTest.
    4. Two MergeCheckOrchestratorTest cases: the merge check refuses with no frozen list, and on an issue now blocked untrusted_author. It runs no command and never freezes a list.
    5. The KDoc is now the file header of AcceptanceCommandsTrust.kt, and the long KDoc line in Verification.kt is wrapped.
  Merged refs/loop/base/main at 8ff266c. Only tracker files came in. ktlintCheck and the focused suites pass.

2026-11-29 21:47Z agent ba526d92: The full build failed on one spec-core test, VerificationReplayTest "a failing check refutes the replay, its rerun shown". It hit the 1 minute runTest timeout. The test runs a plain command check through the real check runner (sh -lc), with no acceptance commands, so the m5-00 changes do not reach it. The load average on the machine was about 200 during the build. Rerun alone it passed 3 of 3, in about 0.25 s each, and the whole spec-core test task passed: 2208 tests, 0 failures. I changed no code and am moving the issue back to review.

2026-11-29 21:48Z loop: Loop updated pull request #111 for this issue: https://github.com/soulesidibe/Loop/pull/111

2026-11-29 21:53Z loop: Loop did not merge pull request #111 on its own: the delivery policy is auto, but the auto merge needs every condition and a low merge risk band, so it waits for an operator's approval.
  Merge risk: band medium, score 1.73, at its worst verdict: impact.
  - alignment: aligned, The diff implements the tracker-declared trust, core reads, docs and tests the issue lists and the two send-back rounds, with no protected path touched.
  - impact: high (floor medium: the diff changes 571 lines outside tests and docs, over half the limit of 1000), It lets host-side sh -lc commands run from GitHub issue text, a security trust boundary, and changes the plugin API, the store's frozen-list keys with a migration, and the resume CLI contract.
  - verification: strong, Tests cover the declarations, the reload bound, verification outside an attempt, merge check refusals, namespaced separation, comment injection, the id migration and the park and resume flow end to end, though I could not read most of the diff.
  - rollback_cost: costly, A writer's store now renames bare frozen-list rows to namespaced ids, so a revert leaves migrated rows that the old code does not read and it would refreeze them.
  - error_detection: loud, Untrusted or undeclared trackers fail preflight with invalid_config, changed lists park as unverified with trace events, and a missing frozen list or an untrusted author refuses, so it fails closed.
  - band floor medium: the reviewer's diff was cut to fit its prompt limit, 29 of 34 changed files left out in whole or in part
  Once approved, Loop runs the merge check again and merges.
