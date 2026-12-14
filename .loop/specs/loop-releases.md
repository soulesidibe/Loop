---
id: spec-loop-releases
title: Loop, ready to install builds (R1)
labels: [ready-for-human]
---

## Problem statement

Loop is public since November 2026, but the only way to install it is to clone the repository and run `./gradlew installLoop`. That needs git, the Gradle build of the whole project (about 20 minutes with the tests) and a JDK 21 toolchain. The version is a bare git SHA, so a user cannot tell whether their build is recent or which change it holds.

## Solution

Tagged releases with real version numbers, each with a ready to run archive on GitHub, and a Homebrew tap that installs it with Java 21:

```sh
brew install soulesidibe/tap/loop
```

Linux users without Homebrew download the archive from the release, check it and put `bin/` on their `PATH`. Building from source stays possible, and self hosting keeps `installLoop`.

## User stories

1. As a new user on macOS, I want to install Loop with one Homebrew command, with Java 21 handled for me, so that I can try it without building it.
2. As a Linux user, I want a release archive with a checksum and a provenance attestation, so that I can install Loop and check that it came from this repository's CI.
3. As a user, I want `loop --version` to print a release number such as `0.5.0`, so that I know which release I run and can compare it with the changelog.
4. As the maintainer, I want every push to `main` that changes what ships to prepare a release I publish by approving one step, so that `main` is always released and nothing is published by accident (amended 2026-12-03, it was a tag pushed by hand).
5. As the maintainer, I want an agent never to change the release machinery on its own, so that a merged branch cannot publish or leak a token.
6. As a user whose project needs another JDK, I want Loop's own Java 21 to stay out of my agent's environment, so that my project builds with its own toolchain.

## Implementation decisions

Reviewed by Fable 5.2 on 2026-11-20; its findings are folded in below. Amended on 2026-12-03 by the grilling on release branches, [ADR 0004](../../docs/adr/0004-milestones-land-on-release-branches-main-releases-on-push.md): a release on every push to `main` instead of a tag pushed by hand, and versions tied to milestones.

### Versions

- Bare semver tags with no `v` prefix, `0.<milestone>.<patch>`. The first one is `0.5.0`, on `main` as it is when r1-01 lands (M5 already landed directly on `main` without a `release/m5` branch; amended 2026-12-13, it was `0.4.0`). Pre 1.0, minor releases may break configuration.
- The merge of a release branch `release/m<n>` into `main` releases `0.<n>.0`. Any other push to `main` that starts a release bumps the patch of the last version tag reachable from it. R1 issues land on `main` and release as patches (`0.5.x`), keeping `^release/m([0-9]+)$` as the only minor bump pattern for now. A second merge from an older `release/m<n>` branch whose minor does not advance past the last tag warns and bumps the patch. Any other `release/*` head fails closed; to recover, either teach `release.yml` the new branch naming or tag the commit by hand as repository admin so `last_tag..HEAD` moves past it (do not re-run the failed run after tagging by hand, since no commits sit between the tag and `HEAD`; the next push to `main` is what releases).
- The version comes from `git describe --tags --match '[0-9]*' --abbrev=12`: `0.1.0` on a tag, `0.1.0-5-g3f2a9c1d7e4b` after it, `-dirty` appended for uncommitted tracked changes. With no tag reachable or a shallow clone without tags, it falls back to the 12 hex SHA of today, and to `unknown` without git.
- `0.1.0-5-g…` is a label, not a semver to compare: it sorts before `0.1.0` in semver. The docs say so.
- `build-info.properties` gains `commit=<full sha>`, so a trace still names the exact build. The readers of `version` (`BuildInfo.kt`, `LoopVersion.kt`) already accept the new shapes.
- `BuildInfoTest` asserts the 12 hex shape today (`cli/src/test/kotlin/loop/cli/BuildInfoTest.kt:76`); it changes in the same commit as `GitVersionSource` (`cli/build.gradle.kts` around line 44), or `./gradlew build` breaks.

### Java

