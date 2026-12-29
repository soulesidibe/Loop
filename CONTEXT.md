# Loop

Loop takes issues that are ready for an agent from one or more trackers. An agent works on each issue in isolation. Loop verifies the result with checks that the agent did not choose. Loop delivers the result only when the evidence holds. Loop merges by itself only when the merge risk band is low.

## Language

**Issue**:
A unit of work that Loop reads from a tracker. Loop normalizes every issue to one shape, whatever the tracker. An issue can be code or any other work that an agent can do and someone can check.
_Avoid_: Ticket, task, job

**Kind**:
The category of an issue: `code`, `content`, `research`, `ops`, or a custom one. The kind decides how the issue is worked, verified and delivered.
_Avoid_: Ticket kind, issue type

**Run**:
One working period of the Loop service. A run starts when Loop is launched. A run can span several process restarts, when Loop is launched again with the id of the run. Every attempt belongs to exactly one run. A run only groups what happened, for tracing. A run holds no issue state.
_Avoid_: Session (for this meaning), execution

**Project**:
One `WORKFLOW.md` and the state that Loop keeps for it: claims, waiting and parked issues, pending approvals, budgets and the ledger. The project state survives every restart, whatever the run.
_Avoid_: Repo, workspace (for this meaning)

**Attempt**:
One execution of an agent on one issue, inside a run. Retries and continuations create new attempts.
_Avoid_: Run, run attempt, job

**Attempt directory**:
The folder that Loop keeps for one attempt, outside its workspace: `<LOOP_HOME>/attempts/<project_id>/<attempt_id>/`. The folder holds the tool config snapshot and the queued tracker requests. Loop deletes the folder when the attempt ends.
_Avoid_: Attempt folder, attempt workspace

**Attempt file**:
The gzip compressed JSONL file that Loop keeps for one attempt, beside its attempt directory: `<LOOP_HOME>/attempts/<project_id>/<attempt_id>.jsonl.gz`. The file has one record per line, with its `type`, sequence number and timestamp. Loop redacts each record before writing.

The file holds the rendered prompt of turn 1, which `loop show --prompt` prints. It also holds every runner line in full. `loop show --events` prints these lines in place of the cut previews of the store. Loop keeps the file when the attempt ends, until `observability.retention_days` (90 by default) after its last write.
_Avoid_: Attempt log, transcript

**Human channel**:
The way that Loop tells an operator that a run needs them. A notice names the issue, the event, the reason, the pull request URL when there is one, and the next command to type. The event is parked, approval_waiting, delivery_failed or question. The terminal channel is the default, and it prints one line on the `loop run` terminal. `hooks.on_human_needed` runs a host command once per notice. Each wait or park gets one notice, never two.

The comment channel also takes the answer. The answer is a comment on the GitHub issue that starts with `loop:`. One of the `approvers` must write this comment, after the comment that Loop posted for that wait. A comment that Loop posted never counts as an answer.
_Avoid_: Notification channel, alert

**Human log**:
The plain sentence log of a Project: `<LOOP_HOME>/logs/<project_id>.log`. Every run adds to this log, next to the `key=value` operator log on stderr. The log has one line for each thing that a person wants to follow:

- Run start and end, and polls that change something.
- Attempts, turns with tokens and spend, moves, parks, retries, failed hooks and token thresholds.
- The reads, edits and commands of the agent.

Loop redacts each line before writing. `loop log` prints the log.
_Avoid_: Run log (the operator log is a log of the run too), activity log, transcript

**Config version**:
The SHA-256 of a `WORKFLOW.md` text. Every reload records the new and the previous config version. Every attempt records the config version that it started with, and keeps this version to its end. `loop trace` shows the first 8 characters of a config version.
_Avoid_: Config hash, workflow version

**Tool config snapshot**:
The secret free config of one attempt. Loop writes the snapshot in the attempt directory and points to it with `LOOP_TOOL_CONFIG`. `loop tool` reads the snapshot instead of `WORKFLOW.md`. The error messages of `loop tool` call it the attempt config.
_Avoid_: Tool config (on its own), workflow snapshot

**Tracker tools**:
The two tools that an agent uses to write to its issue: `move` and `comment`. On the command line, they are `loop tool move <state>` and `loop tool comment <text>`. Since m2-17, they are also the `move` and `comment` tools of Loop's MCP server. Claude Code names these MCP tools `mcp__loop__move` and `mcp__loop__comment`.

