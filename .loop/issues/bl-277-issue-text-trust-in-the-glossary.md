---
id: bl-277
title: "The glossary names issue text trust"
state: todo
priority: 3
labels: [needs-triage]
blocked_by: [m5-00]
---

## Parent

None. Backlog. From the merge risk review of pull request #111 (m5-00, acceptance commands on the GitHub tracker), 2026-11-29. `CONTEXT.md` is a protected path for agent issues, so the term could not land in m5-00 itself.

## What

m5-00 adds a tracker's declared trust in its issue text (`IssueTextTrust`, `TrackerProvider.issueTextTrust`, the GitHub tracker's `trusted_associations`), which decides whether acceptance commands from an issue may run. `CONTEXT.md` does not name it, while `docs/plugins/tracker-github.md` and `docs/spec-decisions.md` use it.

## Acceptance criteria

- [ ] `CONTEXT.md` has an "Issue text trust" entry: what a tracker declares, that undeclared means untrusted, and that only trusted issue text may carry acceptance commands, linking m5-00.
- [ ] The term is used the same way in `docs/plugins/tracker-github.md` and `docs/spec-decisions.md`.

## Comments
