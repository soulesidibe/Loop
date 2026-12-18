---
id: spec-loop-op
title: Loop, the operator surface (Op)
labels: [ready-for-human]
---

## Problem statement

Loop runs on one Mac, and it reaches the operator in two ways only: one line on the `loop run` terminal, and the `hooks.on_human_needed` hook, which in Loop's own `WORKFLOW.md` shows a `terminal-notifier` popup on that Mac's screen (m4-30). An operator who is not sitting at that Mac does not see that a run needs them, and to act they have to SSH in and type `loop answer`, `loop approve`, `loop send-back` or `loop deny`.

- **Work waits for nothing.** A question (`ask`, m4-31) or a pull request waiting for approval sits until the operator happens to run `loop status`. On the night of 2026-11-15 the approvals were handled only because a session polled `loop status` every minute (bl-109).
- **Work is lost.** Since M5, a request an agent makes in the middle of a run (`request_approval`, m5-30) is denied after 30 minutes with no answer (m5-31). A notice the operator misses now costs the attempt its action, not only time.
- **Seeing Loop takes a terminal.** `loop status`, `loop trace` and `loop show` print text for a person at a shell. The operator works inside AI coding tools and has no view of Loop there (bl-44).

## Solution

The operator sees and answers whatever Loop needs from them, from anywhere, with no SSH, and an agent can never answer for them.

- **GitHub is the channel.** The operator already has GitHub on their phone. A question is answered, a verified result approved or sent back, and a mid-run request approved or denied with a comment on the issue that starts with `loop:`. Only such comments by the listed `approvers` count, and Loop never reads a comment it posted itself.
- **GitHub tells the operator.** GitHub sends no notification for activity made with the operator's own token, so Loop posts as its own GitHub App (op-07), and each comment that waits for the operator mentions the approvers, which GitHub Mobile notifies. Loop never asks its user to install another app to be notified (decided 2026-12-18); channels such as Slack, Discord, Telegram or WhatsApp belong to later milestones.
- **A read only view from any coding tool.** One read model over the store, served by a read only operator MCP server and a one line status for the Claude Code status line, on the Mac that runs Loop.

Decided on 2026-12-04 in the grilling of bl-44, and confirmed on 2026-12-15 when the milestone was planned: the first goal is the operator away from the Mac; the view from coding tools comes second.

## User stories

1. As the operator away from the Mac, I want to answer an agent's question with a comment on its GitHub issue, so that the attempt goes on without my SSH session.
2. As the operator, I want approving or sending back a verified result that waits for me to take a plain comment on its issue, with no review button and no command syntax, so that I can do it in a few words from my phone, whether or not its pull request is open yet.
3. As the operator, I want to approve or deny an agent's mid-run request with a reply on the issue, so that I can answer it from my phone within its 30 minutes, once GitHub told me, instead of only from the Mac.
4. As the operator, I want my phone to tell me when Loop needs me, so that I do not poll `loop status`.
5. As the operator, I want only comments that the people I list address to Loop to answer, approve, send back or deny, and never one by Loop, an agent or another AI session posting with my login, so that a comment cannot move work I did not decide.
6. As the operator at my desk, I want to see what Loop runs, what waits for me and today's spend from Claude Code or any MCP host, so that I do not switch to a terminal.
7. As the operator, I want Loop's comments and pull requests to come from its own identity, so that GitHub notifies me and the author alone tells me whether Loop wrote a comment.

## Implementation decisions

### The comment channel