Both ways share one validation and queue the same request. The request has the same `issue_move_requested` or `issue_comment_requested` event and no `source`. Loop applies the request host side when the turn ends. The command line stays for runners without MCP.
_Avoid_: Tracker write (for the request), MCP move (as if it were another request)

**Parked**:
An issue that Loop does not dispatch again until a human resumes it or its tracker state changes. For example, Loop parks an issue after too many failed attempts, or after a spend budget is passed. Loop also parks an issue after too many attempts without progress, or after an `unverified` verdict.
_Avoid_: Stuck, failed, blocked

**Waiting**:
An issue that Loop does not dispatch while it waits for something, whatever its tracker state. It is written `Waiting(reason)`. So far there are three reasons. `verify` means that the checks of the result the agent submitted are running. `approval` means that a verified result waits for `loop approve` under the `human` delivery policy. `merge` means that an approved pull request waits for its merge check, its CI under `ci: actions` (m3-15) and its merge (m2-26).

Loop keeps the wait in the store. If a restart interrupts a check, the check runs again when Loop starts. An approval wait survives every restart. A merge wait resumes in the phase it stored, without a second pull request, a second merge or a lost approval.
_Avoid_: Pending, blocked, in review

**Token threshold**:
A step in the tokens of an attempt, every `budgets.token_threshold_every` (10 million by default). Loop counts these tokens as it counts them for the per attempt token budget. When an attempt crosses a threshold, Loop records a `token_threshold` event, logs the event and runs `hooks.on_token_threshold`. The attempt continues.
_Avoid_: Warning, budget

**Spend budget**:
An opt in limit on what attempts spend. The limit is in tokens or in dollars. Tokens are the latest absolute totals, cache reads included. Dollars are the cost that the runner reports. A budget applies per attempt, per issue, or per project in the last 24 hours. Loop reads the spend from the ledger.

The keys are `budgets.per_attempt_tokens`, `per_attempt_usd`, `per_issue_tokens`, `per_issue_usd`, `per_day_tokens` and `per_day_usd`. They have no default. At 80 percent, the attempt warns once per budget, with a `budget_warning` event, a log line and `hooks.on_budget_warning`. Past the limit, the attempt stops, and Loop parks the issue with `budget` and names the budget.

The per attempt token budget was the token cap until m2-20. A spend budget is different from context occupancy and the prompt budget.
_Avoid_: Token cap (the old name of the per attempt token budget), context limit

**Delivery policy**:
How a kind delivers a `verified` result. The key `delivery.policy` sets the delivery policy. With `human`, the default, Loop posts the evidence summary on the issue and waits as `Waiting(approval)` for `loop approve`. With `auto`, Loop delivers at once. To deliver is to move the issue to the handoff state. When the kind sets `delivery.pull_request`, a pull request delivery comes before this move.

Since m2-28, `auto` needs the opt in `delivery.auto_merge.enabled`. With a merge, `auto` is conditional auto merge. Conditional auto merge needs every auto merge condition and a low merge risk band. Otherwise, Loop falls back to `human`.

On macOS, `loop init` asks the user about auto merge, and writes `auto` only after a yes or with `--yes`. On Linux, it always writes `human`.
_Avoid_: Merge policy, approval mode

**Pull request delivery**:
The delivery of a verified result as a pull request. A kind opts in with `delivery.pull_request` (m2-25). Loop does these steps:

1. Loop looks up the pull request of `loop/<workspace key>`, in every state.
2. Loop pushes the verified commit to that branch, host side, with its own token.
3. Loop opens or updates the pull request. Loop rewrites the whole body from the delivered attempt, with the pull request body template of the kind.
4. Loop comments the URL of the pull request on the issue.
5. As a last optional step, Loop moves the issue.

Each step is separate and idempotent. A pull request that is already merged at the verified commit counts as delivered. When a step is refused for good, Loop records `delivery_failed`, and the result waits for a new approval.

With pull request delivery, verification refutes a work tree that holds uncommitted or untracked files, because a push carries only commits. If the work tree is clean before the checks, Loop restores it to its commit after the checks. So Loop never blames the agent for a file that a check writes.

The push goes from a temporary repository that Loop owns to the explicit https URL of the repository. So no config that an agent can write in the project repository can steer the push. Loop merges the pull request only when the kind also sets `delivery.pull_request.merge`, after a merge check.
_Avoid_: PR flow, publish, ship

