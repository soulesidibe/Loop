# iOS projects in Loop

Loop builds and tests iOS Xcode projects on macOS while the coding agent stays inside the Seatbelt sandbox. The agent never gets access to `CoreSimulatorService` or `simctl`.

This page covers how `loop init` sets up an iOS project, the three UI test modes, Swift package copies, protected paths, and current limits. For the full key reference of `ios_ui_test`, see [`docs/plugins/resource-ios.md`](plugins/resource-ios.md#the-ios_ui_test-check).

## What `loop init` writes

When you run `loop init` in an iOS repository on macOS, Loop reads `project.pbxproj`, shared `.xcscheme` files, `.xcconfig` files, and `Package.resolved`. It does not run `xcodebuild` during `loop init`.

From those files, `loop init` detects:

- The primary `.xcworkspace` or `.xcodeproj` and its default scheme.
- Whether the scheme runs unit tests, UI tests, or no tests.
- Whether the project uses Xcode 16 synchronized folders or classic groups in `project.pbxproj`.
- Whether pinned remote Swift packages come from public `https://github.com/` repositories.
- Whether an installed iOS simulator runtime on this Mac meets the project deployment target.

If the project has one default scheme and tests, `loop init` writes an `ios_ui_test` check in `WORKFLOW.md`. If there are multiple app targets and no single default scheme, interactive `loop init` asks you to pick a scheme. With `--yes`, it writes a placeholder until you name a scheme.

Add `.build/` to `.gitignore` so `.build/DerivedData` stays out of git diffs.

## Three UI test modes

When `loop init` finds an enabled UI test target, it prints the tradeoffs and asks you to choose one of three modes. With `--yes`, it picks `sandboxed`.

| Mode | `WORKFLOW.md` setting | What runs locally | Auto merge | Tradeoffs |
|---|---|---|---|---|
| `sandboxed` (default) | `type: ios_ui_test`, `sandbox_mode: sandboxed` | Closed build, then unit and UI tests on a confined ephemeral simulator | Allowed | Blocks home reads, writes outside simulator data, and internet access. Uses an undocumented macOS syscall and fails closed if an OS update breaks it. |
| `unconfined` | `type: ios_ui_test`, `sandbox_mode: unconfined` | Closed build, then tests on a normal ephemeral simulator without app confinement | Forced off | Works for apps that need unconfined simulator services or app extensions. Agent code in the app or UI tests can read your home folder and reach the network before you review the PR. |
| `none` | Unit tests only (`only_testing`), or closed build-only command | Unit tests in `sandboxed` mode if present, else a closed `xcodebuild build-for-testing` check | Allowed with unit tests; off for build-only | Skips local UI tests. Run UI tests in CI instead. |

When `sandbox_mode` is `unconfined`, Loop's merge gate refuses auto merge even if `policy: auto` is set in `WORKFLOW.md`. The same rule blocks auto merge for any `command` check that holds `resource: ios-simulator`.

## How `ios_ui_test` and `run_ui_tests` work

Each `ios_ui_test` run follows five steps:

1. Loop runs `xcodebuild build-for-testing` inside the closed check Seatbelt profile, with no access to `CoreSimulatorService` or `simctl`.
2. In `sandboxed` mode, Loop copies built bundles into a Loop-owned folder, audits symlinks and Mach-O binaries, and injects a zero-import Seatbelt dylib (`@rpath/s.dylib`).
3. Loop creates a fresh ephemeral simulator and boots it. In `sandboxed` mode, Loop also confines `launchd_sim` so simulator helper daemons cannot read your home folder or reach the network.
4. Loop writes a sanitized `.xctestrun` file and runs only `xcodebuild test-without-building`.
5. Loop shuts down and deletes the ephemeral simulator and the staging folder.

During a turn, the sandboxed coding agent can run the same check through Loop's host broker using the `run_ui_tests` MCP tool or `loop tool run-ui-tests --only-testing <Target/Class/testMethod>`. Loop runs one test job at a time per attempt and stops any running job when the turn ends.

## Swift packages from GitHub

Loop keeps `github.com` closed in the Seatbelt sandbox so an agent cannot contact arbitrary repositories.

For public `https://github.com/` packages pinned in `Package.resolved`, Loop mirrors each repository on the host into `~/.loop-tools/packages` before the attempt starts. Loop passes a generated `GIT_CONFIG_GLOBAL` with `insteadOf` rules to the build, and `ios_ui_test` passes `-scmProvider system` to `xcodebuild`.

Commit `Package.resolved` to git so Loop can mirror the pinned commits. Private repositories, SSH URLs, package registries, and non-GitHub hosts are not mirrored automatically.

## Protected paths and `project.pbxproj`

When auto merge is enabled for an iOS project, `loop init` adds iOS build and signing files to `auto_merge.extra_protected_paths`. Protected files include `**/*.xcodeproj/`, `**/*.xcworkspace/`, `**/*.xctestplan`, `**/*.xcconfig`, `**/*.entitlements`, `**/*Info.plist`, `**/PrivacyInfo.xcprivacy`, `**/Package.swift`, `**/Package.resolved`, `**/project.yml`, `**/Podfile*`, `**/Pods/`, `**/Carthage/`, and `**/fastlane/`.

If your project uses Xcode 16 file-system synchronized folders, the agent can add or rename Swift files without editing `project.pbxproj`. If your project uses classic Xcode groups, adding or renaming a Swift file edits `project.pbxproj`, so that change waits for `loop approve`.

## Mixed repositories

In a repository where another build tool owns the main check (such as Kotlin Multiplatform, React Native, Flutter, or Gradle with an `ios/` folder), `loop init` keeps that tool as the main check. Loop adds the iOS subfolder to `auto_merge.extra_protected_paths` and tells you that the main check does not build iOS. Any change inside the iOS folder then waits for your approval.

## Limits

- **macOS and Xcode required.** `ios_ui_test` runs only on macOS with Xcode and an installed iOS simulator runtime. On Linux, `loop init` writes a placeholder check.
- **App extensions.** Xcode gives app extensions the runpath `@executable_path/../../Frameworks`. The Mach-O audit rejects `..` in runpaths, so use `sandbox_mode: unconfined` for apps with extensions.
- **Tuist and uncommitted Pods.** `loop init` writes a placeholder check when Tuist generates the project or when `Podfile` is present without committed `Pods/` and `.xcworkspace`.
- **Swift packages.** A standalone `Package.swift` uses `swift test --disable-sandbox` directly in the closed check profile and needs no simulator.
