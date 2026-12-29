---
# Written by loop init. The keys are explained in Loop's README and docs/. Check this file with loop doctor.
# The tracker: the issues of acme/widgets on GitHub. Loop works the open ones labeled ready-for-agent.
tracker:
  kind: github
  provider:
    repo: acme/widgets
    # A fine grained token limited to this repository, with Issues read and write.
    # Read from the variable GITHUB_TOKEN, exported in the shell that starts loop run.
    token: $GITHUB_TOKEN
  active_states: [open]
  terminal_states: [closed]
  required_labels: [ready-for-agent]
workspace:
  # Each issue gets a clone of this repository there, outside your checkout, on a branch of its own.
  root: ../widgets-workspaces
  git: clone
# This system has no sandbox Loop can use, so the agents, the checks and the hooks run unsandboxed, with
# all of your access. Give Loop a user and a machine you are ready to lend to an agent.
sandbox:
  kind: none
agent:
  # One agent at a time to start with, ten turns per attempt.
  max_concurrent_agents: 1
  max_turns: 10
# Limits on what the agents spend. At 80 percent Loop warns. Past the limit, it parks the issue. To set a limit,
# remove the # before budgets: and before the limit. A dollar limit holds only with the claude-code runner, the only
# one that reports its cost.
#budgets:
#  per_issue_tokens: 20000000
#  per_day_tokens: 100000000
#  per_day_usd: 20
runner:
  kind: claude-code
runners:
  claude-code:
    command: claude
# Loop mode: when the agent hands off, Loop runs the checks in its workspace, and delivers only a verified result.
kinds:
  code:
    verify:
      checks:
        - { type: command, run: "go build -o /dev/null ./... && go test ./..." }
    delivery:
      # human: a verified result waits for loop approve <issue>. loop init never turns on auto merge.
      policy: human
      # After your approval, Loop pushes the verified commit and opens a pull request. The token also needs
      # Contents read and write, Pull requests read and write, and Actions read.
      pull_request:
        repo: acme/widgets
        token: $GITHUB_TOKEN
        # The branch the pull request targets.
        base: main
---
You are working on issue {{ issue.identifier }}: {{ issue.title }}.

{{ issue.description }}

Do the work in the current directory, a clone of the repository on a branch of its own, and commit it there. Never push, never switch branches and never rewrite history.

Run `go build -o /dev/null ./... && go test ./...` before you hand off: Loop runs it too, and delivers only a result that passes it.

When the work is committed, move the issue to review with Loop's move tool (`mcp__loop__move`, or `loop tool move review`). If you need a human to answer a question, comment it with Loop's comment tool, then move the issue to needs_info.

{% if loop.verify_findings %}{% if loop.retry_kind == "sent_back" %}A human read your last result and sent it back for the reason below. Address every point of it, and keep the work it does not mention.{% else %}Your last result was not accepted. Fix what is named below, without changing or skipping a check.{% endif %}

{{ loop.verify_findings }}{% endif %}

{% if loop.answer %}A human answered your earlier question:

{{ loop.answer }}{% endif %}