**Merge check**:
What Loop does before it merges an approved pull request. A kind opts in with `delivery.pull_request.merge` (m2-26). Loop fetches the tip of the base, host side, into `refs/loop/base/<base>`. If that commit is not already in the branch, Loop merges it into the branch in the issue's own workspace. Then Loop runs every check and holdout again on the result, and runs `diff_policy` against the fetched base. If the base is already in the branch, only `diff_policy` runs again, against the base (bl-32).

The merged head then becomes the delivered commit. Loop pushes this commit without force. When the kind sets `ci: actions` (m3-15), Loop waits for the GitHub Actions runs of this commit. Then Loop merges the commit with a sha guard. The merge happens only if the base tip, read right before the merge, is still the one that Loop checked (at most 3 rounds).

A conflict or a failing recheck merges nothing. Loop comments the reason and sends the issue back to its agent with findings. Every verification of a pull request kind bases `diff_policy` on a base that Loop fetched itself (bl-32). So commits that came from the base are never part of the agent's diff, and a moved local ref hides nothing.

If the check stops in the middle, Loop resumes it from the base that it stored before the merge. Every git command of the check runs with hooks, fsmonitor, signature checks, gpg programs and automatic maintenance off. Each of these commands also runs with a minimal environment, no token and a timeout.
_Avoid_: Rebase check, pre merge CI

**Base branch**:
The branch that the work of an issue starts from. The pull request of the issue targets this branch, and its merge check merges this branch in and lands on it. Every issue has exactly one base branch.

The base branch is the release branch that the milestone of the issue maps to in `WORKFLOW.md`. When the issue has no milestone, or its milestone has no mapping, the base branch is the default base branch of the workflow. Loop does not dispatch an issue whose mapped release branch does not exist (decided 2026-12-01; today one base per workflow, `delivery.pull_request.base`, default `main`).
_Avoid_: Target branch, trunk, main (for this meaning)

**Milestone**:
A named group of issues that ships together. Loop reads it from the milestone field of the tracker. A milestone can map to a release branch. This release branch then becomes the base branch of each issue of the milestone (decided 2026-12-01). Loop's ids, such as `m5-12`, name the milestone in their prefix. But Loop reads the field, not the id.
_Avoid_: Epic, sprint

**Release branch**:
A long lived branch, `release/<name>`, where the issues of one milestone land. So the default branch only takes finished milestones and backlog fixes. The issues of the milestone have this branch as their base branch. The release branch reaches the default branch in one pull request, after the exit review of the milestone. Agents never push to a release branch (decided 2026-12-01).
_Avoid_: Feature branch, milestone branch

**Part**:
One thing that Loop does in a project, for example the sandbox or the auto merge. The parts for the work are the issues, the sandbox, the checks, the issue criteria and the test guards. The parts for the delivery are the pull request, the merge risk, the CI wait, the auto merge and the branch rules. `loop doctor` and `loop init` end with one line for each part, `on`, `off` or `unknown`. A line is not a check of the doctor, and it does not change the exit code.
_Avoid_: Feature, module

**Auto merge condition**:
One hard veto of conditional auto merge (m2-28, story 100). Loop reads the conditions right before the merge of a pull request that the `auto` policy approved. The conditions are `verified`, `merge_check`, `ci`, `no_lost_tests`, `protected_paths`, `diff_size`, `diff_base_pinned`, `judgment_calls`, `unconfined_simulator`, `workspace_only_files` and `no_change_request`. If any one condition fails, Loop falls back to the `human` policy, and the comment names the condition.

`judgment_calls` applies only with `auto_merge.judgment_calls: wait`. Loop reads it before the merge risk review and again right before the merge. `unconfined_simulator` means that no check of the kind, visible or holdout, holds an iOS simulator. The code that such a check runs can leave the sandbox. Loop reads this condition at the same two times. `workspace_only_files` means that the workspace holds no file that git ignores or does not track, other than dependencies, build output, the `.scratch` folder and the result file. The checks run in the workspace, so they can pass on such a file, and the merged commit does not hold it. This condition applies only when no successful CI run tested the merged head. Loop decides it with `ci`, after the merge risk review. `no_change_request` (bl-265) means that no change request of a trusted reviewer stands, on any head. Loop reads it with `ci`, after the merge risk review.
_Avoid_: Merge gate (for one condition), rule, check (a check is part of the verify contract)

