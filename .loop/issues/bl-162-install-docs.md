---
id: bl-162
title: "Install docs: the one line installer, Homebrew, the release archive and building from source"
state: canceled
priority: 3
labels: [deferred]
blocked_by: [bl-161]
---

## Parent

[Loop, ready to install builds](../specs/loop-releases.md). Backlog, not scheduled in a milestone.

Blocked by gh:238

## What

Amended 2026-12-04: the one line installer (#238) over the platform archives with a bundled Java runtime (#237) becomes the main path, since Homebrew no longer installs on Intel Macs and Java 21 crashes Loop in a terminal (#233).

Once the first release with platform archives is out, the installer works and the tap works, the README's Install section offers four paths, in this order:

1. **One line installer** (macOS and Linux, the default): `curl -fsSL https://raw.githubusercontent.com/soulesidibe/Loop/main/install.sh | sh`. No Java, git or Homebrew needed. Then `loop init` in a project (#241) and `loop doctor` (#239) when something is missing.
2. **Homebrew** (optional, Apple Silicon Macs and Linux): `brew install soulesidibe/tap/loop`, and the caveat to stop runs with `loop stop` before `brew upgrade loop`.
3. **Release archive** (by hand): download `loop-<version>-<os>-<arch>.tar.gz` and `SHA256SUMS` from the latest release, check with `sha256sum -c SHA256SUMS --ignore-missing` (`shasum -a 256 -c` on macOS) and `gh attestation verify loop-<version>-<os>-<arch>.tar.gz -R soulesidibe/Loop`, unpack, put `loop-<version>/bin` on the `PATH`. The archive carries its own Java.
4. **From source**: today's `git clone` and `./gradlew installLoop`, with the Java version the launcher check of #233 names.

`docs/self-hosting.md` says that running Loop on its own issues stays on `installLoop`, which refuses during a live run, and that the installer and Homebrew are for using Loop on other projects. The requirements list says the release archives carry their own Java, and that building from source needs a JDK.

Area: `README.md` (Requirements and Install sections), `docs/self-hosting.md` (Install section). No code.

## Acceptance criteria

- [ ] `grep -q 'install.sh | sh' README.md` passes, and the installer is the first install path.
- [ ] `grep -q 'brew install soulesidibe/tap/loop' README.md` passes.
- [ ] `grep -q 'gh attestation verify' README.md` passes.
- [ ] `grep -q 'SHA256SUMS' README.md` passes.
- [ ] `docs/self-hosting.md` says self hosting stays on `installLoop` and why (judgment).
- [ ] The commands in the README match the names of the release assets (judgment).
- [ ] `./gradlew --no-daemon build` passes.

## Comments

2026-11-20 soule: written from the releases spec, after the Fable 5.2 review of the plan.

2026-12-04: amended after setting Loop up on an Intel Mac. The one line installer is the first path, Homebrew is optional, and the release archive carries its own Java.

2026-12-12 soule: moved to GitHub issue #382 (r1-09) when the releases spec became milestone R1. Work and comments continue there.