- The release is the platform independent application distribution: `bin/loop`, `lib/*.jar`, `build-info.properties`, about 41 MB, needing Java 21.
- The start script prefers `$APP_HOME/runtime/bin/java` when it exists, then `JAVA_HOME`, then `java` on the `PATH`, and exports nothing. The agent inherits Loop's whole environment (`plugins/runner-process/.../HostEnvironment.kt:20-25`), so a `JAVA_HOME` set for Loop would make the user's project build and verify with Loop's JDK. The `runtime/` lookup avoids that, and is where a bundled runtime goes later.
- Bundling a runtime per platform (jlink) is deferred: four archives of about 90 MB for a gain Homebrew already gives on macOS.
- **Amended 2026-12-04.** The deferral no longer holds. Homebrew no longer installs on Intel Macs, Java 21 crashes Loop in a terminal (#233), and a user's own `JAVA_HOME` can win over the Java installed for Loop. The release gains one archive per platform with a Java 25 `jlink` runtime in `runtime/` (#237), and a one line installer over them becomes the main install (#238). The tap (bl-161) installs those archives instead of linking `openjdk@21`.
- **Amended 2026-12-14 (r1-02, #233).** The minimum stays Java 21. The crash came from Mordant 3.0.2's FFM backend on Java 21 (ajalt/mordant#278), fixed upstream in Mordant 3.1.0; Clikt 5.2.1 brings Mordant 3.1.1. `bin/loop` reads `JAVA_VERSION` from the `release` file of the Java it picked and stops on a Java older than 21 with a message naming it. The archives of #237 still bundle Java 25.

### Archives

- The release archives are `loop-<version>.tar.gz` and `loop-<version>.zip`, top folder `loop-<version>/`, without `bin/loop.bat` (Windows is not supported). Gradle builds an uncompressed, unversioned `loop.tar` today, so the distribution configuration in `cli/build.gradle.kts` sets the gzip compression, the archive version and the exclusion.
- Each release also carries `SHA256SUMS` and a build provenance attestation (`actions/attest-build-provenance`). No signing beyond that for now.

### The release workflow

- `.github/workflows/release.yml`, run by a push to `main`, and by hand (`workflow_dispatch`, restricted to `main`) as a dry run that builds and attests nothing and publishes nothing. A push that only changes `docs/**`, `.loop/**` or `**/*.md` starts no release (`paths-ignore`); none of those ship in the archive. A push that only changes CI or tests still prepares a patch release, which the maintainer should reject, because a run waiting for approval holds the `release` concurrency group and queues the next real release behind it.
- One concurrency group (`release`) for push runs, never cancelled in progress, so two pushes never compute the same version: a newer push waiting behind a run that waits for approval replaces an older waiting one, which it contains. `workflow_dispatch` dry runs use a separate group (`release-dry-run`) so they never cancel or wait behind a push run awaiting approval (amended 2026-12-13).
- Two jobs, named `release-build` and `release-publish` so `release.yml` never shares a check context with the required `build` check of `build.yml`. `release-build`: read only permissions (`contents: read`, `pull-requests: read`), full history (`fetch-depth: 0`), Gradle cache disabled (`cache-disabled: true` and `--no-build-cache`), computes the next version (see Versions), fails if the tag already exists on GitHub, tags the commit locally with it so `git describe` gives it, runs `./gradlew --no-build-cache build :cli:distTar :cli:distZip`, then refuses unless the unpacked `loop --version` equals that version; uploads the archives and the version as a workflow artifact and passes each archive's SHA-256 to `release-publish`. `release-publish`: needs `release-build`, runs in a GitHub environment `release` (limited to `main`, with the maintainer as required reviewer), holds `contents: write`, `id-token: write` and `attestations: write`, checks the artifact digests and refuses when the version tag already exists, attests, writes `SHA256SUMS` and creates the tag and the release together, `gh release create <version> --target <sha> --generate-notes`. A run nobody approves publishes nothing, and its approval request expires.
- A tag ruleset lets only the maintainer update or delete version tags. GitHub rejects GitHub Actions as a ruleset bypass actor on a user-owned repository, so the creation rule is dropped (amended 2026-12-13); `.github/` is protected and only the approved `release-publish` job holds `contents: write`.
- First release order after merging r1-01: the merge push prepares `0.5.0` and waits for approval; dispatch the dry run from `main`, confirm it is green and publishes nothing, then approve the waiting `0.5.0` run.
- `build.yml` skips tag pushes, so a release does not build twice.
- Actions stay pinned to commit SHAs, as in `build.yml`.

### Guarding the release machinery

- `.github/` joins the `protect` list of Loop's own `WORKFLOW.md`. Auto merge is on for the `code` kind, and a workflow with write permissions cannot be verified by `./gradlew build`, so no agent changes CI or release files. A protected path refutes the diff, so every change under `.github/` is human lane from then on.

### Homebrew

- A tap, `soulesidibe/homebrew-tap`, with `Formula/loop.rb`; `brew install soulesidibe/tap/loop`. Homebrew core has no formula named `loop`; moving to core is for later, and its reviewers will ask about the bundled sqlite-jdbc native libraries.
- The formula downloads the release `.tar.gz`, installs it under `libexec`, links `libexec/runtime` to the JDK home of `openjdk@21` (`Language::Java.java_home("21")`, which resolves the macOS and Linux layouts), and links `bin/loop` to `libexec/bin/loop`. No wrapper sets `JAVA_HOME`.
- Its test runs `env -u JAVA_HOME PATH=/usr/bin:/bin #{libexec}/bin/loop --version` and checks the version, so the launcher works without any Java on the `PATH`, as it must when an agent calls it.
- `livecheck` with `strategy :github_latest`.
- Caveats: stop runs with `loop stop` before `brew upgrade loop`. A run's agents call the launcher through its versioned Cellar path, which the upgrade's cleanup deletes; `installLoop` refuses during a live run, Homebrew cannot.
- The tap updates itself: a workflow in the tap repository, on a schedule and by hand, reads the latest Loop release, and when it is newer rewrites the formula's `url` and `sha256` and commits with the tap's own `GITHUB_TOKEN`. No token of the Loop repository can write to the tap.

### Lanes

Everything under `.github/`, the build scripts and the tap repository is human lane (protected paths, or a repository Loop does not work). Only the install documentation is agent work, once a release exists to document.

## Issues

Milestone R1 since 2026-12-12, after M5 (it was backlog until then). Its issues are GitHub issues whose titles open with `r1-NN:`, in the order they block each other:

- r1-01, #380 (ready-for-human): `release.yml` on pushes to `main`, `build.yml` skipping tags, the tag ruleset keeping update and deletion admin only, then the first release `0.5.0`. Moved from `default:bl-160`.
- r1-02, #233: the Java 21 crash in a terminal, which sets the Java version the archives bundle, and a launcher check of the Java version for builds from source.
- r1-03, #237: platform archives with a bundled runtime, after r1-01 and r1-02.
- r1-04, #238: the one line installer, after r1-03.
- r1-05, #381 (ready-for-human): the tap repository, the formula over the platform archives and its self update workflow, after r1-03. Moved from `default:bl-161`. Homebrew no longer installs on Intel Macs, so it is an optional path.
- r1-06, #239: `loop doctor`, checking Loop and its Java, `git` and `gh`, the keychain and `$NAME` references, the workflow through the startup checks of `loop run` and one read only tracker request, the free disk space and `caffeinate`, with the fix for each problem.
- r1-10, #419: the runner checks of `loop doctor`, each runner's CLI, version and sign in through an optional `RunnerProvider` hook, after r1-06. Split from #239 on 2026-12-14.
- r1-07, #240: `loop keychain list` and `loop keychain remove`, and setup hints in `loop keychain set` (the token permissions, the `WORKFLOW.md` keys). `loop keychain init` and `set` exist since M5, so the `loop token` name is dropped.
- r1-08, #241: `loop init`, after r1-06 and r1-07.
- r1-09, #382 (deferred): the README and `docs/self-hosting.md` install paths, after r1-04, r1-05 and r1-08. Moved from `default:bl-162`.

bl-159 (versions from tags, the `runtime/` lookup, the release archives, `.github/` protected, the repository settings) was done before R1.

## Exit

A tagged release installs on a clean Mac and on a Linux machine with the one line installer. There, `loop init` writes a starter `WORKFLOW.md`, `loop doctor` passes, and `loop run` starts.

## Testing decisions

- The version logic is tested through `BuildInfoTest` and a unit test of the parsing of `git describe` output (tag, after tag, dirty, no tag, no git).
- The `runtime/` lookup is tested on the generated start script: with a fake `runtime/bin/java`, with only `JAVA_HOME`, with only `PATH`.
- The release workflow is proven by its dry run, then by the `0.5.0` release, then by a patch release from a later push and a docs only push that starts none.
- The formula is proven by `brew install --build-from-source`, `brew test` and `brew audit --strict` on the tap.

## Out of scope

- Native images. Bundled runtimes (jlink) moved into scope on 2026-12-04, see Java.
- Windows.
- Homebrew core, other package managers (apt, Nix, SDKMAN).
- Automatic updates inside Loop, and a changelog file beyond the generated release notes.

## Further notes

- Self hosting stays on `installLoop`, which refuses during a live run; the docs keep it as the way to run Loop on its own issues.
- No code outside the docs assumes `~/.loop/install`, the source tree or a writable install folder (checked in the Fable review).
