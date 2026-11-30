---
id: bl-280
title: "Mid turn token estimate on a turn with no result line, and the silent ledger file after its first warning"
state: todo
priority: 3
labels: [needs-triage]
blocked_by: []
---

## Parent

None. Backlog, not scheduled in a milestone.

## What

Split out of bl-64 on 2026-11-30. Both questions came from the triage of bl-31 and were carried in bl-64 so they were not lost, but neither is about human touches, and bl-64 is parked.

Questions for triage:

1. For a turn with no `result` line (a timeout after a `result` line is bl-37's), record the mid turn estimate as the turn's tokens, marked estimated, or keep null? Null is honest but hides the most expensive failures. The docs say the mid turn estimate is never recorded as usage.
2. Is a silent ledger file after the first warning acceptable, or should each run repeat the warning once per file? `HumanLogFile` reports the first failure only, by design in its KDoc, and the ledger file does not rotate.

## Acceptance criteria

- [ ] Triage settled both questions and recorded the answers in this issue's comments (judgment).
- [ ] This issue is relabelled with implementation criteria, or closed as wontfix (judgment).

## Comments

2026-11-30 soule: filed from bl-64's questions 3 and 4 when bl-64 was parked.