**Merge risk assessment**:
What follows the auto merge conditions (m2-28). Facts that the code computes set floors. A read only reviewer session gives one verdict for each dimension: alignment, impact, verification, rollback cost and error detection. Loop computes the weighted score and its band: low, medium or high.

Auto merge needs a low band and no dimension at its worst verdict. If the reviewer fails, Loop falls back. Loop records the assessment as `merge_risk_assessed`.
_Avoid_: Risk score (the score is one part), review (for the whole assessment)

**Reaction**:
What Loop does by itself when a pull request that it opened changes while the issue waits for approval. The changes are a merge conflict, failed CI, a change request by a trusted reviewer, or an approval with green checks. You set a reaction for each change under `reactions:` in `WORKFLOW.md`, as `send_to_agent` or `notify_human`. `send_to_agent` ends the wait and sends the issue back to its agent, as a retry of kind `reaction`. This retry takes a `max_attempts` slot. Without `reactions:`, Loop watches nothing.
_Avoid_: Trigger, hook (for this meaning), auto fix

**Evidence summary**:
The comment that Loop posts, as `loop`, on an issue whose verified result waits for approval. The comment names the attempt and the workspace fingerprint. It lists each check that passed, with its exit code, duration and evidence file. For a holdout check, it says only that the check passed. It also names the judgment calls, because no check proves them. Loop builds the comment from the facts of the verification, never from the words of the agent.
_Avoid_: Report, verification comment

**Handoff state**:
The tracker state that an issue moves to when the work of the agent is ready for someone else to look at. An example is `Human Review`. On the GitHub tracker, `review` and `needs_info` are made of labels. The issue stays `open`, gets its handoff label and loses its required labels.
_Avoid_: Handoff (on its own), review state

**Check**:
One test of the verify contract of a kind. Loop runs the check itself after the agent submits its result. An example is a `command` that runs in the workspace and passes on exit 0. The agent never chooses a check or runs it for Loop.
_Avoid_: Test (on its own), validation, gate

**Holdout check**:
A check that the agent never sees, from the `holdout:` list of a kind. Its script is in the holdout folder, `<LOOP_HOME>/holdout/`, outside every workspace and the repository. The script runs with `LOOP_HOLDOUT` set to that folder. Loop runs a holdout check after every visible check passed. Loop counts it in the verdict like the visible checks.

Loop never saves the output, exit code or duration of a holdout check. Its records say only that it passed, failed or could not run. A failure tells the agent only that a hidden check failed. The Claude Code settings that Loop generates deny reads and edits under the holdout folder. This is a guardrail, not a sandbox: the agent runs as the same OS user.
_Avoid_: Hidden test, secret check, private check

**Readiness check**:
The test that the `ready:` contract of a kind makes in code before dispatch, in Loop mode. The description of the issue must have every required section, such as `## Acceptance criteria`, with content. Loop does not dispatch an issue that fails this test. Loop comments once and adds the `needs-info` label.
_Avoid_: Triage (the judgment a triage agent adds on top), validation

**Verdict**:
What verification concludes about a submitted result from its checks: `verified`, `refuted` or `unverified`. `verified` means that every check passed. It is the only verdict that is delivered. `refuted` means that a check failed. `unverified` means that there is no check, or that a check could not run.
_Avoid_: Result, status, outcome

**Judgment call**:
An acceptance criterion with no command. No check can pass a judgment call. When a kind runs the commands of the acceptance criteria (`acceptance_commands`), Loop lists the judgment calls in the evidence for a human. Loop never counts them as passed. With `auto_merge.judgment_calls: wait`, an Issue that has one waits for an approval. With `allow`, the default, a judgment call does not stop an auto merge.
_Avoid_: Manual check, prose criterion

**Frozen command list**:
The acceptance commands of an Issue, as Loop read them at its first dispatch. Loop keeps them in the store as a digest and a count. Later attempts and restored waits verify against this list. Loop never runs criteria that hold other commands. The Issue parks `unverified` until `loop resume` accepts the new list.
_Avoid_: Command cache, snapshot