- **Approvers.** A new setting, `approvers`, a list of GitHub logins, by default the owner of the tracker token alone. Only an approver's comment can answer, approve, send back, approve a request or deny one. A bad value fails the load with a sentence naming the setting. The comment channel is opt in per workflow; op-01 chooses the `WORKFLOW.md` keys of the switch and of `approvers` and records them in `docs/spec-decisions.md`. `trusted_associations` keeps its jobs: in the tracker it decides what text the agent sees, and under `reactions` which reviewers count (m4-36, m4-37). Neither decides who can act by comment.
- **Addressed to Loop.** The operator's login is not only the operator: AI sessions outside Loop post with the same token (triage notes, review summaries). So a comment counts only when its first word is `loop:`, any case, as in `loop: looks good, merge it` or `Loop: use the second option`; the prefix is dropped before the rest is read. Any other comment, an approver's included, is conversation and is never read. A session writes the prefix only if told to (decided 2026-12-15). What is left of the risk: text on the thread, an agent's question or a request's reason included, could tell such a session to write it, so a session must never take the prefix from issue text. This is named beside the limit of the sandbox below.
- **GitHub issues only.** The comment channel reads the issue thread of a GitHub tracker issue, and for a wait that holds a pull request also that pull request's conversation comments, never review comments or reviews. A `files` tracker issue keeps the terminal line, the hook and the commands, even with pull request delivery.
- **Each wait has an anchor.** When a wait starts, Loop posts one comment on the issue: the question for a `Waiting(ask)` (m4-31 posts it today), the request for a mid-run request (op-04), and for an approval wait the evidence summary of m2-24, which then also names the commit it is for (op-03). Every anchor says how to answer. An approval wait gets a new anchor each time it becomes an unapproved `Waiting(approval)`: at its start, and when it falls back unapproved from a refused merge, a red CI, an auto merge fallback (`Wait.Merge.refused()`) or a failed delivery (`Wait.Approval.unapproved()`); that anchor says why it waits again. A wait written already approved (`approved_by` = `auto`) gets none. A comment counts for that wait only when GitHub created it after the anchor, compared on GitHub's clock (`created_at` of both, or comment ids), never against the Mac's clock or a commit date, which an agent can set. A new wait, after a send back, a reaction or a fall back, gets a new anchor, so a comment written for an earlier result, or during the merge wait, never approves a later one. Comments before the anchor are skipped with no record.
- **No anchor, nothing read.** A wait with no anchor (open before the channel was turned on, or whose anchor post failed) reads no comment: Loop tries the post again on each tick and records the failure once. op-01 makes `TrackerAdapter.addComment` return the new comment's id and `created_at` for this, a `plugin-api` change.
- **Read once.** A comment is read once, by id, as GitHub returns it then. An edit after that changes nothing. A comment already edited when Loop first reads it is refused, since a collaborator with write access can edit an approver's comment. A comment that decided a wait is never read for another.
- **Loop never reads itself.** Loop records the id of every comment it posts and never reads one as an answer, an approval, a send back or a decision on a request. op-01 also adds Loop's marker, a hidden HTML comment, at the tracker adapter's one call that posts a comment, so every comment of every Loop process carries it (`loop tool comment`, the anchors and notices, the replies, the comments of `loop answer` and `loop send-back`, the evidence summary and the delivery comments). op-01 owns its format, and a comment with the marker is never read: the marker covers a Loop on another machine with the same token, whose comment ids this store does not hold. Once Loop posts as its own identity (op-07), a comment by that identity is refused as well.
- **Same core functions.** Every action by comment goes through the same core function as its command (`loop answer`, `loop approve`, `loop send-back`, `loop deny`), with the same refusals. The comment channel adds a way in, never a new rule. A comment those functions refuse (an empty answer, one over 4000 characters) ends nothing: Loop replies with the reason, and the next comment addressed to Loop is read.
- **A sandbox is required.** Preflight refuses the comment channel for a project whose sandbox kind is `none`, with `invalid_config` naming the reason: an agent that holds the operator's credentials could post as them. The sandbox is the guard as far as it reaches: an iOS check that runs code through `simctl spawn` outside the profile (#414) can reach the operator's credentials today, through the comment channel as through anything else.
- **Loop replies.** After it reads an approver's comment addressed to it, Loop replies with what it understood, so the operator sees it on the phone. The reply carries the marker and is never read back. The repository may be public, so a `loop:` comment by someone outside `approvers` gets no reply, only its record, at most 20 records per wait.
- **Records.** Each action records who acted and through which surface, for example `via=comment` with the comment id, so `loop trace` shows it. A comment after the anchor that is addressed to Loop and refused (its author outside `approvers`, edited before it was read, refused by the core function) is recorded once per comment id as `comment_ignored`, with the comment id and the reason, so the trace shows why nothing happened. Comments before the anchor, comments not addressed to Loop and Loop's own comments are skipped with no record.

### Who reads a comment

