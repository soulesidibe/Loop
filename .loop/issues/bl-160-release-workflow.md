---
id: bl-160
title: "Release workflow: a push to main builds, attests and publishes the archives after approval"
state: canceled
priority: 2
labels: [ready-for-human]
blocked_by: [bl-159]
---

## Parent

[Loop, ready to install builds](../specs/loop-releases.md), amended 2026-12-03 by [ADR 0004](../../docs/adr/0004-milestones-land-on-release-branches-main-releases-on-push.md). Backlog, not scheduled in a milestone.

## What

Lane: human. `.github/` is protected since bl-159.

- **`.github/workflows/release.yml`.** Runs on a push to `main`, with `paths-ignore: ['docs/**', '.loop/**', '**/*.md']`, and by hand (`workflow_dispatch`) as a dry run that publishes nothing. One concurrency group for every run, `cancel-in-progress: false`.
- **Job `build`.** `permissions: contents: read`, checkout with `fetch-depth: 0` and `persist-credentials: false`, Java 21.
  - Computes the version. With no version tag reachable, `0.4.0`. When the pushed commit merges a pull request whose head is `release/m<n>`, `0.<n>.0`. Otherwise the patch of the last version tag reachable from it, plus one.
  - Tags the commit locally with it (never pushed), then `./gradlew build :cli:distTar :cli:distZip`.
  - Unpacks the tarball and fails unless `loop --version` equals the version.
  - Uploads both archives and the version as a workflow artifact.
- **Job `publish`.** Not on a dry run. `needs: build`, `environment: release` (soule approves), `permissions: contents: write, id-token: write, attestations: write`. Fails when the version tag already exists. Downloads the artifact, attests both archives with `actions/attest-build-provenance`, writes `SHA256SUMS`, and creates the tag and the release with `gh release create <version> --target <sha> --generate-notes` and the three files.
- **`build.yml`.** Skips tag pushes (`push: branches: ['**']` or `tags-ignore`), so a release builds once.
- **Tag ruleset.** The release workflow joins the bypass list for creating version tags. Deleting one stays the maintainer's only.
- Every action pinned to a commit SHA with its version in a comment, as in `build.yml`.
- **First release.** After a green dry run, the next push to `main` that ships prepares `0.4.0`: approve the `publish` job and check the release.

## Acceptance criteria

- [ ] A dry run from the Actions tab is green and publishes no release (judgment, run link in a comment).
- [ ] The `0.4.0` release holds `loop-0.4.0.tar.gz`, `loop-0.4.0.zip` and `SHA256SUMS`, and `gh attestation verify loop-0.4.0.tar.gz -R soulesidibe/Loop` passes on a downloaded copy (judgment, output in a comment).
- [ ] The unpacked `loop-0.4.0/bin/loop --version` prints `loop 0.4.0` (judgment).
- [ ] A later push to `main` that ships prepares `0.4.1`, and a push that only changes `docs/` starts no release run (judgment, run links in a comment).
- [ ] The tag the release created started no `build.yml` run (judgment).
- [ ] `./gradlew --no-daemon build` passes.

## Comments

2026-11-20 soule: written from the releases spec, after the Fable 5.2 review of the plan.

2026-12-03 soule: rewritten for releases on every push to `main`, after the grilling on release branches (ADR 0004). It was a tag pushed by hand, first `0.1.0`.

2026-12-12 soule: moved to GitHub issue #380 (r1-01) when the releases spec became milestone R1. Work and comments continue there.