**Evidence**:
The saved full output of one check run, with stdout and stderr merged as written. Loop saves it in a file beside the attempt file: `<LOOP_HOME>/attempts/<project_id>/<attempt_id>.evidence-<n>.log`. A header stamps the file with the check, its command, exit code, duration and the workspace fingerprint. Loop redacts the whole file before writing. Each verdict names the evidence it rests on. `loop show --evidence` prints the evidence.
_Avoid_: Log, check output (for the saved file), proof

**Ledger**:
The measure of the work of a Project. The ledger has one JSONL line per turn in `<LOOP_HOME>/ledger/<project_id>.jsonl`, and one row per finished attempt in the store. Each line and row has the tracker, kind, runner, model, template version, tokens, cost and wall time. The row of an attempt also has its checks, guards, verdict and human touches. A measure that nobody could report is null, never zero. Tokens come from the absolute totals of the runner, and Loop never adds them twice.
_Avoid_: Metrics, usage log, report (the report reads the ledger)

**Human touch**:
A moment when a human had to act on an issue. It is `loop resume`, `loop approve`, or a change of the issue in the tracker that Loop sees. Such a change is a move that does one of these things:

- Unparks the issue.
- Stops its attempt.
- Wins over a verified move.
- Sends the issue back to the active states.

Loop records a human touch as a `human_touch` event. Loop counts it once, in the next ledger row of the issue.
_Avoid_: Intervention, manual step

**Result file**:
The result that an agent submits, in the PLAN section 7 shape. Under a runner without tools, the result goes to `.loop/result.json` in the workspace of the agent. In Loop mode, Loop removes a stale result file at the start of each attempt. Loop takes the file once after a turn and saves it beside the evidence as `<attempt_id>.result-<n>.json`. Then Loop acts on its `status`:

- `done`: Loop verifies the result like an intercepted move.
- `needs_info`: Loop asks the question.
- `blocked` and `failed`: the attempt fails.

Claude Code submits the same result with the `submit_result` tool of Loop's MCP server (`loop tool mcp`). Loop queues this result and takes it on the same path, with `source` = `mcp`.
_Avoid_: Output file, result.json (on its own)

**Change description**:
The agent's own account of a change, written for the pull request in its result file. It says what changed, in plain words that a non-developer can read. It also says how the change was built, and the decisions that were made and why. A `done` result must have it when the pull request body template of the kind uses it. The default template uses it.

The pull request shows the change description under a heading that names it as the words of the agent. This heading is above the proof that Loop builds from facts. The verdict never rests on the change description.
_Avoid_: PR summary, release notes, summary

**Pull request body template**:
The strict template that a kind renders into the body of the pull request that it delivers. The template uses the change description, the facts of the verification and ready made blocks of these facts. A kind sets its own template. Without one, Loop's default shows the change description, then the proof, then the technical facts, folded. Whatever the template, Loop redacts the body, quotes every `@name`, caps the change description and keeps the issue link.
_Avoid_: PR template (GitHub's own file), body format

**Workspace fingerprint**:
A short value that identifies the state of a workspace when a verification starts. For a git work tree, the value is `git:<HEAD>:<diff hash>:<untracked hash>`. Its parts are the commit and a hash of the uncommitted changes against that commit. The last part is a hash of the untracked files that git does not ignore. For any other folder, the value is `tree:<hash>` of every file.

The result file `.loop/result.json` at the top of the workspace is never part of the fingerprint. Every other file under `.loop/` is part of it. The same state always gives the same value, and one changed file changes the value.
_Avoid_: Checksum, snapshot, workspace hash

**Prompt slot**:
One part of a rendered prompt. The slots follow the priority order of the plan. They are the template and its rules, the issue, verify findings, the session brief, lessons and context sources. Loop records the size of each slot with every rendered prompt (m1-17). From M3, the slots fill the prompt budget in that order.
_Avoid_: Prompt section, prompt part

**Session brief**:
What a new agent session receives when it continues an attempt after a rotation. The brief has the goal, the workspace state, check results, counters and the agent's own notes. Loop builds the brief from facts.
_Avoid_: Handoff, summary

**Secret**:
A credential value that Loop knows from the host environment, or a value that matches a token pattern. From the host environment, Loop knows a `$NAME` under `tracker.provider.*` other than a path, the `$NAME` of `delivery.pull_request.token`, and an Anthropic key. Loop replaces a secret with a marker before it writes anything. Paths are not secrets.
_Avoid_: Env ref (a `$NAME` reference, which can also be a path)