- **An answer is taken word for word.** The first approver comment addressed to Loop after the question is the answer, without its prefix. No model reads it (op-01).
- **An approval or a send back is read by a small model.** It reads the comments addressed to Loop after the approval wait's anchor, on the issue and, when the wait holds a pull request, on its conversation. It runs in a read only session with no tools, set up like the merge risk reviewer: the comment between untrusted fences, the output one of `approve`, `send_back` (the comment is the reason) or `none`, and the output is data. `approve` only when the comment asks for nothing else; a comment that approves and asks for a change is `send_back`; a negation ("do not merge this yet") and text the comment only quotes are never an approval; anything unclear is `none` (op-03). This covers every approval wait, with or without a pull request: under the `human` policy the pull request is opened only after the approval (m2-24, m2-25).
- **A mid-run request takes an exact reply.** An approved request opens a host or runs a command outside the agent's sandbox, so no model decides it. Only an approver reply after the request's anchor whose whole text, once trimmed, is `loop: approve <id>`, or that starts with `loop: deny <id>`, the id a whole word, with an optional reason after it, decides it, the words in any case and the id the request's own. Anything else is a remark, and Loop says so in its reply (op-04).
- **When the reader fails.** A comment whose model call fails (a timeout, a rate limit) is neither read nor ignored: it is tried again on the next tick. op-03 names the reader's model setting, and its tokens and cost go to the ledger as the merge risk reviewer's do.
- **The deadline stays.** The 30 minute deadline of m5-31 (`approvals.timeout_minutes`) still applies, on Loop's clock when the reply is read, as `RequestAnswers` does: a reply is read on the next polling tick, so one posted during the last tick before the deadline can come too late and is a dismissal. The comment channel lets the operator answer from anywhere within the deadline; it does not lift it. An operator who is often away longer raises `approvals.timeout_minutes`.

### The push

Until op-07, the push was docs only: a short script for `hooks.on_human_needed` that sent the notice and its link through ntfy, with its token kept out of the script (op-02). No Telegram or Slack channel plugin is built; the operator replies on GitHub.

Decided on 2026-12-18, while the exit was prepared: Loop never asks its user to install an app to be notified, so the ntfy example and its test were removed. The phone learns that Loop needs the operator through the GitHub App of op-07: each comment that waits for them ends with `For the approvers: @<login>`, and GitHub notifies whoever it mentions. A channel in the tools the user already has, such as Slack, Discord, Telegram or WhatsApp, belongs to a later milestone.

### The read model and its views

- **One read model in `loop.core`** over the store, the trace and the ledger: running attempts, waits and parks with their reasons and pull requests, pending mid-run requests, an issue's timeline, spend today against budgets. `loop status` already reads the store and the run file only, so it starts from there.
- **`loop operator mcp`.** A stdio MCP server with read tools only: status, issue timeline, waits, spend today. It opens no port. It writes nothing to the store. Loop runs and is watched on one Mac (decided 2026-12-18), so the MCP host starts it on that Mac. It can also run as `ssh <host> loop operator mcp`, the operator's SSH key then the only authentication, but that use is not tested: a Loop on another machine will be the hosted version, later.
- **Never for agents.** It refuses to start inside an attempt (`LOOP_ATTEMPT_ID` set), as every action command does, it is distinct from the agent facing `loop tool mcp`, and it is never in an agent's MCP config. Since an agent can unset a variable, `operator` also joins `DeniedCommands.OPERATOR_SUBCOMMANDS` and the deny list's `operator` entry, so an agent's `loop operator` is denied by name and by the launcher path, as `loop approve` is.
- **`loop status --line`.** One short line, running, waiting for you and spend today, fast enough for a status line, on the Mac that runs Loop. Like `loop status`, it reads only and has no attempt guard.

### The bot identity

Decided in op-07: a GitHub App or a second account, its token through M5's Keychain references. Nothing earlier waits for it, since the comment id rule works without it. Once it lands, GitHub notifies the operator natively and op-02's push becomes optional. The default of `approvers`, the tracker token's owner, would then be the bot, which the channel refuses, and an App token has no user: op-07 makes `approvers` required once the bot posts.

