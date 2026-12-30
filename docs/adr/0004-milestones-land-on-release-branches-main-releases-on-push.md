# Milestones land on release branches, each issue's base comes from its milestone, and main releases on every push

Loop delivered every issue to one base branch per workflow, `delivery.pull_request.base`, `main` by default, and Loop had no release: a version was a git sha, and the releases spec planned tags pushed by hand. A milestone's issues reached `main` one by one, so `main` held half a milestone for weeks, and nothing told a user which build was finished.

A milestone now lands on its own release branch, `release/<name>` (for M5, `release/m5`), cut from `main`. An issue's base branch comes from the tracker's milestone field, mapped to a branch by an explicit list in `WORKFLOW.md`. An issue with no milestone, or one with no mapping, keeps the default branch, so backlog fixes go on reaching `main` during a milestone. An issue whose mapped branch does not exist is not dispatched. After the milestone's exit review, the release branch reaches `main` in one pull request, merged with a merge commit by the owner. Each release of `main` is synced into the open release branch by a pull request the owner merges. A release branch has the same ruleset as `main`: a pull request and CI required, no force push, no deletion.

Every push to `main` that changes what ships starts a release. The version is `0.<milestone>.<patch>`: the merge of a numbered milestone release branch `release/m<n>` sets the minor (`0.<n>.0`), anything else bumps the patch, except a merge with the label below. Non-numbered milestones such as R1 land directly on `main` as patches until a branch naming rule is chosen for them, and `release.yml` fails closed on any unrecognized `release/*` branch name (amended 2026-12-14). The publish job waits for the owner's approval, and only then creates the tag and the release, so a push nobody approves publishes nothing.

The owner can also raise the minor without a milestone (amended 2026-12-30). A pull request merged into `main` with the label `release:minor` makes the next release `0.<minor + 1>.0`. Several labeled pull requests in one release raise the minor once. If a milestone branch in the same release sets a higher minor, the milestone wins. A milestone whose number is not above the current minor does not set the minor. Its merge then counts as any other merge.

The release run reads the labels when it computes the version. A label added after that has no effect until the next run. The label on a pull request merged into a release branch has no effect. To raise the minor in that case, put the label on the pull request that merges the release branch into `main`.

## Considered options

- **One base per workflow, switched to the release branch for the length of a milestone:** no code, but backlog fixes would wait for the whole milestone, and the feature that lifts that limit would itself land on the release branch, out of reach of the running Loop, which follows `main`.
- **The base from a label or a body line:** free text an issue author sets would choose where merged code goes. The milestone field with a map in `WORKFLOW.md` keeps the allowed branches in config.
- **Fall back to `main` when the mapped branch is missing:** milestone work would land on `main` silently, the very thing this decision prevents.
- **`milestone/<name>` or `feature/<name>`:** the M5 spec already protects `release/*` and its deny list already refuses an agent's push to it, so a new prefix would need a new ruleset and a new entry for the same rule.
- **Releases from tags pushed by hand:** cheap and safe, but a release depends on remembering to tag. Releasing on push with the approval kept gives the same safety without the step.
- **Plain semver from commit messages:** Loop's commits do not follow conventional commits, and the milestone number already tells a reader what a release holds.

## Consequences

The base branch is per issue everywhere Loop read the one base: the workspace start, the pull request, the merge check, verification's pinned diff base, reactions, and the prompt through `{{ issue.base }}`. Before the feature lands, the milestone in flight pauses, so the feature ships on `main` as a patch and the running Loop gets it. A blocker still resolves on tracker state only: an issue of a release branch blocked by a backlog fix waits for the next sync to have the fix in its base. GitHub closes an issue from `Closes #n` only on the default branch, so Loop's own move closes an issue delivered to a release branch, and the tracker's milestone stays open until the release branch reaches `main`. The tag ruleset protects version tags from update and deletion for everyone but the owner (amended 2026-12-13: GitHub rejects GitHub Actions as a ruleset bypass actor on a user-owned repository, so the creation rule is dropped).

Issues: #221 the per issue base branch, #222 the sync pull requests, #223 blockers across base branches, bl-160 the release workflow, #147 (m5-34) the `release/*` ruleset.
