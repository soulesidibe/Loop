---
id: bl-278
title: "A removed tracker's issue is retried or matched as the primary's"
state: todo
priority: 2
labels: [needs-triage]
blocked_by: [m5-00]
---

## Parent

None. Backlog. From the round 2 Fable 5.2 recheck of pull request #111 (m5-00), 2026-11-29. m5-00 fixes the trust side of this case; the dispatch side is older and outside its scope.

## What

After a reload removes an extra tracker from `trackers:`, `TrackersConfig.trackerOf` returns the primary for every id once no extra tracker is left. `RetryTarget.of` and `KindLookup` then treat a retry or a kind match of the removed tracker's issue (for example `pub:id-26`) as the primary's, while the issue is still read from the removed tracker's live adapter. With another extra left, the same retry is dropped as `retry_dropped not_active`, which is the expected outcome.

## Acceptance criteria

- [ ] A retry of an issue whose tracker id is no longer in the workflow is dropped with a reason naming the removed tracker, whether or not other extras remain. A test with no extra left.
- [ ] A kind match never resolves an issue of a removed tracker to the primary. A test.
- [ ] `TrackersConfig.trackerOf` (or its callers) refuses an id whose namespace is not a tracker id of the workflow, documented in `docs/spec-decisions.md`.
- [ ] `./gradlew build` passes.

## Comments