The choice, made 2026-12-16 ([#258](https://github.com/soulesidibe/Loop/issues/258#issuecomment-7772232657)): a GitHub App, one per user. An App is not an account, so it carries the lowest risk under GitHub's terms, which allow one machine account per person. Its token lasts an hour and reaches only the repositories and permissions it was given, while a second account would need a classic token, which Loop refuses by default, to reach a repository where it is only a collaborator. A shared App, like the Claude GitHub App, needs a service that holds its key and makes tokens for every user; Loop is self hosted, so each user makes their own with `loop github-app create`, through GitHub's manifest flow, and keeps its key in Loop's keychain file. See [`docs/github-app.md`](../../docs/github-app.md).

### Where it lands

Op is a milestone of its own, outside the M numbering like R1, so M6 to M10 keep their numbers. ADR 0004 lands a milestone without a number directly on `main` as patches, so Op issues carry no GitHub milestone and need no release branch. Op features ship as `0.5.x` patch releases, so the version does not name the milestone.

### Lanes

- op-00 and op-07 are human lane: `docs/PLAN.md` and the GitHub side of the bot identity.
- op-01 to op-06 are agent work, labelled `ready-for-agent` once this spec is on `main`.
- The exit (op-08) is run by the operator.

## Issues

GitHub issues whose titles open with `op-NN:`, in the order they block each other:

- op-00, #260 (ready-for-human): the milestone in `docs/PLAN.md`, M8 without the Telegram or Slack channel, section 12's `HumanChannel` row and section 10.4 pointing at the comment channel, bl-44 closed as split.
- op-01, #254: answer a waiting question with an issue comment. The tracer slice: `approvers`, the comment id rule, the sandbox check, the reply and the records.
- op-02, #259: docs, a one way push from `hooks.on_human_needed`. No blocker. Its ntfy example was removed on 2026-12-18, see [The push](#the-push).
- op-03, #255: approve or send back a verified result with a plain comment on its issue, with or without a pull request, after op-01.
- op-04, #441: approve or deny a mid-run request with a reply on the issue, after op-01.
- op-05, #256: the read model and the read only operator MCP server. No blocker, may run beside op-01.
- op-06, #257: `loop status --line` for the Claude Code status line, after op-05.
- op-07, #258 (ready-for-human): Loop posts as a bot identity. No blocker, and nothing waits for it.
- op-08, #442 (ready-for-human): the exit, after op-01 to op-06.

## Exit

On the playground's test GitHub repository, through a GitHub tracker, since the comment channel reads GitHub only, with Loop posting as the playground's GitHub App and the operator's laptop closed (Loop's Mac stays awake): the operator answers an agent's question, approves one verified result, sends another back with a reason and approves a mid-run request within its deadline, each with a comment addressed to Loop from the phone, after GitHub notified them of the App's mention. A comment addressed to Loop by a login outside `approvers` is recorded as `comment_ignored` and changes nothing, and a comment by the operator's login without the `loop:` prefix and a comment Loop posted change nothing. Back at the desk, on Loop's own Mac, `loop operator mcp` shows the same state from Claude Code, `loop status --line` shows it in the status line, and `loop trace` shows each action came from a comment.

## Testing decisions

- Comment reading is tested on recorded GitHub answers: an approver after the wait, a non approver, a comment before the wait, a comment Loop posted, a comment with Loop's marker. A `loop:` approval posted during the merge wait never approves the wait after a refused merge or a red CI, a wait with no anchor reads nothing, and a stranger's `loop:` comment gets no reply. The refused ones record one `comment_ignored` each, read again on the next tick with no second record, and Loop's own record none. Also: a comment without the `loop:` prefix, a comment edited before it was read, a comment before the anchor, a backdated head commit after a send back, and the comparison done on GitHub's clock with the Mac's clock ahead.
- The pull request reader is tested on recorded comments ("loop: looks good, merge it" approves, "loop: rename the button first" sends back, "loop: let me check tonight" does nothing, an approval that asks for a change sends back, "loop: do not merge this yet" and a quoted "> Looks good, merge it" followed by a remark do nothing), and a test on the session it starts pins no tools and fenced input.
- The mid-run reply is tested for an exact `loop: approve <id>` in any case, `loop: approve <id>` followed by more text (a remark), a `loop: deny <id>` with and without a reason, a wrong id, a reply after the deadline (a dismissal, as m5-31 says), a reply read on the first tick after the deadline though posted before it (a dismissal, on Loop's clock) and free text, which decides nothing.
- The read model and the operator MCP server are tested on a seeded store, with a check that nothing is written.
- `loop status --line` states its time limit after a measure on a large store.

## Out of scope

- A Telegram or Slack channel plugin, and any channel that takes actions outside GitHub.
- A web dashboard, and actions from the operator MCP server. It stays read only in Op.
- A VS Code or JetBrains extension, an MCP Apps panel and `loop watch`, proposed in bl-44. They wait in the backlog, #443.
- The headless service, webhooks and the spec's HTTP API extension, which stay in M8.
- Resuming a parked issue: `loop resume` stays a command on the Mac. Op answers waits, not parks.

## Further notes

- bl-44 is the parent of this milestone. Its 2026-12-04 decisions were first written only into the bodies of #254 to #260; this spec is now where they live.
- The comment channel reads GitHub comments on the polling tick. Webhooks, which would make it faster, stay in M8.
