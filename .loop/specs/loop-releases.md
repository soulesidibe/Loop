---
id: spec-loop-releases
title: Loop, ready to install builds (R1)
labels: [ready-for-human]
---

## Problem statement

Loop is public since November 2026, but the only way to install it is to clone the repository and run `./gradlew installLoop`. That needs git, the Gradle build of the whole project (about 20 minutes with the tests) and a JDK 21 toolchain. The version is a bare git SHA, so a user cannot tell whether their build is recent or which change it holds.

## Solution

Tagged releases with real version numbers, each with a ready to run archive on GitHub, and a Homebrew tap that installs it with the Java runtime its archive carries:

```sh
brew install soulesidibe/tap/loop
```

Linux users without Homebrew download the archive from the release, check it and put `bin/` on their `PATH`. Building from source stays possible, and self hosting keeps `installLoop`.

## User stories

1. As a new user on macOS, I want to install Loop with one Homebrew command, with the Java it needs handled for me, so that I can try it without building it.
2. As a Linux user, I want a release archive with a checksum and a provenance attestation, so that I can install Loop and check that it came from this repository's CI.
3. As a user, I want `loop --version` to print a release number such as `0.5.0`, so that I know which release I run and can compare it with the changelog.
4. As the maintainer, I want every push to `main` that changes what ships to prepare a release I publish by approving one step, so that `main` is always released and nothing is published by accident (amended 2026-12-03, it was a tag pushed by hand).
5. As the maintainer, I want an agent never to change the release machinery on its own, so that a merged branch cannot publish or leak a token.
6. As a user whose project needs another JDK, I want Loop's own Java to stay out of my agent's environment, so that my project builds with its own toolchain.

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
- **Amended 2026-12-04.** The deferral no longer holds. Homebrew no longer supports Intel Macs, Java 21 crashes Loop in a terminal (#233), and a user's own `JAVA_HOME` can win over the Java installed for Loop. The release gains one archive per platform with a Java 25 `jlink` runtime in `runtime/` (#237), and a one line installer over them becomes the main install (#238). The tap (bl-161) installs those archives instead of linking `openjdk@21`.
- **Amended 2026-12-14 (r1-02, #233).** The minimum stays Java 21. The crash came from Mordant 3.0.2's FFM backend on Java 21 (ajalt/mordant#278), fixed upstream in Mordant 3.1.0; Clikt 5.2.1 brings Mordant 3.1.1. `bin/loop` reads `JAVA_VERSION` from the `release` file of the Java it picked and stops on a Java older than 21 with a message naming it. The archives of #237 still bundle Java 25.
- **Bundled runtime (r1-03, #237).** Each platform archive holds a `jlink` runtime of Temurin 25, the current LTS, in `runtime/`, which `bin/loop` picks before `JAVA_HOME` and the `PATH`. So a machine with no Java, or with a user's older `JAVA_HOME`, still runs Loop, and the launcher still exports nothing: an agent keeps the user's own `JAVA_HOME`, or none. The bytecode target stays 21, so the platform independent archive keeps working on any Java 21 or later.
- The runtime holds a fixed module list, kept in `scripts/release/bundle-runtime.sh`: what `jdeps` finds in the shipped jars (`java.base`, `java.desktop`, `java.instrument`, `java.logging`, `java.management`, `java.net.http`, `java.sql`, `java.xml`, `jdk.net`, `jdk.unsupported`), plus `jdk.charsets` and `jdk.zipfs`, which code reaches by name where `jdeps` cannot see it. No `jdk.localedata` (Loop prints English only) and no `jdk.crypto.ec` (SunEC is in `java.base` since JDK 22). The script runs `jdeps` on copies of the jars without `module-info.class`, since the modular jars fail `jdeps` on their own module graph, and refuses a jar that needs a module outside the list; `BundleRuntimeScriptTest` runs the same check on every build, so a new dependency that needs a new module fails `./gradlew build`.
- `jlink --strip-debug --no-header-files --no-man-pages --compress=zip-0`: an uncompressed `lib/modules` lets the archive's gzip do better than jlink's own compression, about 28 MB for the runtime. A platform archive is about 75 MB, and must stay under 100 MB.

### Archives

- The release archives are `loop-<version>.tar.gz` and `loop-<version>.zip`, top folder `loop-<version>/`, without `bin/loop.bat` (Windows is not supported). Gradle builds an uncompressed, unversioned `loop.tar` today, so the distribution configuration in `cli/build.gradle.kts` sets the gzip compression, the archive version and the exclusion.
- Each release also carries `SHA256SUMS` and a build provenance attestation (`actions/attest-build-provenance`). No signing beyond that for now.
- **Platform archives (r1-03, #237).** Four more, `loop-<version>-macos-arm64.tar.gz`, `loop-<version>-macos-x64.tar.gz`, `loop-<version>-linux-arm64.tar.gz` and `loop-<version>-linux-x64.tar.gz`: the same `loop-<version>/` top folder and the same bytes as `loop-<version>.tar.gz`, plus `runtime/`. They are listed in `SHA256SUMS` and attested like the others. The platform independent `loop-<version>.tar.gz` and `.zip` stay, for Homebrew on Linux and for users who bring their own Java. No `.zip` per platform. macOS archives are packed without AppleDouble files or extended attributes.

### The release workflow

- `.github/workflows/release.yml`, run by a push to `main`, and by hand (`workflow_dispatch`, restricted to `main`) as a dry run that builds and attests nothing and publishes nothing. A push that only changes `docs/**`, `.loop/**` or `**/*.md` starts no release (`paths-ignore`); none of those ship in the archive. A push that only changes CI or tests still prepares a patch release, which the maintainer should reject, because a run waiting for approval holds the `release` concurrency group and queues the next real release behind it.
- One concurrency group (`release`) for push runs, never cancelled in progress, so two pushes never compute the same version: a newer push waiting behind a run that waits for approval replaces an older waiting one, which it contains. `workflow_dispatch` dry runs use a separate group (`release-dry-run`) so they never cancel or wait behind a push run awaiting approval (amended 2026-12-13).
- Two jobs, named `release-build` and `release-publish` so `release.yml` never shares a check context with the required `build` check of `build.yml`. `release-build`: read only permissions (`contents: read`, `pull-requests: read`), full history (`fetch-depth: 0`), Gradle cache disabled (`cache-disabled: true` and `--no-build-cache`), computes the next version (see Versions), fails if the tag already exists on GitHub, tags the commit locally with it so `git describe` gives it, runs `./gradlew --no-build-cache build :cli:distTar :cli:distZip`, then refuses unless the unpacked `loop --version` equals that version; uploads the archives and the version as a workflow artifact and passes each archive's SHA-256 to `release-publish`. `release-publish`: needs every job before it (amended for r1-03), runs in a GitHub environment `release` (limited to `main`, with the maintainer as required reviewer), holds `contents: write`, `id-token: write` and `attestations: write`, checks the artifact digests and refuses when the version tag already exists, attests, writes `SHA256SUMS` and creates the tag and the release together, `gh release create <version> --target <sha> --generate-notes`. A run nobody approves publishes nothing, and its approval request expires.
- **Platform jobs (r1-03, #237).** Four jobs, `release-runtime-macos-arm64` (`macos-26`), `release-runtime-macos-x64` (`macos-26-intel`), `release-runtime-linux-arm64` (`ubuntu-24.04-arm`) and `release-runtime-linux-x64` (`ubuntu-24.04`), each on a runner of its own platform, each needing `release-build`, with `contents: read` only and 20 minutes at most. Each runs the local composite action `.github/actions/bundle-runtime`: it installs Temurin 25 for `jlink` and `jdeps`, downloads the `release-build` artifact, checks `loop-<version>.tar.gz` against the digest `release-build` reported before using it, and runs `scripts/release/bundle-runtime.sh`. The script refuses a platform other than the runner's, builds the runtime and the archive, then unpacks the packed copy into a clean folder and checks it there: the top folder, `runtime/release` naming Java 25, and `bin/loop --version` printing the version with an empty environment (`env -i`, `PATH=/usr/bin:/bin`) and `JAVA_HOME` at a fake Java 20 home whose `java` fails, once plainly and once in a pseudo terminal, where Mordant queries the terminal. Each job reports its archive's SHA-256 as its own output. Four jobs rather than a matrix, because a matrix shares one outputs map and the last leg would overwrite the others' digests, and because a single job can be rerun when a macOS runner is not acquired.
- **`release-verify`.** Needs `release-build` and the four platform jobs, has no permissions and 10 minutes at most, and runs in dry runs too: it downloads the six archives and checks each against the digest its job reported, failing on a missing one. `release-publish` checks the six again before attesting all six, writing `SHA256SUMS` over them and uploading them.
- A tag ruleset lets only the maintainer update or delete version tags. GitHub rejects GitHub Actions as a ruleset bypass actor on a user-owned repository, so the creation rule is dropped (amended 2026-12-13); `.github/` is protected and only the approved `release-publish` job holds `contents: write`.
- First release order after merging r1-01: the merge push prepares `0.5.0` and waits for approval; dispatch the dry run from `main`, confirm it is green and publishes nothing, then approve the waiting `0.5.0` run.
- `build.yml` skips tag pushes, so a release does not build twice.
- Actions stay pinned to commit SHAs, as in `build.yml`.

### Guarding the release machinery

- `.github/` joins the `protect` list of Loop's own `WORKFLOW.md`. Auto merge is on for the `code` kind, and a workflow with write permissions cannot be verified by `./gradlew build`, so no agent changes CI or release files. A protected path refutes the diff, so every change under `.github/` is human lane from then on.

### Homebrew

- A tap, `soulesidibe/homebrew-tap`, with `Formula/loop.rb`; `brew install soulesidibe/tap/loop`. Homebrew core has no formula named `loop`; moving to core is for later, and its reviewers will ask about the bundled sqlite-jdbc native libraries.
- The formula downloads the release `.tar.gz`, installs it under `libexec`, links `libexec/runtime` to the JDK home of `openjdk@21` (`Language::Java.java_home("21")`, which resolves the macOS and Linux layouts), and links `bin/loop` to `libexec/bin/loop`. No wrapper sets `JAVA_HOME`.
- **Amended 2026-12-14 (r1-03, #237).** Since the platform archives carry their own runtime, the formula installs the archive of the user's platform as it is, with its `runtime/`, and no longer depends on `openjdk@21`. The details are #381's.
- Its test runs `env -u JAVA_HOME PATH=/usr/bin:/bin #{libexec}/bin/loop --version` and checks the version, so the launcher works without any Java on the `PATH`, as it must when an agent calls it.
- `livecheck` with `strategy :github_latest`.
- Caveats: stop runs with `loop stop` before `brew upgrade soulesidibe/tap/loop`. A run's agents call the launcher through its versioned Cellar path, which the upgrade's cleanup deletes; `installLoop` refuses during a live run, Homebrew cannot.
- The tap updates itself: a workflow in the tap repository, on a schedule and by hand, reads the latest Loop release, and when it is newer rewrites the formula's `url` and `sha256` and commits with the tap's own `GITHUB_TOKEN`. No token of the Loop repository can write to the tap.
- **Amended 2026-12-14 (r1-05, #381).** What the tap holds and why:
  - Every command and doc uses the full name `soulesidibe/tap/loop`. Homebrew has a cask named `loop` (a window manager), and the bare name may pick it.
  - Homebrew 7 loads a formula of a third party tap only once it is trusted. A fully named `brew install soulesidibe/tap/loop` trusts the formula by itself. `brew test` or `brew audit` before any install needs `brew trust` first.
  - No explicit `version`: Homebrew reads it from the archive URL, and `brew audit` refuses a redundant one. `livecheck` names `url :stable`, which the audit requires whenever a `strategy` or `regex` is set.
  - The formula refuses Intel Macs: `on_macos` holds `depends_on arch: :arm64`. Found on an Intel Mac on 2026-12-14: Homebrew there stays at 5.0.14, which reads the version of `loop-<version>-macos-x64.tar.gz` as `64`, so the formula would install as version 64, fail `brew test` and never upgrade. Homebrew learned to read versions from GitHub release URLs in 6.0.14; any older Homebrew reads `64` from all four archive names, Apple Silicon and Linux included. The requirement covers Intel Macs, where Homebrew is known to stay old. Homebrew 7.0.21 reads `0.5.2` from all four URLs. The Intel `url` stays, because Homebrew 7 cannot load a formula with no `url` for the platform ("formula requires at least a URL"), and the requirement gives the refusal instead. `brew audit --strict --os=all --arch=all` passes. The tap README sends Intel Macs to the one line installer, which installs the `macos-x64` archive.
  - On Linux too the formula installs the platform archives, so the platform independent `loop-<version>.tar.gz` no longer serves Homebrew on Linux, as Archives said. It stays for users who bring their own Java.
  - The test runs the `bin/loop` symlink too, with the same `env -u JAVA_HOME PATH=/usr/bin:/bin`, since the launcher follows it to find its home.
  - The bump logic is `.github/scripts/bump.sh`, run by `.github/workflows/bump.yml` daily and by hand. It reads `/releases/latest` and needs a `MAJOR.MINOR.PATCH` tag newer than the formula. It refuses a release without all four platform archives. Each archive must match its line in `SHA256SUMS` and its build provenance attestation, signed by `soulesidibe/Loop/.github/workflows/release.yml` on a GitHub hosted runner. When `gh attestation verify` fails, for example because the tap's token cannot read Loop's attestations, it checks the bundle of the public attestations API against the same signer instead. After the rewrite it checks that each `url` and `sha256` changed once and the formula still parses, then commits as `github-actions[bot]`.
  - The tap's `main` has a ruleset that blocks deletion and force pushes, and requires no pull request, so the bump can push.

### Lanes

Everything under `.github/`, the build scripts and the tap repository is human lane (protected paths, or a repository Loop does not work). Only the install documentation is agent work, once a release exists to document.

## Issues

Milestone R1 since 2026-12-12, after M5 (it was backlog until then). Its issues are GitHub issues whose titles open with `r1-NN:`, in the order they block each other:

- r1-01, #380 (ready-for-human): `release.yml` on pushes to `main`, `build.yml` skipping tags, the tag ruleset keeping update and deletion admin only, then the first release `0.5.0`. Moved from `default:bl-160`.
- r1-02, #233: the Java 21 crash in a terminal, which sets the Java version the archives bundle, and a launcher check of the Java version for builds from source.
- r1-03, #237: platform archives with a bundled runtime, after r1-01 and r1-02.
- r1-04, #238: the one line installer, after r1-03.
- r1-05, #381 (ready-for-human): the tap repository, the formula over the platform archives and its self update workflow, after r1-03. Moved from `default:bl-161`. Homebrew no longer supports Intel Macs, so it is an optional path.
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
- The platform archives (r1-03) are checked by `bundle-runtime.sh` on each platform's own runner before upload, by the dry run, then by the first release that holds them. `BundleRuntimeScriptTest` runs the module check on the shipped jars and on a jar that needs `java.compiler`, which must fail. `StartScriptTest` checks that a Java 25 `runtime/` starts while `JAVA_HOME` is a Java 20 home. Running an archive on a Mac with no Java, and on an Intel Mac, stays a judgment.
- The formula is proven on the tap by `brew install soulesidibe/tap/loop`, `brew test`, `brew audit --strict --online` and `brew livecheck`, after the bump workflow, run by hand from the formula one version back, wrote the release's `url` and `sha256` values (amended 2026-12-14, r1-05). The tap's first commit held the formula at the previous version with placeholder checksums, so `main` keeps no downgrade commit. A Loop run from the Homebrew install, with the `command` runner, shows the agent's `loop tool` calls reach the broker. Running the install on a Mac with no Java at all stays a judgment.

## Out of scope

- Native images. Bundled runtimes (jlink) moved into scope on 2026-12-04 and ship as the platform archives of r1-03, see Java and Archives.
- Windows. Loop starts and stops agents through Unix process groups, its workspace hooks are `sh` scripts and it sets POSIX file permissions, so a Windows archive would install and then fail at the first run; native support or a tested WSL2 path is #417.
- Building the macOS x64 runtime without an x64 macOS runner, which GitHub ends in fall 2027 (#418).
- Homebrew core, other package managers (apt, Nix, SDKMAN).
- Automatic updates inside Loop, and a changelog file beyond the generated release notes.

## Further notes

- Self hosting stays on `installLoop`, which refuses during a live run; the docs keep it as the way to run Loop on its own issues.
- No code outside the docs assumes `~/.loop/install`, the source tree or a writable install folder (checked in the Fable review).
