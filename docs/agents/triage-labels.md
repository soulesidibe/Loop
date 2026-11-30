# Triage labels

The skills speak in terms of five canonical triage roles. This file maps those roles to the label strings used in this repo's two trackers (see [the issue tracker](issue-tracker.md)). On `gh`, the primary tracker, they are GitHub labels. On `default`, the files backlog, they go in each issue's `labels` front matter field.

| Label in mattpocock/skills | Label in our tracker | Meaning                                  |
| -------------------------- | -------------------- | ---------------------------------------- |
| `needs-triage`             | `needs-triage`       | Maintainer needs to evaluate this issue  |
| `needs-info`               | `needs-info`         | Waiting on reporter for more information |
| `ready-for-agent`          | `ready-for-agent`    | Fully specified, ready for an AFK agent  |
| `ready-for-human`          | `ready-for-human`    | Requires human implementation            |
| `wontfix`                  | `wontfix`            | Will not be actioned                     |

When a skill mentions a role (for example "apply the AFK-ready triage label"), use the corresponding label string from this table.

## How the labels fit Loop's trackers

- `ready-for-agent`: Loop dispatches only open GitHub issues and `todo` file issues with this label. Only the owner applies it.
- `ready-for-human`: built by hand; Loop never dispatches it.
- `deferred`: a triaged issue whose brief is complete but which waits for the current milestone to close. Loop never dispatches it. Set it back to `ready-for-agent` to dispatch it. Not a skill role.
- `needs-info`: on GitHub it is also the handoff label of an agent's move to `needs_info`, which adds it and removes `ready-for-agent`. In files it goes with the state `needs_info`.
- `needs-review`: GitHub only, the handoff label of an agent's move to `review`. Not a skill role.
- `wontfix`: on GitHub the issue is also closed as not planned. In files it goes with the state `canceled`.
- `priority:1` to `priority:4`: GitHub only, the issue's priority; a file issue has its `priority` field. An issue with no priority sorts last.
- To send a GitHub issue back to Loop, a human restores `ready-for-agent` and removes `needs-review` or `needs-info`.
